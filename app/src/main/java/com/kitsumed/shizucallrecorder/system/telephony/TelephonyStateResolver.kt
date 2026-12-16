/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.system.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.kitsumed.shizucallrecorder.utils.AppLogger

class TelephonyStateResolver(val context: Context) {
    companion object {
        /**
         * Returns the SIM slot index of the given [SubscriptionInfo].
         * @return The SIM slot index, or [SubscriptionManager.INVALID_SIM_SLOT_INDEX] if [subscriptionInfo] is null.
         */
        fun getSubscriptionSimSlotIndex(subscriptionInfo: SubscriptionInfo?): Int {
            return subscriptionInfo?.simSlotIndex ?: SubscriptionManager.INVALID_SIM_SLOT_INDEX
        }
    }
    private val appContext = context.applicationContext

    private val telephonyManager: TelephonyManager? by lazy {
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    }
    private val subscriptionManager: SubscriptionManager? by lazy {
        appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
    }

    /**
     * Returns the [SubscriptionInfo] of the SIM that is currently in a call state (OFFHOOK or RINGING).
     * Will return null in a dual-call scenario (if two SIM are in call at the same time).
     *
     * This allows us to get information about the SIM/Carrier that is currently in a call.
     *
     * @return The [SubscriptionInfo] of the SIM in a call state, or null if failure or none are in a call state.
     */
    fun getSubscriptionInfoForActiveCall(): SubscriptionInfo? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null

        return try {
            // Look at active subscriptions (SIMs) and check if any of them is in a call state (OFFHOOK or RINGING).
            val activeSubs = subscriptionManager?.activeSubscriptionInfoList ?: return null

            val offhookSubs = mutableListOf<SubscriptionInfo>()
            val ringingSubs = mutableListOf<SubscriptionInfo>()

            for (info in activeSubs) {
                val subTm = telephonyManager?.createForSubscriptionId(info.subscriptionId) ?: continue
                val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    subTm.callStateForSubscription
                } else {
                    @Suppress("DEPRECATION")
                    subTm.callState
                }

                when (state) {
                    TelephonyManager.CALL_STATE_OFFHOOK -> offhookSubs.add(info)
                    TelephonyManager.CALL_STATE_RINGING -> ringingSubs.add(info)
                }
            }

            if (offhookSubs.isNotEmpty()) {
                if (offhookSubs.size > 1) {
                    AppLogger.w("Cannot known which subscription to get, multiple SIMs are in a OFFHOOK state (${offhookSubs.size}). Returning null.")
                    return null
                }
                return offhookSubs.single()
            }

            if (ringingSubs.size > 1) {
                AppLogger.w("Cannot known which subscription to get, multiple SIMs are in a RINGING state (${ringingSubs.size}). Returning null.")
                return null
            }

            ringingSubs.singleOrNull()
        } catch (e: Exception) {
            AppLogger.e("Failed to get SubscriptionInfo for active call", e)
            null
        }
    }
}