package ru.gsmbridge.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccount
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

    fun getSlotForSubscriptionId(subId: Int): Int =
        getSlotForSubscriptionId(subId, getActiveSubscriptions())

    fun getSlotForSubscriptionId(subId: Int, subs: List<SubscriptionInfo>): Int =
        subs.firstOrNull { it.subscriptionId == subId }?.simSlotIndex
            ?: subs.minOfOrNull { it.simSlotIndex }
            ?: 0

    fun getCarrierNameForSlot(slot: Int): String? {
        return getActiveSubscriptions().firstOrNull { it.simSlotIndex == slot }?.carrierName?.toString()
    }

    /** Formats active SIMs for the server dashboard, e.g. "SIM 1 (MTS) · SIM 2 (MegaFon)". */
    fun formatActiveSummary(): String {
        return getActiveSubscriptions()
            .sortedBy { it.simSlotIndex }
            .joinToString(" · ") { sub ->
                val carrier = sub.carrierName?.toString()?.trim().orEmpty()
                if (carrier.isNotEmpty()) "SIM ${sub.simSlotIndex + 1} ($carrier)" else "SIM ${sub.simSlotIndex + 1}"
            }
    }

    @SuppressLint("MissingPermission")
    fun getPhoneAccountHandleForSlot(slot: Int): PhoneAccountHandle? {
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        val subs = getActiveSubscriptions().sortedBy { it.simSlotIndex }
        val targetSub = subs.firstOrNull { it.simSlotIndex == slot } ?: return null
        val subId = targetSub.subscriptionId
        val triples = subs.map { Triple(it.simSlotIndex, it.subscriptionId, it.iccId ?: "") }
        val allHandles = runCatching { telecom.callCapablePhoneAccounts }.getOrDefault(emptyList())
        val simHandles = allHandles.filter { h ->
            runCatching {
                telecom.getPhoneAccount(h)?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) == true
            }.getOrDefault(false)
        }.ifEmpty {
            allHandles.filter { it.componentName?.packageName == "com.android.phone" }.ifEmpty { allHandles }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)?.let { tm ->
                simHandles.firstOrNull { h -> runCatching { tm.getSubscriptionId(h) }.getOrNull() == subId }?.let { return it }
            }
        }
        simHandles.firstOrNull { h -> resolveSubMatch(h.id ?: "", triples) == slot }?.let { return it }
        return if (simHandles.size == subs.size) {
            simHandles.getOrNull(subs.indexOfFirst { it.simSlotIndex == slot })
        } else null
    }

    @SuppressLint("MissingPermission")
    fun resolveSlotFromHandle(handle: PhoneAccountHandle?): Int {
        if (handle != null && Build.VERSION.SDK_INT >= 30) {
            val subId = (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)?.let { tm ->
                runCatching { tm.getSubscriptionId(handle) }.getOrNull()
            }
            if (subId != null && subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                val subs = getActiveSubscriptions()
                subs.firstOrNull { it.subscriptionId == subId }?.let { return it.simSlotIndex }
            }
        }
        return resolveSlotFromAccountId(handle?.id ?: "")
    }

    /** Resolves SIM slot from either subscriptionId or iccId (MIUI CallLog often stores iccId). */
    fun resolveSlotFromAccountId(accountId: String): Int =
        resolveSlotFromAccountId(accountId, getActiveSubscriptions())

    fun resolveSlotFromAccountId(accountId: String, subs: List<SubscriptionInfo>): Int =
        matchSlotIndex(accountId, subs.map { Triple(it.simSlotIndex, it.subscriptionId, it.iccId ?: "") })

    companion object {
        /** Returns matching simSlotIndex or null when accountId does not uniquely match a subscription. */
        private fun resolveSubMatch(accountId: String, subs: List<Triple<Int, Int, String>>): Int? {
            if (accountId.isBlank()) return null
            val lower = accountId.lowercase().trimEnd('f')
            for ((slot, subId, rawIcc) in subs) {
                val subIdStr = subId.toString()
                val icc = rawIcc.lowercase().trimEnd('f')
                val subMatch = Regex("""(?:^|\D)sub=${Regex.escape(subIdStr)}(?:\D|$)""").containsMatchIn(accountId)
                if (accountId == subIdStr || subMatch || (icc.length >= 6 && lower.contains(icc))) {
                    return slot
                }
            }
            val parsed = accountId.toIntOrNull()
            if (parsed != null) {
                subs.firstOrNull { it.second == parsed }?.let { return it.first }
            }
            // Fall back to 12-char ICCID prefix only if it uniquely identifies one SIM (same-carrier SIMs share prefixes)
            val prefixHits = subs.filter { (_, _, rawIcc) ->
                val icc = rawIcc.lowercase().trimEnd('f')
                icc.length >= 12 && lower.contains(icc.take(12))
            }
            return if (prefixHits.size == 1) prefixHits[0].first else null
        }

        /** Pure helper: each triple is (simSlotIndex, subscriptionId, iccId). */
        internal fun matchSlotIndex(accountId: String, subs: List<Triple<Int, Int, String>>): Int {
            return resolveSubMatch(accountId, subs) ?: subs.minOfOrNull { it.first } ?: 0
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
                ss?.cellSignalStrengths?.firstOrNull()?.dbm?.takeIf { it in -150..-1 }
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

    @SuppressLint("MissingPermission")
    fun getActiveDataNetworkType(): String? {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val dataSubId = runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
            .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val dataTm = if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            tm.createForSubscriptionId(dataSubId)
        } else tm
        val type = runCatching { dataTm.dataNetworkType }.getOrDefault(0)
        return networkTypeName(type).takeIf { !it.startsWith("UNKNOWN") }
    }

    private fun networkTypeName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_EVDO_B,
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_1xRTT,
        @Suppress("DEPRECATION")
        TelephonyManager.NETWORK_TYPE_IDEN -> "2G"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "VoWiFi"
        else -> "UNKNOWN($type)"
    }
}
