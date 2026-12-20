/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.callDetection.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.net.Uri
import android.os.BadParcelableException
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.data.call.RawCallData
import com.kitsumed.shizucallrecorder.services.RecordingDecisionEngine
import com.kitsumed.shizucallrecorder.system.audio.AudioModeResolver
import com.kitsumed.shizucallrecorder.system.permissions.PermissionChecks
import com.kitsumed.shizucallrecorder.system.telephony.TelephonyStateResolver
import com.kitsumed.shizucallrecorder.utils.AppLogger
import com.kitsumed.shizucallrecorder.utils.PhoneNumberManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * Call detection service based on [Notification.CallStyle] notifications (API 31+).
 * Tracks a single active call session and interacts with the [RecordingDecisionEngine].
 */
class CallNotificationListenerService : NotificationListenerService() {

    companion object {
        /** Regex pattern to match phone-like strings, may not be a phone number. */
        private val PHONE_LIKE_REGEX = Regex("""[+]?[0-9][0-9\s\-().]+[0-9]""")

        /** Set of tokens that may indicate (via contains) a call-related notification channel ID. */
        private val CALL_CHANNEL_TOKENS = setOf("call", "voip", "telephony","voice", "phone")
        /** Used to filter out channels that are not relevant to call detection. */
        private val EXCLUDED_CALL_CHANNEL_TOKENS = setOf("missed", "callback", "voicemail", "record", "history", "log", "blocked", "spam", "msg",
            "message", "chat", "storage", "memo", "note", "tts", "assistant", "sync")

        /** Set of notification categories that are not relevant to call detection. */
        @Suppress("InlinedApi")
        private val EXCLUDED_CATEGORIES = setOf(
            Notification.CATEGORY_ALARM,
            Notification.CATEGORY_ERROR,
            Notification.CATEGORY_EVENT,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_PROMO,
            Notification.CATEGORY_RECOMMENDATION,
            Notification.CATEGORY_REMINDER,
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_EMAIL,
            Notification.CATEGORY_NAVIGATION,
            Notification.CATEGORY_LOCATION_SHARING,
            Notification.CATEGORY_MISSED_CALL,
            Notification.CATEGORY_STOPWATCH,
            Notification.CATEGORY_WORKOUT,
            Notification.CATEGORY_VOICEMAIL,
        )
    }

    private lateinit var appPreferences: AppPreferences
    private lateinit var audioModeResolver: AudioModeResolver
    private lateinit var telephonyStateResolver: TelephonyStateResolver
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Reference to the currently tracked call notification key. */
    private var activeTrackedNotificationKey: String? = null
    /** Reference to the currently tracked call notification package name. Used in the debounce logic. */
    private var activeTrackedPackageName: String? = null
    /** Keys of call notifications seen while another call was already locked, so they are not mistaken for a debounce update. */
    private val parallelNotificationKeys = mutableSetOf<String>()

    /** Cached call metadata from the notification */
    private var cachedCallMetadata: CachedCallMetadata? = null
    private data class CachedCallMetadata(
        var phoneNumber: String? = null,
        var callerName: String? = null,
    )

    /** Hold a reference to the current pending stop job when a notification is removed */
    private var pendingStopJob: Job? = null

    /** Flag to ensure the [RecordingDecisionEngine] pipeline is only executed once per call session.*/
    private var isPipelineExecuted = false


    override fun onCreate() {
        super.onCreate()
        appPreferences = AppPreferences(this)
        audioModeResolver = AudioModeResolver(this)
        telephonyStateResolver = TelephonyStateResolver(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { serviceScope.cancel() }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        AppLogger.i("Notification listener connected. Scanning for ongoing call notifications.")
        if (activeTrackedNotificationKey == null) {
            findNextTrackableNotification()?.let { sbn ->
                handleNotificationPosted(sbn)
                AppLogger.i("Recovery scan tried to handle notification from ${sbn.packageName}, key: ${sbn.key}")
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return // ignore ourselves
        if (isValidCallNotification(sbn.notification, sbn.notification.extras)) {
            // Debounce logic for currently tracked notification or third-party apps that post a replacement notification on state change.
            // Exclude parallel notification keys so a second unrelated call that started during the first one is not merged / picked up by the debounce logic.
            val isSamePackageDebounce = pendingStopJob?.isActive == true &&
                    sbn.packageName == activeTrackedPackageName &&
                    sbn.key !in parallelNotificationKeys
            if (sbn.key == activeTrackedNotificationKey || isSamePackageDebounce) {
                pendingStopJob?.cancel()
                pendingStopJob = null
                AppLogger.i("Notification update from the same application package during grace period. Switching lock to notification key ${sbn.key}.")
                // Key must be updated since handleNotificationPosted will check for dual-call scenario and ignore if it mismatches.
                activeTrackedNotificationKey = sbn.key
            }
            handleNotificationPosted(sbn)
        } else {
            AppLogger.v("Non-call related notification posted from ${sbn.packageName}, key: ${sbn.key}. Ignoring.")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        parallelNotificationKeys.remove(sbn.key)
        if (sbn.key != activeTrackedNotificationKey) return
        AppLogger.i("Tracked call notification removed. Starting stop grace period.")
        pendingStopJob?.cancel()
        pendingStopJob = serviceScope.launch {
            delay(1.seconds)
            endSession()
        }
    }

    /**
     * Handles a posted notification, processing it as a call.
     * Assumes that the notification has already been validated as a call notification.
     *
     * @param sbn The posted [StatusBarNotification].
     */
    private fun handleNotificationPosted(sbn: StatusBarNotification) {
        val notification = sbn.notification
        val extras = sbn.notification.extras
        val callOwnerPackage = sbn.packageName
        val currentKey = sbn.key

        // Prevent dual-call scenario
        if (activeTrackedNotificationKey != null && activeTrackedNotificationKey != currentKey) {
            /* Only mark as a parallel call if not already ongoing when first seen (ex: a second incoming call ringing).
             * This excludes it from the tracked call debounce logic so it is considered as a separate recording later.
             * Also, If a third-party app make a new notification that is already ongoing before removing the old notification,
             * leaving it out of the parallel call list allows the debounce switch to lock the new key without splitting the recording.
             */
            if (!isCallOngoing(notification, extras)) {
                parallelNotificationKeys.add(currentKey)
            }
            AppLogger.d("Parallel call detected. Stored new notification key $currentKey as an parallel active session. Ignoring for now.")
            return
        }

        // NOTE: For third-party apps that integrate with the Telecom framework WITHOUT self-managing
        // their call (Call.Details.PROPERTY_SELF_MANAGED not set), the SYSTEM/DEFAULT DIALER is the one
        // posting the call notification (e.g. com.google.android.dialer). In that case, sbn.packageName
        // is the dialer package and we have NO reliable way to know which third-party app the call
        // belongs to from the notification alone. Package-based third-party detection only
        // works for self-managed calls (which post their own notification).
        if (!isPackageAllowed(callOwnerPackage)) {
            // Ignore and do not lock the key + package since it's third-party.
            AppLogger.i( "Tracked call resolved to package $callOwnerPackage (not system/default dialer). Disregarding the notification update because third-party recording is disabled.")
            return
        }

        // If we reach this point, we have a valid call notification. Lock it.
        if (activeTrackedNotificationKey == null) {
            activeTrackedNotificationKey = sbn.key
            activeTrackedPackageName = sbn.packageName
            AppLogger.i( "Primary call notification detected and locked. Package: $callOwnerPackage, Key: ${sbn.key}")
        }

        // If we already sent the start intent, no need to parse the notification again (some checks can be resource intensive)
        if (isPipelineExecuted) {
            AppLogger.i("Recording service already started for locked notification key: ${sbn.key}. Skipping notification parsing.")
            return
        }

        val callDirection = resolveDirection(notification, extras)
        val isOngoing = isCallOngoing(notification, extras)

        val needName = cachedCallMetadata?.callerName.isNullOrBlank()
        val needPhone = cachedCallMetadata?.phoneNumber.isNullOrBlank()
        val extractedPerson = if (needName || needPhone) extractPerson(extras) else null
        val extractedPhoneNumber = if (needPhone) extractPhoneNumber(notification, extractedPerson) else null

        // Metadata caching (catch early data from notifications updates before it switches to an ongoing state).
        cachedCallMetadata = (cachedCallMetadata ?: CachedCallMetadata()).also {
            if (it.callerName.isNullOrBlank() && !extractedPerson?.name.isNullOrBlank()) {
                it.callerName = extractedPerson.name.toString()
            }
            if (it.phoneNumber.isNullOrBlank() && !extractedPhoneNumber.isNullOrBlank()) {
                it.phoneNumber = extractedPhoneNumber
            }
        }

        // If the call is not ongoing, we do not send the start intent.
        if (!isOngoing) return

        val currentCallSubscription = telephonyStateResolver.getSubscriptionInfoForActiveCall() // Only valid for carrier calls (SIMs)
        val currentSimSlot = TelephonyStateResolver.getSubscriptionSimSlotIndex(currentCallSubscription)

        isPipelineExecuted = true
        serviceScope.launch {
            val rawCallData = RawCallData(
                rawPhoneNumber = PhoneNumberManager.normalisePhoneNumber(cachedCallMetadata?.phoneNumber.orEmpty()),
                direction = callDirection,
                osProvidedCallerName = cachedCallMetadata?.callerName,
                packageName = callOwnerPackage,
                simSlotIndex = currentSimSlot,
                isCallAudioVoIpBased = audioModeResolver.isVoipAudioModeWithRetry()
            )

            val success = RecordingDecisionEngine.getInstance(this@CallNotificationListenerService)
                .executeDecisionPipeline(rawCallData)

            if (!success) {
                AppLogger.e("Failed to start recording foreground service. Resetting execution flag.")
                isPipelineExecuted = false
            }
        }
    }

    private fun isPackageAllowed(callOwnerPackage: String): Boolean {
        val telecomManager = getSystemService(TELECOM_SERVICE) as? android.telecom.TelecomManager
        val isSystemDialer = callOwnerPackage == telecomManager?.systemDialerPackage ||
                callOwnerPackage == telecomManager?.defaultDialerPackage || // Could be a third-party dialer, but it also means it handle carriers calls.
                callOwnerPackage == "com.android.phone"
        return isSystemDialer || appPreferences.isRecordThirdPartyCallsEnabled()
    }

    /**
     * Finds the next eligible call notification in [activeNotifications], prioritizing notifications
     * that already represent an ongoing call.
     * @return The next trackable [StatusBarNotification] if found, or null if none are available.
     */
    private fun findNextTrackableNotification(excludingKey: String? = null): StatusBarNotification? {
        return activeNotifications
            ?.asSequence()
            ?.filter { it.packageName != packageName && it.key != excludingKey }
            ?.filter { isValidCallNotification(it.notification, it.notification.extras) }
            ?.filter { isPackageAllowed(it.packageName) }
            ?.maxByOrNull { isCallOngoing(it.notification, it.notification.extras) }
    }

    private fun endSession() {
        val previousKey = activeTrackedNotificationKey
        if (isPipelineExecuted) {
            RecordingDecisionEngine.getInstance(this).endRecordingSession()
        }
        cachedCallMetadata = null
        activeTrackedNotificationKey = null
        activeTrackedPackageName = null
        isPipelineExecuted = false
        pendingStopJob = null
        AppLogger.i("Call session ended. Cleared cached metadata and reset execution flag.")

        // Automatically lock onto the next pending/ongoing call notification if one is already present
        val nextNotification = findNextTrackableNotification(previousKey)
        if (nextNotification != null) {
            parallelNotificationKeys.remove(nextNotification.key)
            AppLogger.i("Found another call notification from ${nextNotification.packageName}, key: ${nextNotification.key}. Locking on it.")
            handleNotificationPosted(nextNotification)
        }
    }

    /**
     * Determines whether the given notification is a valid call notification based on its extras and actions.
     * @return True if it should be processed as a call related notification, false otherwise.
     */
    private fun isValidCallNotification(notification: Notification, extras: Bundle): Boolean {
        val notificationTemplate = extras.getString(Notification.EXTRA_TEMPLATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && notificationTemplate == Notification.CallStyle::class.java.name) {
            AppLogger.v("Notification is a valid CallStyle notification.")
            return true
        }

        // Exclude notifications that are not related to call based on their category.
        if (notification.category in EXCLUDED_CATEGORIES) {
            AppLogger.v("Notification category ${notification.category} is excluded from call detection.")
            return false
        }

        val isMessagingStyle = notificationTemplate == Notification.MessagingStyle::class.java.name
        val isMediaStyle = notificationTemplate == Notification.MediaStyle::class.java.name
        val isInboxStyle = notificationTemplate == Notification.InboxStyle::class.java.name
        val isBigPictureStyle = notificationTemplate == Notification.BigPictureStyle::class.java.name
        val isProgressStyle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && notificationTemplate == Notification.ProgressStyle::class.java.name
        val isMetricStyle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN && notificationTemplate == Notification.MetricStyle::class.java.name
        // Not call related.
        if (isMessagingStyle || isMediaStyle || isInboxStyle || isBigPictureStyle || isProgressStyle || isMetricStyle) {
            AppLogger.v("Notification style $notificationTemplate is excluded from call detection.")
            return false
        }

        // From here, it's an unknown style notification, maybe inside CATEGORY_CALL.
        val isAutoCancel = (notification.flags and Notification.FLAG_AUTO_CANCEL) != 0
        val isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        // Cannot be a call
        if (isAutoCancel || isGroupSummary) {
            AppLogger.v("Notification is auto-cancel or group summary. Excluded from call detection.")
            return false
        }

        // For notification reported as CATEGORY_CALL, we now assume that every ongoing event here are calls
        val isCallCategory = notification.category == Notification.CATEGORY_CALL
        val hasOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        if (isCallCategory && hasOngoing) {
            AppLogger.v("Notification is a call category and has ongoing event. Considered as a call.")
            return true
        }

        // Last resort fallback for third-party apps that does not use Styles and do not use the right notification category.
        val hasForegroundService = (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        // Third-party apps must be ongoing and from a foreground service to be considered.
        if (!hasForegroundService || !hasOngoing) {
            AppLogger.v("Notification is not from a foreground service or not ongoing. Excluded from call detection.")
            return false
        }
        val channelId = notification.channelId ?: return false
        // Look for call related tokens in the app channel ID.
        val channelIdCheck = EXCLUDED_CALL_CHANNEL_TOKENS.none { channelId.contains(it, ignoreCase = true) } && CALL_CHANNEL_TOKENS.any { channelId.contains(it, ignoreCase = true) }

        return channelIdCheck.also {
            if (it) {
                AppLogger.v("Notification channel ID $channelId is considered call related.")
            } else {
                AppLogger.v("Notification channel ID $channelId is not considered call related.")
            }
        }
    }

    /**
     * Determines whether the current notification state represents an ongoing call (OFFHOOK).
     * This should only be called once we know and locked a notification as a call notification.
     * @return True if ongoing, false otherwise.
     */
    private fun isCallOngoing(notification: Notification, extras: Bundle): Boolean {
        val rawCallType = extras.getInt(Notification.EXTRA_CALL_TYPE, Notification.CallStyle.CALL_TYPE_UNKNOWN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) { // Android 14+ (API 14)
            when (rawCallType) {
                Notification.CallStyle.CALL_TYPE_INCOMING,
                Notification.CallStyle.CALL_TYPE_SCREENING -> return false.also {
                    AppLogger.v("Detected Extra CallStyle type as INCOMING or SCREENING. Inferring call is NOT ongoing.")
                }
                Notification.CallStyle.CALL_TYPE_ONGOING -> return true.also {
                    AppLogger.v("Detected Extra CallStyle type as ONGOING. Inferring call is ongoing.")
                }
            }
        }

        // If no answer/decline option when using CallStyle only (CallStyle only to reduce incoming call false ongoing detections of third-party apps),
        // or if hangup is here in general (including third-party), we can assume it's ongoing.
        val hasAnswerOrDecline = BundleCompat.getParcelable(extras, Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java) != null ||
                BundleCompat.getParcelable(extras, Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java) != null
        val hasHangup = BundleCompat.getParcelable(extras, Notification.EXTRA_HANG_UP_INTENT, PendingIntent::class.java) != null
        val hasOngoingFlag = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 // legacy / pre-Android 14 detection, but prone to false positive when used alone
        val isCallStyle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && extras.getString(Notification.EXTRA_TEMPLATE) == Notification.CallStyle::class.java.name

        if (( (!hasAnswerOrDecline && isCallStyle) || hasHangup) && hasOngoingFlag) {
            AppLogger.v("Detected ongoing call based on answer/decline intent or hangup intent, and ongoing flag.")
            return true
        }

        // When ongoing flag is here, if a chronometer counting up only is present, consider the call as ongoing.
        if (extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) && !extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false) && hasOngoingFlag) {
            AppLogger.v("Detected ongoing call based on chronometer counting up and ongoing flag.")
            return true
        }

        // Fallback for third-party, look for actions that indicate an ongoing event
        for (action in notification.actions.orEmpty()) {
            @Suppress("SwitchIntDef")
            when (action.semanticAction) {
                Notification.Action.SEMANTIC_ACTION_MUTE,
                Notification.Action.SEMANTIC_ACTION_UNMUTE,
                Notification.Action.SEMANTIC_ACTION_PAUSE,
                Notification.Action.SEMANTIC_ACTION_STOP -> return true.also {
                    AppLogger.v("Detected ongoing call based on semantic action ${action.semanticAction}.")
                }
            }
        }

        // Last resort fallback, check phone audio mode. We assume at 100% here that the notification we have is locked and is the actual call.
        return audioModeResolver.isCurrentlyInsideCall().also {
            AppLogger.v("Detected ongoing call based on phone global audio mode (inside call).")
        }
    }

    /**
     * Resolves the call direction (incoming or outgoing) based on notification extras, actions, and phone state.
     * @param notification The notification to analyze.
     * @param extras The extras bundle from the notification.
     * @return The resolved [CallDirection].
     */
    private fun resolveDirection(notification: Notification, extras: Bundle,): CallDirection {
        val hasAnswerOrDecline = BundleCompat.getParcelable(extras, Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java) != null ||
                BundleCompat.getParcelable(extras, Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java) != null
        val hasHangup = BundleCompat.getParcelable(extras, Notification.EXTRA_HANG_UP_INTENT, PendingIntent::class.java) != null

        // Android 14+ CallStyle: use the call type determine direction. Good for incoming only. Other generic notification may also use this.
        when (extras.getInt(Notification.EXTRA_CALL_TYPE, Notification.CallStyle.CALL_TYPE_UNKNOWN)) {
            Notification.CallStyle.CALL_TYPE_INCOMING,
            Notification.CallStyle.CALL_TYPE_SCREENING -> {
                AppLogger.v("Detected Extra CallStyle type as INCOMING or SCREENING. Inferring call direction as INCOMING.")
                return CallDirection.INCOMING
            }
            // We could assume that CALL_TYPE_ONGOING is outgoing if it's the first time we see the notification, but I'm not sure its ALWAYS guaranteed.
        }

        // 100% reliable for CallStyle. May also work with third-party if they use the intent strings provided by Android.
        if (hasHangup && !hasAnswerOrDecline) {
            AppLogger.v("Detected hangup action without answer/decline actions. Inferring call direction as OUTGOING.")
            return CallDirection.OUTGOING
        } else if (hasAnswerOrDecline && !hasHangup) {
            AppLogger.v("Detected answer/decline actions without hangup action. Inferring call direction as INCOMING.")
            return CallDirection.INCOMING
        }

        // Fallback detection for non-CallStyle, more generic attempt

        // Try to look for semantic in the actions registered in the notifications.
        for (action in notification.actions.orEmpty()) {
            @Suppress("SwitchIntDef")
            when (action.semanticAction) {
                Notification.Action.SEMANTIC_ACTION_CALL,
                Notification.Action.SEMANTIC_ACTION_DELETE,
                Notification.Action.SEMANTIC_ACTION_PLAY -> {
                    AppLogger.v("Detected semantic action ${action.semanticAction}, inferring call direction as INCOMING.")
                    return CallDirection.INCOMING
                }
                Notification.Action.SEMANTIC_ACTION_MUTE,
                Notification.Action.SEMANTIC_ACTION_PAUSE,
                Notification.Action.SEMANTIC_ACTION_UNMUTE,
                Notification.Action.SEMANTIC_ACTION_STOP -> {
                    AppLogger.v("Detected semantic action ${action.semanticAction}, inferring call direction as OUTGOING.")
                    return CallDirection.OUTGOING
                }
            }
        }

        // If the audio mode is currently in ringtone mode, we can assume it's an incoming call.
        val isRingingAudioMode = audioModeResolver.isRingtoneMode()
        if (isRingingAudioMode) {
            return CallDirection.INCOMING
        }

        // More prone to false positive, we try to dynamically find any boolean key that may indicate a direction.
        for (key in extras.keySet()) {
            val hasIncoming = key.contains("incoming", ignoreCase = true)
            val hasOutgoing = key.contains("outgoing", ignoreCase = true)
            if (!hasIncoming && !hasOutgoing) continue

            val isTrue: Boolean
            try {
                // Look ugly, but we can't default the value to null
                val asFalse = extras.getBoolean(key, false)
                val asTrue = extras.getBoolean(key, true)
                if (asFalse != asTrue) continue // Not a boolean, skip
                isTrue = asFalse
            } catch (e: BadParcelableException) {
                AppLogger.d("Skipping unparcelable extra for key: $key", e)
                continue
            }

            if (hasIncoming) {
                return if (isTrue) {
                    AppLogger.v("Resolved incoming call direction from explicit bundle key: $key")
                    CallDirection.INCOMING
                } else {
                    AppLogger.v("Resolved outgoing call direction from explicit bundle key: $key")
                    CallDirection.OUTGOING
                }
            }

            if (hasOutgoing) {
                return if (isTrue) {
                    AppLogger.v("Resolved outgoing call direction from explicit bundle key: $key")
                    CallDirection.OUTGOING
                } else {
                    AppLogger.v("Resolved incoming call direction from explicit bundle key: $key")
                    CallDirection.INCOMING
                }
            }
        }

        // Could not find / guess, assume outgoing.
        AppLogger.d("Could not resolve call direction from notification extras. Defaulting to OUTGOING.")
        return CallDirection.OUTGOING
    }

    /**
     * Attempts to extract a [Person] object from the notification extras, using various known keys and fallbacks.
     * @param extras The extras bundle from the notification.
     * @return The extracted [Person] if found, or null if not found.
     */
    fun extractPerson(extras: Bundle): Person? {
        try {
            // CallStyle variant.
            @Suppress("InlinedApi")
            BundleCompat.getParcelable(extras, Notification.EXTRA_CALL_PERSON, Person::class.java)?.let { return it.also { AppLogger.v("Resolved Person from EXTRA_CALL_PERSON") } }

            // CallStyle + sometimes used by some third-party apps
            BundleCompat.getParcelableArrayList(extras, Notification.EXTRA_PEOPLE_LIST, Person::class.java)?.firstOrNull()?.let { return it.also { AppLogger.v("Resolved Person from EXTRA_PEOPLE_LIST") } }

            // Some third-party apps may try to use the intent for messaging style instead
            BundleCompat.getParcelable(extras, Notification.EXTRA_MESSAGING_PERSON, Person::class.java)?.let { return it.also { AppLogger.v("Resolved Person from EXTRA_MESSAGING_PERSON") } }

            // Legacy deprecated EXTRA_PEOPLE that contains a list of raw URIs, may be used by some third-party
            @Suppress("DEPRECATION")
            val legacyPeople = extras.getStringArray(Notification.EXTRA_PEOPLE) ?: extras.getStringArrayList(Notification.EXTRA_PEOPLE)?.toTypedArray()

            legacyPeople?.firstOrNull { it.isNotBlank() }?.let { rawUri ->
                return Person.Builder()
                    .setUri(rawUri)
                    .build().also {
                        AppLogger.v("Resolved Person from legacy EXTRA_PEOPLE URI: $rawUri")
                    }
            }
        } catch (e: Exception) {
            AppLogger.w("Failed to parse Person from notification extras", e)
        }

        return null
    }


    /**
     * Attempts to extract phone number from an associated [Person] object or from the notification text fields.
     *
     * @return The extracted phone number if found, or null if not found.
     */
    private fun extractPhoneNumber(notification: Notification, person: Person?): String? {
        var phoneNumber: String? = null
        val personUriString = person?.uri

        if (personUriString != null) {
            val uri = runCatching { personUriString.toUri() }.getOrNull()
            if (uri != null) {
                // https://developer.android.com/reference/androidx/core/app/Person#getUri()
                when {
                    uri.scheme.equals("tel", ignoreCase = true) -> {
                        AppLogger.v("Resolved phone number from tel URI: ${uri.schemeSpecificPart}")
                        phoneNumber = uri.schemeSpecificPart
                    }
                    uri.scheme.equals("content", ignoreCase = true) -> {
                        AppLogger.v("Attempting to resolve phone number from contact content URI: $uri")
                        phoneNumber = resolveContactPhoneNumber(uri)
                    }
                    else -> {
                        AppLogger.v("Unknown URI scheme, ignoring: $personUriString")
                        AppLogger.w("Unknown URI scheme in Person URI. Cannot extract phone number. Debug build will log the full URI.")
                    }
                }
            }
        }

        val displayName = person?.name?.toString()
        if (phoneNumber == null && displayName != null) {
            if (PHONE_LIKE_REGEX.matches(displayName)) {
                AppLogger.v("Resolved phone number from Person display name: $displayName")
                phoneNumber = displayName
            }
        } else if (phoneNumber == null) {
            // Fallback to trying to find a phone number in the notification text inputs
            val candidates = listOfNotNull(
                notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
                notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
                notification.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString(),
                notification.extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString(),
            )

            phoneNumber = candidates.firstNotNullOfOrNull { text -> PHONE_LIKE_REGEX.find(text)?.value }
            if (phoneNumber != null) {
                AppLogger.v("Resolved phone number from notification text: $phoneNumber")
            }
        }

        return phoneNumber
    }

    /**
     * Resolves contact phone number from a contact content URI using [ContentResolver].
     * @param contactUri The URI of the contact to resolve.
     * @return The resolved phone number if found, or null if not found.
     */
    private fun resolveContactPhoneNumber(contactUri: Uri): String? {
        if (!PermissionChecks.hasContactsPermission(this)) return null
        try {
            val queryUri = contactUri.buildUpon()
                .appendPath(ContactsContract.Contacts.Data.CONTENT_DIRECTORY)
                .build()

            val cursor = contentResolver.query(
                queryUri,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE),
                null
            )

            if (cursor == null) {
                AppLogger.w("ContentResolver returned a null cursor for contact URI.")
                return null
            }

            cursor.use {
                if (it.moveToFirst()) {
                    return it.getString(0).also { AppLogger.v("Successfully resolved phone number from contact content URI.") }
                } else {
                    AppLogger.w("No phone number records found for the given contact URI.")
                    return null
                }
            }
        } catch (e: Exception) {
            AppLogger.e("Exception encountered while resolving contact phone number.", e)
            return null
        }
    }
}