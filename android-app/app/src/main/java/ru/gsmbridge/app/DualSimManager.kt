package ru.gsmbridge.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SignalStrength
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject

class DualSimManager(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun getActiveSubscriptions(): List<SubscriptionInfo> {
        val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        return runCatching { sm.activeSubscriptionInfoList ?: emptyList() }.getOrDefault(emptyList())
    }

    fun getSubscriptionIdForSlot(slot: Int): Int? {
        return getActiveSubscriptions().firstOrNull { it.simSlotIndex == slot }?.subscriptionId
    }

    fun getSlotForSubscriptionId(subId: Int): Int {
        return getActiveSubscriptions().firstOrNull { it.subscriptionId == subId }?.simSlotIndex ?: 0
    }

    fun getCarrierNameForSlot(slot: Int): String? {
        return getActiveSubscriptions().firstOrNull { it.simSlotIndex == slot }?.carrierName?.toString()
    }

    @SuppressLint("MissingPermission")
    fun getPhoneAccountHandleForSlot(slot: Int): PhoneAccountHandle? {
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        val subId = getSubscriptionIdForSlot(slot) ?: return null
        val allHandles = runCatching { telecom.callCapablePhoneAccounts }.getOrDefault(emptyList())
        val simHandles = allHandles.filter { it.componentName?.packageName == "com.android.phone" }.ifEmpty { allHandles }
        return simHandles.firstOrNull { h ->
            val id = h.id ?: ""
            id == subId.toString() || id.contains("sub=$subId")
        } ?: simHandles.getOrNull(slot)
    }

    @SuppressLint("MissingPermission")
    fun resolveSlotFromHandle(handle: PhoneAccountHandle?): Int {
        return resolveSlotFromAccountId(handle?.id ?: "")
    }

    /** Resolves SIM slot from either subscriptionId or iccId (MIUI CallLog often stores iccId). */
    fun resolveSlotFromAccountId(accountId: String): Int {
        val subs = getActiveSubscriptions().map { Triple(it.simSlotIndex, it.subscriptionId, it.iccId ?: "") }
        return matchSlotIndex(accountId, subs)
    }

    companion object {
        /** Pure helper: each triple is (simSlotIndex, subscriptionId, iccId). */
        internal fun matchSlotIndex(accountId: String, subs: List<Triple<Int, Int, String>>): Int {
            if (accountId.isBlank()) return 0
            val lower = accountId.lowercase()
            for ((slot, subId, rawIcc) in subs) {
                val subIdStr = subId.toString()
                val icc = rawIcc.lowercase()
                if (accountId == subIdStr || accountId.contains("sub=$subIdStr") || (icc.length >= 6 && lower.contains(icc.take(12)))) {
                    return slot
                }
            }
            val parsed = accountId.toIntOrNull() ?: return 0
            return subs.firstOrNull { it.second == parsed }?.first ?: 0
        }
    }

    @SuppressLint("MissingPermission")
    fun buildSimsJson(): JSONArray {
        val arr = JSONArray()
        val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        for (sub in getActiveSubscriptions().sortedBy { it.simSlotIndex }) {
            val subTm = tm.createForSubscriptionId(sub.subscriptionId)
            val ss: SignalStrength? = runCatching { subTm.signalStrength }.getOrNull()
            val level = ss?.level ?: -1
            val dbm = if (Build.VERSION.SDK_INT >= 29) {
                ss?.cellSignalStrengths?.firstOrNull()?.dbm
            } else null
            arr.put(JSONObject().apply {
                put("sim_slot", sub.simSlotIndex)
                put("subscription_id", sub.subscriptionId)
                put("carrier_name", sub.carrierName?.toString() ?: "")
                put("signal_dbm", dbm ?: JSONObject.NULL)
                put("signal_level", level)
                put("network_type", networkTypeName(runCatching { subTm.voiceNetworkType }.getOrDefault(0)))
                put("is_roaming", runCatching { sm.isNetworkRoaming(sub.subscriptionId) }.getOrDefault(false))
                put("volte_enabled", false) // Verified per-device in Phase 0
            })
        }
        return arr
    }

    private fun networkTypeName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "VoWiFi"
        else -> "UNKNOWN($type)"
    }
}
