package ru.gsmbridge.app

import android.content.Context
import ru.gsmbridge.shared.SharedHelpers
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

class BridgeConfig(context: Context) {
    // MODE_PRIVATE is used intentionally over deprecated EncryptedSharedPreferences for reliable unattended BOOT_COMPLETED recovery after power loss on rooted devices.
    private val prefs = context.getSharedPreferences("gsm_bridge_prefs", Context.MODE_PRIVATE)

    var mode: String
        get() = prefs.getString("mode", "p2p") ?: "p2p" // "p2p", "mqtt", "cf" or "vps"
        set(value) = prefs.edit().putString("mode", value).apply()

    var cfWorkerUrl: String
        get() = prefs.getString("cf_worker_url", "")?.trim()?.trimEnd('/') ?: ""
        set(value) = prefs.edit().putString("cf_worker_url", value.trim().trimEnd('/')).apply()

    var cfPhoneToken: String
        get() = prefs.getString("cf_phone_token", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("cf_phone_token", value.trim()).apply()

    var vpsPhoneToken: String
        get() = prefs.getString("vps_phone_token", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("vps_phone_token", value.trim()).apply()

    var mqttBrokerUrl: String
        get() = prefs.getString("mqtt_broker_url", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("mqtt_broker_url", value.trim()).apply()

    var turnUrl: String
        get() = prefs.getString("turn_url", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("turn_url", value.trim()).apply()

    var turnUser: String
        get() = prefs.getString("turn_user", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("turn_user", value.trim()).apply()

    var turnPass: String
        get() = prefs.getString("turn_pass", "")?.trim() ?: ""
        set(value) = prefs.edit().putString("turn_pass", value.trim()).apply()

    var serverBaseUrl: String
        get() = prefs.getString("server_url", "")?.trimEnd('/') ?: ""
        set(value) = prefs.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    var p2pPort: Int
        get() = prefs.getInt("p2p_port", 8765)
        set(value) = prefs.edit().putInt("p2p_port", value).apply()

    var bearerToken: String
        get() {
            var t = prefs.getString("bearer_token", "") ?: ""
            if (t.isBlank()) {
                t = generateToken()
                prefs.edit().putString("bearer_token", t).apply()
            }
            return t
        }
        set(value) = prefs.edit().putString("bearer_token", value.trim()).apply()

    var routingMode: String
        get() = prefs.getString("routing_mode", "pc_only_silent") ?: "pc_only_silent"
        set(value) = prefs.edit().putString("routing_mode", value).apply()

    var serviceEnabled: Boolean
        get() = prefs.getBoolean("service_enabled", false)
        set(value) = prefs.edit().putBoolean("service_enabled", value).apply()

    // 60-80% battery charge limit guard via verified sysfs node (enabled by default, toggleable in UI)
    var chargeLimitEnabled: Boolean
        get() = prefs.getBoolean("charge_limit_enabled", true)
        set(value) = prefs.edit().putBoolean("charge_limit_enabled", value).apply()

    // MediaTek HAL mute (Set_SpeechCall_DL_Mute / UL_Mute); auto-enabled on MTK, optional elsewhere.
    var hwDlMuteEnabled: Boolean
        get() = prefs.getBoolean("hw_dl_mute_enabled", SharedHelpers.isMediaTekHal())
        set(value) = prefs.edit().putBoolean("hw_dl_mute_enabled", value).apply()

    var setupCompleted: Boolean
        get() = prefs.getBoolean("setup_completed", false)
        set(value) = prefs.edit().putBoolean("setup_completed", value).apply()

    var autostartOpened: Boolean
        get() = prefs.getBoolean("autostart_opened", false)
        set(value) = prefs.edit().putBoolean("autostart_opened", value).apply()

    // "dark" | "auto" | "light"
    var themeMode: String
        get() = prefs.getString("theme_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("theme_mode", value).apply()

    // "" (system default) | "ru" | "en"
    var language: String
        get() = prefs.getString("language", "") ?: ""
        set(value) = prefs.edit().putString("language", value).apply()

    fun readSmsIds(): Set<String> {
        val raw = prefs.getString("read_sms_ids", "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.split(',').filter { androidSmsIdRegex.matches(it) }.toSet()
    }

    /** Persists canonical android:<id> SMS marked read by a client (bounded to newest 500 IDs). Returns count of newly added IDs. */
    fun markSmsRead(ids: Collection<String>): Int = synchronized(readIdsLock) {
        val before = readSmsIds()
        val merged = mergeReadSmsIds(before, ids)
        if (merged.size == before.size && before.containsAll(merged)) return@synchronized 0
        prefs.edit().putString("read_sms_ids", merged.joinToString(",")).apply()
        merged.count { it !in before }
    }

    fun migrateLegacyVpsTokenIfNeeded() {
        if (mode == "vps" && vpsPhoneToken.isBlank() && serverBaseUrl.isNotBlank()) {
            val legacy = prefs.getString("bearer_token", "")?.trim().orEmpty()
            if (legacy.isNotBlank()) {
                vpsPhoneToken = legacy
                bearerToken = generateToken()
            }
        }
    }

    fun wsUrl(): String = SharedHelpers.buildRelayWsUrl(serverBaseUrl, "/ws/bridge/phone")

    fun vpsWsUrl(path: String): String = SharedHelpers.buildRelayWsUrl(serverBaseUrl, path)

    fun cfWsUrl(path: String): String = SharedHelpers.buildRelayWsUrl(cfWorkerUrl, path)

    fun isConfigured(): Boolean = when (mode) {
        "p2p", "mqtt" -> bearerToken.isNotBlank()
        "cf" -> cfWorkerUrl.isNotBlank() && cfPhoneToken.isNotBlank() && bearerToken.isNotBlank()
        else -> serverBaseUrl.isNotBlank() && vpsPhoneToken.isNotBlank() && bearerToken.isNotBlank()
    }

    companion object {
        private const val MAX_READ_SMS_IDS = 500
        private val readIdsLock = Any()
        private val androidSmsIdRegex = Regex("""^android:\d+$""")

        /** Merges canonical "android:<digits>" SMS IDs, sorted newest-first and capped at [maxSize]. */
        internal fun mergeReadSmsIds(
            existing: Collection<String>,
            added: Collection<String>,
            maxSize: Int = MAX_READ_SMS_IDS
        ): List<String> = (existing + added)
            .map { it.trim() }
            .filter { androidSmsIdRegex.matches(it) }
            .distinct()
            .sortedByDescending { it.substringAfter(':').toLongOrNull() ?: 0L }
            .take(maxSize)

        fun generateToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /** Picks the first Tailscale CGNAT IPv4 (100.64.0.0/10); never falls back to LAN/4G IPs. */
        internal fun pickTailscaleIpv4(ips: Iterable<String>): String? =
            ips.firstOrNull { ip ->
                ip.contains('.') && !ip.startsWith("127.") && SharedHelpers.isTailscaleOrLoopback(ip)
            }

        fun detectTailscaleIp(): String? {
            val candidates = mutableListOf<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (ni in ifaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    if (!SharedHelpers.isTailscaleInterfaceName(ni.name)) continue
                    for (addr in ni.inetAddresses) {
                        if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                        addr.hostAddress?.let { candidates.add(it) }
                    }
                }
            }
            return pickTailscaleIpv4(candidates)
        }
    }
}
