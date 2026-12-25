/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.callDetection.incall

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.data.call.RawCallData
import com.kitsumed.shizucallrecorder.services.RecordingDecisionEngine
import com.kitsumed.shizucallrecorder.system.audio.AudioModeResolver
import com.kitsumed.shizucallrecorder.system.telephony.TelephonyStateResolver
import com.kitsumed.shizucallrecorder.utils.AppLogger
import com.kitsumed.shizucallrecorder.utils.PhoneNumberManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * InCallService implementation responsible for detecting call state changes and relaying them to the [RecordingDecisionEngine].
 * This is the primary call detection method for Android 12+ devices, leveraging the latest Telecom framework capabilities.
 *
 * Note: This service is designed to track only one call at a time. Parallel calls (e.g. call waiting, second incoming call) are not currently supported in this implementation.
 * We would first need to rework the whole recording logic.
 *
 * -- Support Guide for Maintainers --
 * This services works because Android 12+ added a single OR statement that checks for MANAGE_ONGOING_CALLS AppOps inside InCallController.
 * We are binding as a companion/system-non-ui app, "IN_CALL_SERVICE_TYPE_NON_UI".
 * To ensure in future Android releases that they did not change this logic, we must check InCallController source code.
 * Android 11 (no AppOps, impossible to use): https://cs.android.com/android/platform/superproject/+/android11-release:packages/services/Telecomm/src/com/android/server/telecom/InCallController.java;l=1476-1486
 * Android 12 (works) : https://cs.android.com/android/platform/superproject/+/android12-release:packages/services/Telecomm/src/com/android/server/telecom/InCallController.java;l=1818-1829
 * Android 17 (works) : https://cs.android.com/android/platform/superproject/+/android-17.0.0_r1:packages/services/Telecomm/src/com/android/server/telecom/InCallController.java;l=2797-2809
 *
 * We can also quickly check that we are binding as NON_UI by running with adb "adb shell telecom is-non-ui-in-call-service-bound com.kitsumed.shizucallrecorder" while a call is ongoing.
 * For more detailed information, look at kitsumed comment: https://github.com/kitsumed/ShizuCallRecorder/issues/4#issuecomment-4524107187
 */
@RequiresApi(Build.VERSION_CODES.S) // Call detection method only available on Android 12+ for us. This hide warnings of previous API deprecations.
class InCallService : InCallService() {

    private lateinit var appPreferences: AppPreferences
    private lateinit var audioModeResolver: AudioModeResolver
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Reference to the currently tracked call. This implementation is designed to track only one call at a time. */
    private var activeTrackedCall: Call? = null
    /** Calls that were explicitly ignored and should not be locked on after the tracked primary call ends. */
    private val ignoredCalls = mutableSetOf<Call>()

    /** Flag to ensure the [RecordingDecisionEngine] pipeline is only executed once per call session.*/
    private var isPipelineExecuted = false

    // Callback reference used to safely manage the listener lifespan
    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            handleCallStateChanged(call, state)
        }
    }

    override fun onCreate() {
        super.onCreate()
        appPreferences = AppPreferences(this)
        audioModeResolver = AudioModeResolver(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { serviceScope.cancel() } // Prevent garbage collection issue, close and free the task if any
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        AppLogger.v("Received onCallAdded callback for call: ${call.details}")

        // Prevent dual-call scenario. Could be supported with InCallService, but would require a rework of how the recording logic works.
        if (activeTrackedCall != null) {
            AppLogger.d("Parallel call detected. Ignoring new call, dual-call scenario is not currently supported with InCallService implementation.")
            return
        }

        trackCall(call)
    }

    // NOTE: Some OEMs (ex: Samsung) have already in the past broken this callback
    // (https://github.com/chenxiaolong/BCR/commit/b86fa503bcb7b72f3dc39457e89e5ad5aa197c80).
    // This BCR issue is regarding an Android version we do not support (9-10), but it's worth keeping in mind for future debugging.
    // We also should not check PhoneAccountHandle here as some OEMs have reports of setting it to null in some specific call states.
    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        AppLogger.v("Received onCallRemoved callback for call: ${call.details}")
        ignoredCalls.remove(call)

        // Ensure we are tearing down the precise call that we were tracking
        if (call == activeTrackedCall) {
            AppLogger.i("Primary call session disconnected. Releasing callbacks. Ending recording.")
            releasePrimaryTrackedCall()
        } else {
            AppLogger.d("Received onCallRemoved for non-primary call. Ignoring.")
        }
    }

    /**
     * Handles the state change of the tracked call. If the call becomes active, it triggers the [RecordingDecisionEngine] pipeline to determine if recording should start.
     * @param call The [Call] object whose state has changed.
     * @param state A duplicate of `call.details.state`, provided for convenience. This is here to match the signature of the [Call.Callback.onStateChanged] method.
     */
    private fun handleCallStateChanged(call: Call, state: Int) {
        AppLogger.v("Received onStateChanged callback for call: ${call.details}, current state: $state")
        // Restrict state change handling to the primary tracked call. This prevents issues with parallel calls (not supported in this implementation).
        if (call != activeTrackedCall) return
        AppLogger.d("Primary call state changed to ${callStateToString(call.details.state)} (${call.details.state})")

        // https://github.com/kitsumed/ShizuCallRecorder/issues/81 Dual-SIM users may have null AccountHandle due to OEM bug, causing crash.
        if (call.details.accountHandle == null) {
            AppLogger.d("This call AccountHandle is null. Ignoring state change as we cannot proceed with our checks.")
            return
        }

        val telecomManager = this.getSystemService(TELECOM_SERVICE) as? TelecomManager
        // Name of the app package responsible for this call (e.g. system dialer, default dialer, or a third-party app)
        val packageName = call.details.accountHandle.componentName.packageName
        val isCallFromSystemDialer = packageName == telecomManager?.systemDialerPackage ||
                packageName == telecomManager?.defaultDialerPackage || // Could be a third-party dialer, but it also means it handle carriers calls.
                packageName == "com.android.phone"

        // If the call is from a third-party app and the user has disabled third-party call recording, we should free the primary lock and not trigger the recording pipeline.
        if (!isCallFromSystemDialer && !appPreferences.isRecordThirdPartyCallsEnabled()) {
            AppLogger.i("Tracked call resolved to package $packageName (not system/default dialer). Releasing the primary lock because third-party recording is disabled.")
            ignoredCalls.add(call)
            releasePrimaryTrackedCall()
            return
        }

        if (state == Call.STATE_ACTIVE) {
            // Stop here if we've already executed the RecordingDecision pipeline (so it started the foreground service)
            // This prevents multiple triggers if the state changes during the call session.
            if (isPipelineExecuted) return
            isPipelineExecuted = true
            AppLogger.i("Primary call became ACTIVE. Triggering Decision Engine Pipeline.")

            val details = call.details
            val rawNumber = details.handle?.schemeSpecificPart

            val direction = when (details.callDirection) {
                Call.Details.DIRECTION_INCOMING -> CallDirection.INCOMING
                Call.Details.DIRECTION_OUTGOING -> CallDirection.OUTGOING
                else -> CallDirection.OUTGOING // Default to OUTGOING if direction is unknown
            }

            // First attempt to get the name from the user contacts list, then fallback to the telecom-provided caller name
            // (which may be defined by the caller or a third-party app)
            val osCallerName = details.contactDisplayName ?: details.callerDisplayName

            val isSelfManaged = details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)
            val isVoip = details.hasProperty(Call.Details.PROPERTY_VOIP_AUDIO_MODE) // VoIP means audio is routed outside MediaRecorder, we must use AudioPlayback.
            val isWifiCall = details.hasProperty(Call.Details.PROPERTY_WIFI)
            val currentSimSlot = TelephonyStateResolver.getSubscriptionSimSlotIndex(getCallSubscriptionInfo(call)) // Will only be valid for carriers call
            AppLogger.d("Primary call details - isSelfManaged: $isSelfManaged, isVoip: $isVoip, isWifiCall: $isWifiCall, simSlotIndex: $currentSimSlot")
            serviceScope.launch {
                val rawCallData = RawCallData(
                    rawPhoneNumber = PhoneNumberManager.normalisePhoneNumber(rawNumber.orEmpty()),
                    direction = direction,
                    osProvidedCallerName = osCallerName,
                    simSlotIndex = currentSimSlot,
                    packageName = packageName,
                    // Wi-Fi call may use the same audio logic as VoIP on certain device/telecom carriers so we confirm with the audio mode. issue #136 & #183
                    // VoIP audio mode check introduce some MS delay so if we know the call itself reports as VoIP we skip the check
                    isCallAudioVoIpBased = isVoip || (isWifiCall && audioModeResolver.isVoipAudioModeWithRetry()),
                )

                val intentSentSuccessfully = RecordingDecisionEngine.getInstance(this@InCallService).executeDecisionPipeline(rawCallData)

                // If the Intent IPC pipeline fails structurally (e.g. FGS launching exception), reset flag to allow retries
                if (!intentSentSuccessfully) {
                    AppLogger.e("Failed to start recording foreground service, intent dispatch failed. Resetting execution flag.")
                    isPipelineExecuted = false
                }
            }
        }
    }

    /**
     * Initializes tracking for the given [call], registering the state callback.
     */
    private fun trackCall(call: Call) {
        // Assign and register tracking handles
        activeTrackedCall = call
        call.registerCallback(callCallback)
        AppLogger.i("Primary call session detected and tracking initialized. Current state is: ${callStateToString(call.details.state)} (${call.details.state})")

        // Edge Case: If the call is already active when we receive it
        if (call.details.state == Call.STATE_ACTIVE) {
            AppLogger.d("Tracked call is already in ACTIVE state. Triggering handleCallStateChanged directly.")
            handleCallStateChanged(call, Call.STATE_ACTIVE)
        }
    }

    /**
     * Finds the next active call if any, with a priority filter for most active states.
     * @param ignoring The call currently being released, so we can ignore it.
     */
    private fun findNextTrackableCall(ignoring: Call): Call? {
        return calls
            .asSequence()
            .filter { it != ignoring && it !in ignoredCalls }
            .filter {
                val state = it.details?.state
                // Ignore ending/ended calls
                state != null && state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING
            }
            .maxByOrNull {
                // Orders the elements by priority and take the first one once all processed.
                when (it.details.state) {
                    Call.STATE_ACTIVE -> 2
                    Call.STATE_RINGING, Call.STATE_DIALING, Call.STATE_CONNECTING -> 1
                    else -> 0
                }
            }
    }

    /**
     * Releases the currently tracked primary call, unregistering its callback and ending any active recording session if necessary.
     */
    private fun releasePrimaryTrackedCall() {
        val trackedCall = activeTrackedCall ?: return

        // Sever the listener relation to prevent framework memory leaks
        trackedCall.unregisterCallback(callCallback)

        // If an intent (Record or Standby) was successfully pushed to the FGS, we must shut it down
        if (isPipelineExecuted) {
            RecordingDecisionEngine.getInstance(this).endRecordingSession()
            isPipelineExecuted = false
        }

        // Flush the object reference to fully accept new calls down the road
        activeTrackedCall = null

        // Lock onto the next ongoing/pending call if one is already present
        val nextCall = findNextTrackableCall(trackedCall)
        if (nextCall != null) {
            AppLogger.i("Found another active call in the calls list. Locking on it.")
            trackCall(nextCall)
        }
    }

    /**
     * Converts a call state integer to a human-readable string for logging purposes.
     * @param state The call state integer (e.g., Call.STATE_ACTIVE).
     * @return A string representation of the call state.
     */
    private fun callStateToString (state: Int): String {
        return when (state) {
            Call.STATE_NEW -> "NEW"
            Call.STATE_DIALING -> "DIALING"
            Call.STATE_RINGING -> "RINGING"
            Call.STATE_HOLDING -> "HOLDING"
            Call.STATE_ACTIVE -> "ACTIVE"
            Call.STATE_DISCONNECTED -> "DISCONNECTED"
            Call.STATE_SELECT_PHONE_ACCOUNT -> "SELECT_PHONE_ACCOUNT"
            else -> "UNKNOWN_STATE($state)"
        }
    }

    /**
     * Retrieves the [SubscriptionInfo] for the SIM associated with the given call.
     * @return The [SubscriptionInfo] for the SIM, or null if unavailable or permission denied.
     */
    fun getCallSubscriptionInfo(call: Call): SubscriptionInfo? {
        val accountHandle = call.details?.accountHandle ?: return null
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        try {
            val subscriptionManager = getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val telephonyManager = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
            val subId = telephonyManager.getSubscriptionId(accountHandle)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                return subscriptionManager.getActiveSubscriptionInfo(subId)
            }
        } catch (e: Exception) {
            AppLogger.e("Failed to get SIM info.", e)
        }
        return null
    }
}