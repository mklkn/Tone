package ru.gsmbridge.app

import android.content.Context
import org.json.JSONArray
import ru.gsmbridge.shared.AudioCompatConstants
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ChargeCapabilities
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.DeviceAudioCapabilities
import ru.gsmbridge.shared.ServerAudioProfile
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProfile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

class BridgeConfig(context: Context) {
    // MODE_PRIVATE is used intentionally over deprecated EncryptedSharedPreferences for reliable unattended BOOT_COMPLETED recovery after power loss on rooted devices.
    private val prefs = context.getSharedPreferences("gsm_bridge_prefs", Context.MODE_PRIVATE)

    var mode: String
        get() {
            val saved = prefs.getString("mode", null)
            if (!saved.isNullOrBlank()) return saved
            val resolved = resolveDefaultMode(null, detectTailscaleIp())
            prefs.edit().putString("mode", resolved).apply()
            return resolved
        }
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

    // Persisted runtime state of the 80% -> 60% discharge cycle so restarts/OTAs keep ♻️ and mode text intact.
    var chargeLimitPausedState: Boolean?
        get() = when (prefs.getInt("charge_limit_paused_state", -1)) {
            1 -> true
            0 -> false
            else -> null
        }
        set(value) = prefs.edit().putInt("charge_limit_paused_state", when (value) {
            true -> 1
            false -> 0
            null -> -1
        }).apply()

    var chargeLimitModeState: String
        get() = prefs.getString("charge_limit_mode_state", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("charge_limit_mode_state", value.trim()).apply()

    var lastChargeTargetState: String?
        get() = prefs.getString("last_charge_target_state", null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString("last_charge_target_state", value.orEmpty()).apply()

    var chargeLimitBootCount: Int
        get() = prefs.getInt("charge_limit_boot_count", -1)
        set(value) = prefs.edit().putInt("charge_limit_boot_count", value).apply()

    var clientSupportsSmsAck: Boolean
        get() = prefs.getBoolean("client_supports_sms_ack", false)
        set(value) = prefs.edit().putBoolean("client_supports_sms_ack", value).apply()

    // Opt-in OEM background killer toggle (e.g. MIUI PowerKeeper / Huawei PowerGenie)
    var oemKillerDisabled: Boolean
        get() = prefs.getBoolean("oem_killer_disabled", false)
        set(value) = prefs.edit().putBoolean("oem_killer_disabled", value).apply()

    // Active transport profile ID for single-active multi-profile failover
    var activeProfileId: String
        get() = prefs.getString("active_profile_id", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("active_profile_id", value.trim()).apply()

    // Remembers last working public MQTT broker index (EMQX/HiveMQ) across reconnects
    var lastWorkingMqttBrokerIdx: Int
        get() = prefs.getInt("last_working_mqtt_broker_idx", 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt("last_working_mqtt_broker_idx", value.coerceAtLeast(0)).apply()

    // Cached Cloudflare Realtime ephemeral ICE JSON (24h TTL) shared across CF and Tone Relay
    var cfIceServersJson: String
        get() = prefs.getString("cf_ice_servers_json", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("cf_ice_servers_json", value.trim()).apply()

    var cfIceUpdatedAtMs: Long
        get() = prefs.getLong("cf_ice_updated_at_ms", 0L)
        set(value) = prefs.edit().putLong("cf_ice_updated_at_ms", value).apply()

    fun getTurnProfiles(): List<TurnProfile> {
        val raw = prefs.getString("turn_profiles_json", null)
        if (raw != null) return TurnProfile.decodeList(raw)
        var migrated = emptyList<TurnProfile>()
        for (p in getTransportProfiles()) {
            if (p.turnUrl.isNotBlank()) {
                migrated = TurnProfile.migrateLegacyTurn(migrated, p.turnUrl, p.turnUser, p.turnPass, defaultName = "TURN (${p.displayTitle()})")
            }
        }
        if (turnUrl.isNotBlank()) {
            migrated = TurnProfile.migrateLegacyTurn(migrated, turnUrl, turnUser, turnPass, defaultName = "TURN")
        }
        if (migrated.isNotEmpty()) saveTurnProfiles(migrated)
        return migrated
    }

    fun saveTurnProfiles(profiles: List<TurnProfile>) {
        prefs.edit().putString("turn_profiles_json", TurnProfile.encodeList(profiles)).apply()
    }

    /** Returns ordered list of saved transport profiles, seeding from legacy fields if needed. */
    fun getTransportProfiles(): List<TransportProfile> {
        val raw = prefs.getString("transport_profiles_json", null)
        val decoded = TransportProfile.decodeList(raw)
        if (decoded.isNotEmpty()) return decoded
        return buildProfilesFromLegacyFields()
    }

    fun saveTransportProfiles(profiles: List<TransportProfile>) {
        val norm = TransportProfile.normalizeOrder(profiles)
        prefs.edit().putString("transport_profiles_json", TransportProfile.encodeList(norm, includeServerSecrets = true)).apply()
    }

    fun upsertProfile(profile: TransportProfile) {
        val list = getTransportProfiles().toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(profile)
        saveTransportProfiles(list)
    }

    fun rotateBearerToken(newToken: String) {
        val clean = newToken.trim()
        if (clean.isEmpty()) return
        bearerToken = clean
        saveTransportProfiles(getTransportProfiles().map { it.copy(e2eKey = clean) })
    }

    fun syncLegacyFieldsIntoProfiles(makeCurrentPrimary: Boolean = true) {
        val list = getTransportProfiles().toMutableList()
        val currentType = mode
        val currentId = activeProfileId.ifBlank { currentType }
        val existing = list.firstOrNull { it.id == currentId && it.type == currentType }
            ?: list.firstOrNull { it.type == currentType }
        val updated = TransportProfile(
            id = existing?.id ?: currentType,
            type = currentType,
            label = existing?.label.orEmpty(),
            enabled = true,
            priority = if (makeCurrentPrimary) 0 else (existing?.priority ?: 0),
            addr = when (currentType) {
                "cf" -> cfWorkerUrl
                "vps" -> serverBaseUrl
                "p2p" -> detectTailscaleIp()?.let { "$it:$p2pPort" } ?: existing?.addr.orEmpty()
                else -> ""
            },
            p2pPort = p2pPort,
            relayPhoneToken = when (currentType) {
                "cf" -> cfPhoneToken
                "vps" -> vpsPhoneToken
                else -> ""
            },
            relayClientToken = existing?.relayClientToken.orEmpty(),
            e2eKey = bearerToken,
            mqttBrokerUrl = if (currentType == "mqtt") mqttBrokerUrl else existing?.mqttBrokerUrl.orEmpty(),
            turnUrl = if (currentType == "mqtt") turnUrl else existing?.turnUrl.orEmpty(),
            turnUser = if (currentType == "mqtt") turnUser else existing?.turnUser.orEmpty(),
            turnPass = if (currentType == "mqtt") turnPass else existing?.turnPass.orEmpty(),
            turnOrder = existing?.turnOrder ?: emptyList(),
            disabledTurnIds = existing?.disabledTurnIds ?: emptySet()
        )
        val merged = if (makeCurrentPrimary) {
            TransportProfile.promotePrimary(list, updated)
        } else {
            val idx = list.indexOfFirst { it.id == updated.id }
            if (idx >= 0) list[idx] = updated else list.add(0, updated)
            TransportProfile.normalizeOrder(list)
        }
        val withBackup = TransportProfile.ensureAutoMqttBackup(
            profiles = merged,
            fallbackE2eKey = bearerToken,
            mqttBrokerUrl = mqttBrokerUrl,
            turnUrl = turnUrl,
            turnUser = turnUser,
            turnPass = turnPass
        )
        saveTransportProfiles(withBackup)
        activeProfileId = updated.id
    }

    fun applyProfile(profile: TransportProfile) {
        mode = profile.type
        activeProfileId = profile.id
        if (profile.e2eKey.isNotBlank()) bearerToken = profile.e2eKey
        when (profile.type) {
            "p2p" -> p2pPort = profile.p2pPort
            "cf" -> {
                if (profile.addr.isNotBlank()) cfWorkerUrl = profile.addr
                if (profile.relayPhoneToken.isNotBlank()) cfPhoneToken = profile.relayPhoneToken
            }
            "vps" -> {
                if (profile.addr.isNotBlank()) serverBaseUrl = profile.addr
                if (profile.relayPhoneToken.isNotBlank()) vpsPhoneToken = profile.relayPhoneToken
            }
            "mqtt" -> {
                mqttBrokerUrl = profile.mqttBrokerUrl
                turnUrl = profile.turnUrl
                turnUser = profile.turnUser
                turnPass = profile.turnPass
            }
        }
    }

    fun profilesJsonForClient(activeRelayClientToken: String = ""): JSONArray {
        val ip = detectTailscaleIp()
        val arr = JSONArray()
        for (p in getTransportProfiles().filter { it.enabled && it.isValidForServer() }) {
            val resolvedAddr = if (p.type == "p2p" && ip != null) "$ip:${p.p2pPort}" else p.addr
            val resolvedClientTok = if ((p.type == "cf" || p.type == "vps") && p.id == activeProfileId && activeRelayClientToken.isNotBlank()) {
                activeRelayClientToken
            } else {
                p.relayClientToken
            }
            arr.put(
                p.copy(addr = resolvedAddr, relayClientToken = resolvedClientTok)
                    .toJson(includeServerSecrets = false)
            )
        }
        return arr
    }

    private fun buildProfilesFromLegacyFields(): List<TransportProfile> {
        val out = mutableListOf<TransportProfile>()
        val tok = bearerToken
        val ip = detectTailscaleIp()
        val activeType = mode
        var prio = 0
        fun addIfConfigured(type: String) {
            val p = when (type) {
                "p2p" -> if (activeType == "p2p" || ip != null) TransportProfile(
                    id = "p2p", type = "p2p", priority = prio++,
                    addr = if (ip != null) "$ip:$p2pPort" else "",
                    p2pPort = p2pPort, e2eKey = tok
                ) else null
                "cf" -> if (cfWorkerUrl.isNotBlank() && cfPhoneToken.isNotBlank()) TransportProfile(
                    id = "cf", type = "cf", priority = prio++,
                    addr = cfWorkerUrl, relayPhoneToken = cfPhoneToken, e2eKey = tok
                ) else null
                "vps" -> if (serverBaseUrl.isNotBlank() && vpsPhoneToken.isNotBlank()) TransportProfile(
                    id = "vps", type = "vps", priority = prio++,
                    addr = serverBaseUrl, relayPhoneToken = vpsPhoneToken, e2eKey = tok
                ) else null
                "mqtt" -> if (activeType == "mqtt" || mqttBrokerUrl.isNotBlank()) TransportProfile(
                    id = "mqtt", type = "mqtt", priority = prio++,
                    e2eKey = tok, mqttBrokerUrl = mqttBrokerUrl,
                    turnUrl = turnUrl, turnUser = turnUser, turnPass = turnPass
                ) else null
                else -> null
            }
            if (p != null) out.add(p)
        }
        addIfConfigured(activeType)
        for (t in listOf("p2p", "cf", "vps", "mqtt")) {
            if (t != activeType) addIfConfigured(t)
        }
        return TransportProfile.normalizeOrder(out)
    }

    // MediaTek HAL mute (Set_SpeechCall_DL_Mute / UL_Mute); auto-enabled on MTK, optional elsewhere.
    var hwDlMuteEnabled: Boolean
        get() = prefs.getBoolean("hw_dl_mute_enabled", SharedHelpers.isMediaTekHal())
        set(value) = prefs.edit().putBoolean("hw_dl_mute_enabled", value).apply()

    val hasExplicitServerAudioProfile: Boolean
        get() = prefs.contains("server_audio_profile_json")

    var serverAudioProfile: ServerAudioProfile
        get() {
            val saved = ServerAudioProfile.fromJsonString(prefs.getString("server_audio_profile_json", null))
            if (saved != null) return saved
            val defaultSilence = if (hwDlMuteEnabled) {
                AudioCompatConstants.SILENCE_MTK_HAL
            } else {
                AudioCompatConstants.SILENCE_AOSP_ONLY
            }
            return ServerAudioProfile(silenceMode = defaultSilence).normalized()
        }
        set(value) {
            val norm = value.normalized()
            val hwMute = when (norm.silenceMode) {
                AudioCompatConstants.SILENCE_MTK_HAL -> true
                AudioCompatConstants.SILENCE_AOSP_ONLY, AudioCompatConstants.SILENCE_NONE -> false
                else -> SharedHelpers.isMediaTekHal()
            }
            prefs.edit()
                .putString("server_audio_profile_json", norm.toJson().toString())
                .putBoolean("hw_dl_mute_enabled", hwMute)
                .apply()
        }

    var serverAudioCapabilities: DeviceAudioCapabilities?
        get() = DeviceAudioCapabilities.fromJsonString(prefs.getString("server_audio_caps_json", null))
        set(value) {
            val ed = prefs.edit()
            if (value == null) ed.remove("server_audio_caps_json")
            else ed.putString("server_audio_caps_json", value.toJson().toString())
            ed.apply()
        }

    var lastCallAudioReport: CallAudioReport?
        get() = CallAudioReport.fromJsonString(prefs.getString("last_call_audio_report_json", null))
        set(value) {
            val ed = prefs.edit()
            if (value == null) ed.remove("last_call_audio_report_json")
            else ed.putString("last_call_audio_report_json", value.toJson().toString())
            ed.apply()
        }

    val hasExplicitChargeProfile: Boolean
        get() = prefs.contains("charge_control_profile_json")

    var chargeAutoTuned: Boolean
        get() = prefs.getBoolean("charge_auto_tuned_v1", false)
        set(value) = prefs.edit().putBoolean("charge_auto_tuned_v1", value).apply()

    var chargeControlProfile: ChargeControlProfile
        get() = ChargeControlProfile.fromJsonString(prefs.getString("charge_control_profile_json", null))
            ?: ChargeControlProfile()
        set(value) = prefs.edit().putString("charge_control_profile_json", value.normalized().toJson().toString()).apply()

    var chargeCapabilities: ChargeCapabilities?
        get() = ChargeCapabilities.fromJsonString(prefs.getString("charge_caps_json", null))
        set(value) {
            val ed = prefs.edit()
            if (value == null) ed.remove("charge_caps_json")
            else ed.putString("charge_caps_json", value.toJson().toString())
            ed.apply()
        }

    var detectedBatteryUnit: String
        get() = prefs.getString("detected_battery_unit", ChargeCompatConstants.UNIT_UNKNOWN) ?: ChargeCompatConstants.UNIT_UNKNOWN
        set(value) = prefs.edit().putString("detected_battery_unit", value).apply()

    var detectedBatteryPolarity: String
        get() = prefs.getString("detected_battery_polarity", ChargeCompatConstants.POLARITY_UNKNOWN) ?: ChargeCompatConstants.POLARITY_UNKNOWN
        set(value) = prefs.edit().putString("detected_battery_polarity", value).apply()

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
        if (prefs.getBoolean("vps_token_migrated_v1", false)) return
        if (mode == "vps" && vpsPhoneToken.isBlank() && serverBaseUrl.isNotBlank()) {
            val legacy = prefs.getString("bearer_token", "")?.trim().orEmpty()
            if (legacy.isNotBlank()) {
                vpsPhoneToken = legacy
                bearerToken = generateToken()
            }
        }
        prefs.edit().putBoolean("vps_token_migrated_v1", true).apply()
    }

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

        /** Smart fresh-install default: Tone Relay when Tailscale is absent so 1-QR onboarding works immediately. */
        internal fun resolveDefaultMode(savedMode: String?, tailscaleIp: String?): String {
            val clean = savedMode?.trim().orEmpty()
            if (clean.isNotEmpty()) return clean
            return if (tailscaleIp.isNullOrBlank()) "mqtt" else "p2p"
        }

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
