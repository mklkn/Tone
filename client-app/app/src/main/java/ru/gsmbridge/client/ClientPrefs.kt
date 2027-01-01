package ru.gsmbridge.client

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProfile
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ClientPrefs(context: Context) {
    // MODE_PRIVATE is used intentionally over deprecated EncryptedSharedPreferences for reliable unattended BOOT_COMPLETED recovery after power loss.
    private val prefs = context.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE)

    var connectionMode: String
        get() = prefs.getString("connection_mode", "p2p") ?: "p2p" // "p2p", "mqtt", "cf" or "vps"
        set(v) = prefs.edit().putString("connection_mode", v).apply()

    var cfWorkerUrl: String
        get() = ClientLogic.sanitizeToken(prefs.getString("cf_worker_url", "").orEmpty()).trimEnd('/')
        set(v) = prefs.edit().putString("cf_worker_url", ClientLogic.sanitizeToken(v).trimEnd('/')).apply()

    var cfClientToken: String
        get() = ClientLogic.sanitizeToken(prefs.getString("cf_client_token", "").orEmpty())
        set(v) = prefs.edit().putString("cf_client_token", ClientLogic.sanitizeToken(v)).apply()

    var cfE2eKey: String
        get() = ClientLogic.sanitizeToken(prefs.getString("cf_e2e_key", "").orEmpty())
        set(v) = prefs.edit().putString("cf_e2e_key", ClientLogic.sanitizeToken(v)).apply()

    var cfApiToken: String
        get() {
            val enc = prefs.getString("cf_api_token_enc", null)
            if (!enc.isNullOrBlank()) {
                synchronized(secretCacheLock) {
                    if (cachedCfApiRaw == enc && cachedCfApiPlain != null) return cachedCfApiPlain!!
                }
                val plain = SecretBox.decrypt(enc)?.let { ClientLogic.sanitizeToken(it) }.orEmpty()
                synchronized(secretCacheLock) {
                    cachedCfApiRaw = enc
                    cachedCfApiPlain = plain
                }
                return plain
            }
            val legacy = ClientLogic.sanitizeToken(prefs.getString("cf_api_token", "").orEmpty())
            if (legacy.isNotEmpty()) {
                val sealed = SecretBox.encrypt(legacy)
                if (sealed != null) {
                    prefs.edit().putString("cf_api_token_enc", sealed).remove("cf_api_token").apply()
                    synchronized(secretCacheLock) {
                        cachedCfApiRaw = sealed
                        cachedCfApiPlain = legacy
                    }
                } else {
                    synchronized(secretCacheLock) {
                        cachedCfApiRaw = null
                        cachedCfApiPlain = legacy
                    }
                }
                return legacy
            }
            return synchronized(secretCacheLock) {
                if (cachedCfApiRaw == null) {
                    cachedCfApiPlain.orEmpty()
                } else {
                    cachedCfApiRaw = null
                    cachedCfApiPlain = null
                    ""
                }
            }
        }
        set(v) {
            val clean = ClientLogic.sanitizeToken(v)
            if (clean.isEmpty()) {
                prefs.edit().remove("cf_api_token_enc").remove("cf_api_token").apply()
                synchronized(secretCacheLock) {
                    cachedCfApiRaw = null
                    cachedCfApiPlain = null
                }
                return
            }
            val sealed = SecretBox.encrypt(clean)
            if (sealed != null) {
                prefs.edit().putString("cf_api_token_enc", sealed).remove("cf_api_token").apply()
                synchronized(secretCacheLock) {
                    cachedCfApiRaw = sealed
                    cachedCfApiPlain = clean
                }
            } else {
                // Keep account-wide admin token in memory only if AndroidKeyStore is unavailable.
                prefs.edit().remove("cf_api_token_enc").remove("cf_api_token").apply()
                synchronized(secretCacheLock) {
                    cachedCfApiRaw = null
                    cachedCfApiPlain = clean
                }
            }
        }

    /** Stable random client instance ID used as `?cid=` during Cloudflare WS rotation so multi-client sockets stay isolated. */
    val clientInstanceId: String
        get() {
            val existing = prefs.getString("client_instance_id", "")?.trim().orEmpty()
            if (existing.isNotEmpty()) return existing
            val bytes = ByteArray(6)
            SecureRandom().nextBytes(bytes)
            val generated = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("client_instance_id", generated).apply()
            return generated
        }

    internal object SecretBox {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "tone_cf_api_token_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private fun getOrCreateKey(forceRecreate: Boolean = false): SecretKey? = runCatching {
            val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (forceRecreate) {
                runCatching { if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS) }
            } else {
                (ks.getKey(ALIAS, null) as? SecretKey)?.let { return@runCatching it }
            }
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            kg.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            kg.generateKey()
        }.getOrNull()

        private fun encryptWithKey(plain: String, key: SecretKey): String? = runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv ?: return null
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "v1:$ivB64:$ctB64"
        }.getOrNull()

        fun encrypt(plain: String): String? {
            getOrCreateKey(forceRecreate = false)?.let { key ->
                encryptWithKey(plain, key)?.let { return it }
            }
            val freshKey = getOrCreateKey(forceRecreate = true) ?: return null
            return encryptWithKey(plain, freshKey)
        }

        fun decrypt(encoded: String): String? = runCatching {
            val parts = encoded.split(':')
            if (parts.size != 3 || parts[0] != "v1") return null
            val key = getOrCreateKey(forceRecreate = false) ?: return null
            val iv = Base64.decode(parts[1], Base64.NO_WRAP)
            val ct = Base64.decode(parts[2], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    var cfAccountId: String
        get() = prefs.getString("cf_account_id", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("cf_account_id", v.trim()).apply()

    var callSoundEnabled: Boolean
        get() = prefs.getBoolean("call_sound_enabled", true)
        set(v) = prefs.edit().putBoolean("call_sound_enabled", v).apply()

    var callVibrateEnabled: Boolean
        get() = prefs.getBoolean("call_vibrate_enabled", true)
        set(v) = prefs.edit().putBoolean("call_vibrate_enabled", v).apply()

    private fun readTurnUsageJsonLocked(): JSONObject {
        val raw = prefs.getString("turn_usage_cycles_json", null)
        return if (raw.isNullOrBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    /** Returns metered bytes for [profileId] in its active billing cycle, rolling over to 0 when the cycle changes. */
    fun getTurnCycleBytes(
        profileId: String,
        resetDayOfMonth: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        if (profileId.isBlank()) return 0L
        val cycleKey = TurnProfile.currentCycleKey(nowMs, resetDayOfMonth)
        return synchronized(turnUsageLock) {
            val root = readTurnUsageJsonLocked()
            val entry = root.optJSONObject(profileId) ?: return@synchronized 0L
            if (entry.optString("cycle") == cycleKey) {
                entry.optLong("bytes", 0L).coerceAtLeast(0L)
            } else {
                root.put(profileId, JSONObject().put("cycle", cycleKey).put("bytes", 0L))
                prefs.edit().putString("turn_usage_cycles_json", root.toString()).apply()
                0L
            }
        }
    }

    /** Adds [deltaBytes] to [profileId]'s active billing cycle (auto-rolling over on new cycle) and returns the new total. */
    fun addTurnCycleBytes(
        profileId: String,
        resetDayOfMonth: Int,
        deltaBytes: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        if (profileId.isBlank()) return 0L
        val cycleKey = TurnProfile.currentCycleKey(nowMs, resetDayOfMonth)
        val safeDelta = deltaBytes.coerceAtLeast(0L)
        return synchronized(turnUsageLock) {
            val root = readTurnUsageJsonLocked()
            val entry = root.optJSONObject(profileId)
            val current = if (entry != null && entry.optString("cycle") == cycleKey) {
                entry.optLong("bytes", 0L).coerceAtLeast(0L)
            } else 0L
            val updated = current + safeDelta
            root.put(profileId, JSONObject().put("cycle", cycleKey).put("bytes", updated))
            prefs.edit().putString("turn_usage_cycles_json", root.toString()).apply()
            updated
        }
    }

    /** Manually resets [profileId]'s metered usage to 0 for its active billing cycle. */
    fun resetTurnCycleBytes(
        profileId: String,
        resetDayOfMonth: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (profileId.isBlank()) return
        val cycleKey = TurnProfile.currentCycleKey(nowMs, resetDayOfMonth)
        synchronized(turnUsageLock) {
            val root = readTurnUsageJsonLocked()
            root.put(profileId, JSONObject().put("cycle", cycleKey).put("bytes", 0L))
            prefs.edit().putString("turn_usage_cycles_json", root.toString()).apply()
        }
    }

    var cfIceServersJson: String
        get() = prefs.getString("cf_ice_servers_json", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("cf_ice_servers_json", v.trim()).apply()

    var cfIceUpdatedAtMs: Long
        get() = prefs.getLong("cf_ice_updated_at_ms", 0L)
        set(v) = prefs.edit().putLong("cf_ice_updated_at_ms", v).apply()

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

    /** Returns true when cached Cloudflare Realtime TURN JSON exists and is within its 20h freshness window. */
    fun hasFreshCachedCfTurn(nowMs: Long = System.currentTimeMillis()): Boolean {
        val raw = cfIceServersJson
        val updatedAt = cfIceUpdatedAtMs
        if (raw.isBlank() || updatedAt <= 0L) return false
        val age = (nowMs - updatedAt).coerceAtLeast(0L)
        if (age >= 20 * 3600_000L) return false
        return raw.contains("turn:", ignoreCase = true) || raw.contains("turns:", ignoreCase = true)
    }

    /**
     * Checks whether [channelType] ("cf" or "mqtt") currently has at least one enabled TURN profile
     * (including shared built-in Cloudflare Realtime TURN when available).
     */
    fun hasEnabledTurnForChannel(channelType: String, cfDynamicHasTurn: Boolean?): Boolean {
        val cfBuiltInAvail = when {
            cfDynamicHasTurn == true -> true
            cfDynamicHasTurn == false && channelType == "cf" -> false
            else -> hasFreshCachedCfTurn()
        }
        val chProf = getTransportProfiles().firstOrNull { it.type == channelType }
        val resolved = TurnProfile.resolveForChannel(getTurnProfiles(), chProf, cfBuiltInAvailable = cfBuiltInAvail)
        if (resolved.any { it.enabled }) return true
        // Fallback check for unmigrated legacy turnUrl on mqtt
        return channelType == "mqtt" && SharedHelpers.sanitizeTurnUrl(turnUrl) != null && getTurnProfiles().isEmpty()
    }

    var mqttToken: String
        get() = ClientLogic.sanitizeToken(prefs.getString("mqtt_token", "").orEmpty())
        set(v) = prefs.edit().putString("mqtt_token", ClientLogic.sanitizeToken(v)).apply()

    var mqttBrokerUrl: String
        get() = ClientLogic.sanitizeToken(prefs.getString("mqtt_broker_url", "").orEmpty())
        set(v) = prefs.edit().putString("mqtt_broker_url", ClientLogic.sanitizeToken(v)).apply()

    var turnUrl: String
        get() = ClientLogic.sanitizeToken(prefs.getString("turn_url", "").orEmpty())
        set(v) = prefs.edit().putString("turn_url", ClientLogic.sanitizeToken(v)).apply()

    var turnUser: String
        get() = prefs.getString("turn_user", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("turn_user", v.trim()).apply()

    var turnPass: String
        get() = prefs.getString("turn_pass", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("turn_pass", v.trim()).apply()

    var redmiAddr: String
        get() = ClientLogic.sanitizeToken(prefs.getString("redmi_addr", "").orEmpty())
        set(v) = prefs.edit().putString("redmi_addr", ClientLogic.sanitizeToken(v)).apply()

    var token: String
        get() = ClientLogic.sanitizeToken(prefs.getString("token", "").orEmpty())
        set(v) = prefs.edit().putString("token", ClientLogic.sanitizeToken(v)).apply()

    var vpsUrl: String
        get() = ClientLogic.sanitizeToken(prefs.getString("vps_url", "").orEmpty())
        set(v) = prefs.edit().putString("vps_url", ClientLogic.sanitizeToken(v)).apply()

    var vpsToken: String
        get() = ClientLogic.sanitizeToken(prefs.getString("vps_token", "").orEmpty())
        set(v) = prefs.edit().putString("vps_token", ClientLogic.sanitizeToken(v)).apply()

    var vpsE2eKey: String
        get() = ClientLogic.sanitizeToken(prefs.getString("vps_e2e_key", "").orEmpty())
        set(v) = prefs.edit().putString("vps_e2e_key", ClientLogic.sanitizeToken(v)).apply()

    var cfPhoneToken: String
        get() {
            val raw = prefs.getString("cf_phone_token_enc", null)?.trim().orEmpty()
            if (raw.isEmpty()) {
                synchronized(secretCacheLock) {
                    cachedCfPhoneRaw = null
                    cachedCfPhonePlain = null
                }
                return ""
            }
            synchronized(secretCacheLock) {
                if (cachedCfPhoneRaw == raw && cachedCfPhonePlain != null) return cachedCfPhonePlain!!
            }
            val plain = if (raw.startsWith("v1:")) {
                SecretBox.decrypt(raw)?.let { ClientLogic.sanitizeToken(it) }.orEmpty()
            } else {
                ClientLogic.sanitizeToken(raw)
            }
            synchronized(secretCacheLock) {
                cachedCfPhoneRaw = raw
                cachedCfPhonePlain = plain
            }
            return plain
        }
        set(v) {
            val clean = ClientLogic.sanitizeToken(v)
            if (clean.isEmpty()) {
                prefs.edit().remove("cf_phone_token_enc").apply()
                synchronized(secretCacheLock) {
                    cachedCfPhoneRaw = null
                    cachedCfPhonePlain = null
                }
                return
            }
            val sealed = SecretBox.encrypt(clean)
            val stored = sealed ?: clean
            prefs.edit().putString("cf_phone_token_enc", stored).apply()
            synchronized(secretCacheLock) {
                if (sealed != null || !stored.startsWith("v1:")) {
                    cachedCfPhoneRaw = stored
                    cachedCfPhonePlain = clean
                } else {
                    cachedCfPhoneRaw = null
                    cachedCfPhonePlain = null
                }
            }
        }

    /** Purges any legacy plaintext phone tokens persisted by older versions. */
    fun clearLegacyRelayPhoneTokens() {
        if (prefs.contains("cf_phone_token") || prefs.contains("vps_phone_token")) {
            prefs.edit().remove("cf_phone_token").remove("vps_phone_token").apply()
        }
    }

    var defaultSimSlot: Int
        get() = ClientLogic.normalizeSimSlot(prefs.getInt("default_sim_slot", 0))
        set(v) = prefs.edit().putInt("default_sim_slot", ClientLogic.normalizeSimSlot(v)).apply()

    var activeSimSlots: List<Int>
        get() {
            val raw = prefs.getString("active_sim_slots", null)
            if (raw != null) return ClientLogic.parseSimSlots(raw)
            // Backward compatibility for existing dual-SIM installs prior to active_sim_slots
            return if (simCarrier(1).isNotBlank()) listOf(0, 1) else listOf(0)
        }
        set(v) {
            val clean = ClientLogic.mergeSimSlots(v)
            prefs.edit().putString("active_sim_slots", clean.joinToString(",")).apply()
        }

    var routingMode: String
        get() = prefs.getString("routing_mode", "pc_only_silent") ?: "pc_only_silent"
        set(v) = prefs.edit().putString("routing_mode", v).apply()

    var serverChargeLimitEnabled: Boolean
        get() = prefs.getBoolean("server_charge_limit_enabled", true)
        set(v) = prefs.edit().putBoolean("server_charge_limit_enabled", v).apply()

    var serverOemKillerDisabled: Boolean
        get() = prefs.getBoolean("server_oem_killer_disabled", false)
        set(v) = prefs.edit().putBoolean("server_oem_killer_disabled", v).apply()

    var serverDeviceModel: String
        get() = prefs.getString("server_device_model", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("server_device_model", v.trim()).apply()

    var clientAudioProfile: ru.gsmbridge.shared.ClientAudioProfile
        get() {
            val saved = ru.gsmbridge.shared.ClientAudioProfile.fromJsonString(
                prefs.getString("client_audio_profile_json", null)
            )
            if (saved != null) return saved
            val socMfg = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MANUFACTURER.orEmpty() else ""
            val socModel = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL.orEmpty() else ""
            val soc = ru.gsmbridge.shared.AudioCompatEngine.detectSocFamily(
                android.os.Build.HARDWARE.orEmpty(),
                android.os.Build.BOARD.orEmpty(),
                socMfg,
                socModel
            )
            return ru.gsmbridge.shared.AudioCompatEngine.recommendInitialClientProfile(
                romFamily = SharedHelpers.detectRomFamily(),
                socFamily = soc,
                sdkInt = android.os.Build.VERSION.SDK_INT
            )
        }
        set(v) = prefs.edit().putString("client_audio_profile_json", v.toJson().toString()).apply()

    var activeProfileId: String
        get() = prefs.getString("active_profile_id", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("active_profile_id", v.trim()).apply()

    fun getTransportProfiles(): List<TransportProfile> = synchronized(profilesLock) {
        val decoded = TransportProfile.decodeList(prefs.getString("transport_profiles_json", null))
        if (decoded.isNotEmpty()) decoded else buildProfilesFromLegacyFields()
    }

    fun saveTransportProfiles(profiles: List<TransportProfile>) {
        synchronized(profilesLock) {
            val norm = TransportProfile.normalizeOrder(profiles)
            prefs.edit().putString("transport_profiles_json", TransportProfile.encodeList(norm, includeServerSecrets = false)).apply()
        }
    }

    fun upsertProfile(profile: TransportProfile) {
        synchronized(profilesLock) {
            val list = getTransportProfiles().toMutableList()
            val idx = list.indexOfFirst { it.id == profile.id }
            if (idx >= 0) list[idx] = profile else list.add(profile)
            saveTransportProfiles(list)
        }
    }

    fun activeE2eKey(): String = when (connectionMode) {
        "p2p" -> token
        "cf" -> cfE2eKey
        "vps" -> vpsE2eKey
        "mqtt" -> mqttToken
        else -> token.ifBlank { mqttToken }
    }

    fun syncLegacyFieldsIntoProfiles(makeCurrentPrimary: Boolean = true) = synchronized(profilesLock) {
        val list = getTransportProfiles().toMutableList()
        val m = connectionMode
        val existing = list.firstOrNull { it.id == activeProfileId && it.type == m }
            ?: list.firstOrNull { it.type == m }
        val parsedP2pPort = if (m == "p2p") {
            SharedHelpers.normalizeP2pHostPort(redmiAddr, existing?.p2pPort ?: 8765)
                ?.second?.coerceIn(1024, 65534)
                ?: (existing?.p2pPort ?: 8765)
        } else {
            existing?.p2pPort ?: 8765
        }
        val updated = TransportProfile(
            id = existing?.id ?: m,
            type = m,
            label = existing?.label.orEmpty(),
            enabled = true,
            priority = if (makeCurrentPrimary) 0 else (existing?.priority ?: 0),
            addr = when (m) {
                "p2p" -> redmiAddr
                "cf" -> cfWorkerUrl
                "vps" -> vpsUrl
                else -> ""
            },
            p2pPort = parsedP2pPort,
            relayClientToken = when (m) {
                "cf" -> cfClientToken
                "vps" -> vpsToken
                else -> ""
            },
            e2eKey = when (m) {
                "p2p" -> token
                "cf" -> cfE2eKey
                "vps" -> vpsE2eKey
                "mqtt" -> mqttToken
                else -> ""
            },
            mqttBrokerUrl = if (m == "mqtt") mqttBrokerUrl else existing?.mqttBrokerUrl.orEmpty(),
            turnUrl = if (m == "mqtt") turnUrl else existing?.turnUrl.orEmpty(),
            turnUser = if (m == "mqtt") turnUser else existing?.turnUser.orEmpty(),
            turnPass = if (m == "mqtt") turnPass else existing?.turnPass.orEmpty(),
            turnOrder = existing?.turnOrder.orEmpty(),
            disabledTurnIds = existing?.disabledTurnIds.orEmpty(),
            autoTurnPriority = existing?.autoTurnPriority ?: true
        )
        val merged = if (makeCurrentPrimary) {
            TransportProfile.promotePrimary(list, updated)
        } else {
            val idx = list.indexOfFirst { it.id == updated.id }
            if (idx >= 0) list[idx] = updated else list.add(0, updated)
            TransportProfile.normalizeOrder(list)
        }
        val backupKey = mqttToken.ifBlank { updated.e2eKey }
        if (mqttToken.isBlank() && backupKey.isNotBlank()) mqttToken = backupKey
        val withBackup = TransportProfile.ensureAutoMqttBackup(
            profiles = merged,
            fallbackE2eKey = backupKey,
            mqttBrokerUrl = mqttBrokerUrl,
            turnUrl = turnUrl,
            turnUser = turnUser,
            turnPass = turnPass
        )
        saveTransportProfiles(withBackup)
        activeProfileId = updated.id
    }

    /**
     * Merges backup profiles pushed by Tone Server in `phone.welcome` (especially the auto-provisioned
     * Tone Relay (E2E) profile) without altering the client's current primary transport.
     */
    fun mergeRemoteBackupProfiles(profilesArr: JSONArray?, mqttBackupKey: String) = synchronized(profilesLock) {
        val current = getTransportProfiles().toMutableList()
        val remoteList = mutableListOf<TransportProfile>()
        if (profilesArr != null) {
            for (i in 0 until profilesArr.length()) {
                val obj = profilesArr.optJSONObject(i) ?: continue
                TransportProfile.fromJson(obj)?.takeIf { it.isValidForClient() }?.let { remoteList.add(it) }
            }
        }
        for (rp in remoteList) {
            val idx = current.indexOfFirst { it.type == rp.type }
            val mergedProfile = if (idx < 0) {
                val added = rp.copy(priority = current.size)
                current.add(added)
                added
            } else {
                val ex = current[idx]
                val mergedAddr = rp.addr.ifBlank { ex.addr }
                val mergedPort = if (rp.type == "p2p") {
                    if (rp.p2pPort != 8765) rp.p2pPort
                    else SharedHelpers.normalizeP2pHostPort(mergedAddr, ex.p2pPort)
                        ?.second?.coerceIn(1024, 65534) ?: ex.p2pPort
                } else {
                    ex.p2pPort
                }
                val updated = ex.copy(
                    enabled = ex.enabled,
                    addr = mergedAddr,
                    p2pPort = mergedPort,
                    relayClientToken = rp.relayClientToken.ifBlank { ex.relayClientToken },
                    e2eKey = rp.e2eKey.ifBlank { ex.e2eKey },
                    mqttBrokerUrl = rp.mqttBrokerUrl.ifBlank { ex.mqttBrokerUrl },
                    turnUrl = rp.turnUrl.ifBlank { ex.turnUrl },
                    turnUser = rp.turnUser.ifBlank { ex.turnUser },
                    turnPass = rp.turnPass.ifBlank { ex.turnPass },
                    turnOrder = ex.turnOrder.ifEmpty { rp.turnOrder },
                    disabledTurnIds = ex.disabledTurnIds.ifEmpty { rp.disabledTurnIds },
                    autoTurnPriority = ex.autoTurnPriority
                )
                current[idx] = updated
                updated
            }
            when (rp.type) {
                "p2p" -> {
                    if (rp.addr.isNotBlank()) redmiAddr = formatP2pAddr(rp.addr, mergedProfile.p2pPort)
                    if (rp.e2eKey.isNotBlank()) token = rp.e2eKey
                }
                "cf" -> {
                    if (rp.addr.isNotBlank()) cfWorkerUrl = rp.addr
                    if (rp.relayClientToken.isNotBlank()) cfClientToken = rp.relayClientToken
                    if (rp.e2eKey.isNotBlank()) cfE2eKey = rp.e2eKey
                }
                "vps" -> {
                    if (rp.addr.isNotBlank()) vpsUrl = rp.addr
                    if (rp.relayClientToken.isNotBlank()) vpsToken = rp.relayClientToken
                    if (rp.e2eKey.isNotBlank()) vpsE2eKey = rp.e2eKey
                }
                "mqtt" -> {
                    if (rp.e2eKey.isNotBlank()) mqttToken = rp.e2eKey
                    if (rp.mqttBrokerUrl.isNotBlank()) mqttBrokerUrl = rp.mqttBrokerUrl
                    if (rp.turnUrl.isNotBlank()) turnUrl = rp.turnUrl
                    if (rp.turnUser.isNotBlank()) turnUser = rp.turnUser
                    if (rp.turnPass.isNotBlank()) turnPass = rp.turnPass
                }
            }
        }
        val cleanMqttKey = mqttBackupKey.trim().ifBlank { mqttToken }.ifBlank { activeE2eKey() }
        if (cleanMqttKey.isNotBlank() && mqttToken.isBlank()) mqttToken = cleanMqttKey
        val withBackup = TransportProfile.ensureAutoMqttBackup(
            profiles = current,
            fallbackE2eKey = cleanMqttKey,
            mqttBrokerUrl = mqttBrokerUrl,
            turnUrl = turnUrl,
            turnUser = turnUser,
            turnPass = turnPass
        )
        saveTransportProfiles(withBackup)
    }

    fun applyProfile(profile: TransportProfile) {
        connectionMode = profile.type
        activeProfileId = profile.id
        when (profile.type) {
            "p2p" -> {
                if (profile.addr.isNotBlank()) redmiAddr = formatP2pAddr(profile.addr, profile.p2pPort)
                if (profile.e2eKey.isNotBlank()) token = profile.e2eKey
            }
            "cf" -> {
                if (profile.addr.isNotBlank()) cfWorkerUrl = profile.addr
                if (profile.relayClientToken.isNotBlank()) cfClientToken = profile.relayClientToken
                if (profile.e2eKey.isNotBlank()) cfE2eKey = profile.e2eKey
            }
            "vps" -> {
                if (profile.addr.isNotBlank()) vpsUrl = profile.addr
                if (profile.relayClientToken.isNotBlank()) vpsToken = profile.relayClientToken
                if (profile.e2eKey.isNotBlank()) vpsE2eKey = profile.e2eKey
            }
            "mqtt" -> {
                if (profile.e2eKey.isNotBlank()) mqttToken = profile.e2eKey
                mqttBrokerUrl = profile.mqttBrokerUrl
                turnUrl = profile.turnUrl
                turnUser = profile.turnUser
                turnPass = profile.turnPass
            }
        }
    }

    private fun formatP2pAddr(addr: String, p2pPort: Int): String {
        val trimmed = addr.trim()
        if (trimmed.isEmpty()) return ""
        val hasExplicitPort = when {
            trimmed.startsWith("[") -> trimmed.substringAfter("]", "").startsWith(":")
            trimmed.count { it == ':' } == 1 -> trimmed.substringAfter(':').substringBefore('/').toIntOrNull() != null
            else -> false
        }
        if (hasExplicitPort || p2pPort == 8765) return trimmed
        val (host, port) = SharedHelpers.normalizeP2pHostPort(trimmed, p2pPort) ?: return trimmed
        return "$host:$port"
    }

    private fun buildProfilesFromLegacyFields(): List<TransportProfile> {
        val out = mutableListOf<TransportProfile>()
        val active = connectionMode
        var prio = 0
        fun addIfConfigured(type: String) {
            val p = when (type) {
                "p2p" -> if (redmiAddr.isNotBlank() && token.isNotBlank()) {
                    val port = SharedHelpers.normalizeP2pHostPort(redmiAddr)?.second?.coerceIn(1024, 65534) ?: 8765
                    TransportProfile(
                        id = "p2p", type = "p2p", priority = prio++, addr = redmiAddr, p2pPort = port, e2eKey = token
                    )
                } else null
                "cf" -> if (cfWorkerUrl.isNotBlank() && cfClientToken.isNotBlank() && cfE2eKey.isNotBlank()) TransportProfile(
                    id = "cf", type = "cf", priority = prio++, addr = cfWorkerUrl,
                    relayClientToken = cfClientToken, e2eKey = cfE2eKey
                ) else null
                "vps" -> if (vpsUrl.isNotBlank() && vpsToken.isNotBlank() && vpsE2eKey.isNotBlank()) TransportProfile(
                    id = "vps", type = "vps", priority = prio++, addr = vpsUrl,
                    relayClientToken = vpsToken, e2eKey = vpsE2eKey
                ) else null
                "mqtt" -> if (mqttToken.isNotBlank()) TransportProfile(
                    id = "mqtt", type = "mqtt", priority = prio++, e2eKey = mqttToken,
                    mqttBrokerUrl = mqttBrokerUrl, turnUrl = turnUrl, turnUser = turnUser, turnPass = turnPass
                ) else null
                else -> null
            }
            if (p != null) out.add(p)
        }
        addIfConfigured(active)
        for (t in listOf("p2p", "cf", "vps", "mqtt")) {
            if (t != active) addIfConfigured(t)
        }
        return TransportProfile.normalizeOrder(out)
    }

    var clientEnabled: Boolean
        get() = prefs.getBoolean("client_enabled", true)
        set(v) = prefs.edit().putBoolean("client_enabled", v).apply()

    var autoPriorityEnabled: Boolean
        get() = prefs.getBoolean("auto_priority_enabled", false)
        set(v) = prefs.edit().putBoolean("auto_priority_enabled", v).apply()

    var autoPriorityBestWifi: String
        get() = prefs.getString("auto_priority_best_wifi", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("auto_priority_best_wifi", v.trim()).apply()

    var autoPriorityBestCellular: String
        get() = prefs.getString("auto_priority_best_cellular", "")?.trim().orEmpty()
        set(v) = prefs.edit().putString("auto_priority_best_cellular", v.trim()).apply()

    var lastWorkingMqttBrokerIdx: Int
        get() = prefs.getInt("last_working_mqtt_broker_idx", 0).coerceAtLeast(0)
        set(v) = prefs.edit().putInt("last_working_mqtt_broker_idx", v.coerceAtLeast(0)).apply()

    // "dark" | "auto" | "light"
    var themeMode: String
        get() = prefs.getString("theme_mode", "auto") ?: "auto"
        set(v) = prefs.edit().putString("theme_mode", v).apply()

    // "" (system default) | "ru" | "en"
    var language: String
        get() = prefs.getString("language", "") ?: ""
        set(v) = prefs.edit().putString("language", v).apply()

    var setupCompleted: Boolean
        get() = prefs.getBoolean("setup_completed", false)
        set(v) = prefs.edit().putBoolean("setup_completed", v).apply()

    var autostartOpened: Boolean
        get() = prefs.getBoolean("autostart_opened", false)
        set(v) = prefs.edit().putBoolean("autostart_opened", v).apply()

    var autoUpdateEnabled: Boolean
        get() = prefs.getBoolean("auto_update_enabled", true)
        set(v) = prefs.edit().putBoolean("auto_update_enabled", v).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong("last_update_check_ms", 0L)
        set(v) = prefs.edit().putLong("last_update_check_ms", v).apply()

    var lastNotifiedUpdateKey: String
        get() = prefs.getString("last_notified_update_key", "") ?: ""
        set(v) = prefs.edit().putString("last_notified_update_key", v).apply()

    fun activeAddr(): String = when (connectionMode) {
        "vps" -> vpsUrl
        "cf" -> cfWorkerUrl
        "mqtt" -> mqttBrokerUrl.ifBlank { "EMQX+HiveMQ" }
        else -> redmiAddr
    }

    fun activeToken(): String = when (connectionMode) {
        "vps" -> vpsToken
        "cf" -> cfClientToken
        "mqtt" -> mqttToken
        else -> token
    }

    fun isConfigured(): Boolean = when (connectionMode) {
        "mqtt" -> mqttToken.isNotBlank()
        "cf" -> cfWorkerUrl.isNotBlank() && cfClientToken.isNotBlank() && cfE2eKey.isNotBlank()
        "vps" -> vpsUrl.isNotBlank() && vpsToken.isNotBlank() && vpsE2eKey.isNotBlank()
        else -> activeAddr().isNotBlank() && activeToken().isNotBlank()
    }

    private fun carrierKey(slot: Int): String = "sim${ClientLogic.normalizeSimSlot(slot)}_carrier"

    fun simCarrier(slot: Int): String {
        if (slot !in 0 until ClientLogic.MAX_SIM_SLOTS) return ""
        return prefs.getString(carrierKey(slot), "") ?: ""
    }

    fun updateFromTelemetry(t: JSONObject) {
        val sims = t.optJSONArray("sims") ?: return
        val editor = prefs.edit()
        val slots = mutableListOf<Int>()
        for (i in 0 until sims.length()) {
            val s = sims.optJSONObject(i) ?: continue
            val slot = s.optInt("sim_slot", -1)
            if (slot !in 0 until ClientLogic.MAX_SIM_SLOTS) continue
            slots.add(slot)
            val carrier = s.optString("carrier_name", "").trim()
            if (carrier.isNotBlank()) editor.putString(carrierKey(slot), carrier)
        }
        if (slots.isNotEmpty()) {
            editor.putString("active_sim_slots", ClientLogic.mergeSimSlots(slots).joinToString(","))
        }
        editor.apply()
    }

    /** Formats e.g. "SIM 2 (MegaFon)" or "SIM 2". */
    fun formatSimEndpoint(slot: Int): String {
        val carrier = simCarrier(slot)
        return if (carrier.isNotBlank()) "SIM ${slot + 1} ($carrier)" else "SIM ${slot + 1}"
    }

    fun formatSimShort(slot: Int): String {
        val carrier = simCarrier(slot)
        return if (carrier.isNotBlank()) "SIM ${slot + 1} · $carrier" else "SIM ${slot + 1}"
    }

    fun captureProfileSnapshot(): ClientProfileSnapshot {
        val transports = getTransportProfiles()
        val turns = getTurnProfiles()
        val turnPasswords = LinkedHashMap<String, String>()
        for (tp in turns) {
            if (!tp.isBuiltInCf && tp.pass.isNotBlank()) turnPasswords[tp.id] = tp.pass
        }
        val transportSecrets = LinkedHashMap<String, TransportProfileSecret>()
        for (p in transports) {
            val s = TransportProfileSecret(
                e2eKey = p.e2eKey,
                relayClientToken = p.relayClientToken,
                relayPhoneToken = p.relayPhoneToken,
                turnPass = p.turnPass
            )
            if (!s.isEmpty()) transportSecrets[p.id] = s
        }
        return ClientProfileSnapshot(
            connectionMode = connectionMode,
            activeTransportProfileId = activeProfileId,
            clientEnabled = clientEnabled,
            autoPriorityEnabled = autoPriorityEnabled,
            cfAccountId = cfAccountId,
            redmiAddr = redmiAddr,
            cfWorkerUrl = cfWorkerUrl,
            vpsUrl = vpsUrl,
            mqttBrokerUrl = mqttBrokerUrl,
            turnUrl = turnUrl,
            turnUser = turnUser,
            transportProfiles = transports,
            turnProfiles = turns,
            defaultSimSlot = defaultSimSlot,
            routingMode = routingMode,
            callSoundEnabled = callSoundEnabled,
            callVibrateEnabled = callVibrateEnabled,
            autoUpdateEnabled = autoUpdateEnabled,
            themeMode = themeMode,
            language = language,
            serverChargeLimitEnabled = serverChargeLimitEnabled,
            serverOemKillerDisabled = serverOemKillerDisabled,
            serverDeviceModel = serverDeviceModel,
            clientAudioProfile = clientAudioProfile,
            secrets = ProfileSecrets(
                p2pToken = token,
                mqttToken = mqttToken,
                cfClientToken = cfClientToken,
                cfE2eKey = cfE2eKey,
                cfPhoneToken = cfPhoneToken,
                cfApiToken = cfApiToken,
                vpsToken = vpsToken,
                vpsE2eKey = vpsE2eKey,
                legacyTurnPass = turnPass,
                turnPasswords = turnPasswords,
                transportSecrets = transportSecrets
            )
        )
    }

    fun applyProfileSnapshot(snapshot: ClientProfileSnapshot): Boolean {
        val resolved = snapshot.withSecretsMerged(snapshot.collectAllSecrets())
        val sec = resolved.secrets
        val cleanCfApi = ClientLogic.sanitizeToken(sec.cfApiToken)
        val sealedCfApi = if (cleanCfApi.isNotEmpty()) SecretBox.encrypt(cleanCfApi) else null
        val cleanCfPhone = ClientLogic.sanitizeToken(sec.cfPhoneToken)
        val sealedCfPhone = if (cleanCfPhone.isNotEmpty()) SecretBox.encrypt(cleanCfPhone) else null
        val storedCfPhone = if (cleanCfPhone.isNotEmpty()) (sealedCfPhone ?: cleanCfPhone) else null

        val committed = synchronized(profilesLock) {
            synchronized(turnUsageLock) {
                val ed = prefs.edit()
                ed.putString("connection_mode", resolved.connectionMode)
                ed.putString("active_profile_id", resolved.activeTransportProfileId.trim())
                ed.putBoolean("client_enabled", resolved.clientEnabled)
                ed.putBoolean("auto_priority_enabled", resolved.autoPriorityEnabled)
                ed.putString("cf_account_id", resolved.cfAccountId.trim())
                ed.putString("redmi_addr", ClientLogic.sanitizeToken(resolved.redmiAddr))
                ed.putString("cf_worker_url", ClientLogic.sanitizeToken(resolved.cfWorkerUrl).trimEnd('/'))
                ed.putString("vps_url", ClientLogic.sanitizeToken(resolved.vpsUrl))
                ed.putString("mqtt_broker_url", ClientLogic.sanitizeToken(resolved.mqttBrokerUrl))
                ed.putString("turn_url", ClientLogic.sanitizeToken(resolved.turnUrl))
                ed.putString("turn_user", resolved.turnUser.trim())
                ed.putString("turn_pass", sec.legacyTurnPass.trim())
                ed.putString("token", ClientLogic.sanitizeToken(sec.p2pToken))
                ed.putString("mqtt_token", ClientLogic.sanitizeToken(sec.mqttToken))
                ed.putString("cf_client_token", ClientLogic.sanitizeToken(sec.cfClientToken))
                ed.putString("cf_e2e_key", ClientLogic.sanitizeToken(sec.cfE2eKey))
                ed.putString("vps_token", ClientLogic.sanitizeToken(sec.vpsToken))
                ed.putString("vps_e2e_key", ClientLogic.sanitizeToken(sec.vpsE2eKey))

                if (resolved.transportProfiles.isNotEmpty()) {
                    val norm = TransportProfile.normalizeOrder(resolved.transportProfiles)
                    ed.putString("transport_profiles_json", TransportProfile.encodeList(norm, includeServerSecrets = false))
                } else {
                    ed.remove("transport_profiles_json")
                }
                ed.putString("turn_profiles_json", TurnProfile.encodeList(resolved.turnProfiles))

                ed.putInt("default_sim_slot", ClientLogic.normalizeSimSlot(resolved.defaultSimSlot))
                ed.putString("routing_mode", resolved.routingMode)
                ed.putBoolean("call_sound_enabled", resolved.callSoundEnabled)
                ed.putBoolean("call_vibrate_enabled", resolved.callVibrateEnabled)
                ed.putBoolean("auto_update_enabled", resolved.autoUpdateEnabled)
                ed.putString("theme_mode", resolved.themeMode)
                ed.putString("language", resolved.language)
                ed.putBoolean("server_charge_limit_enabled", resolved.serverChargeLimitEnabled)
                ed.putBoolean("server_oem_killer_disabled", resolved.serverOemKillerDisabled)
                ed.putString("server_device_model", resolved.serverDeviceModel.trim())
                ed.putString("client_audio_profile_json", resolved.clientAudioProfile.toJson().toString())

                ed.remove("cf_api_token")
                if (sealedCfApi != null) ed.putString("cf_api_token_enc", sealedCfApi) else ed.remove("cf_api_token_enc")
                if (storedCfPhone != null) ed.putString("cf_phone_token_enc", storedCfPhone) else ed.remove("cf_phone_token_enc")

                // Clear per-profile ephemeral caches while preserving device-only keys.
                ed.remove("cf_ice_servers_json")
                ed.remove("cf_ice_updated_at_ms")
                ed.remove("turn_usage_cycles_json")
                ed.remove("auto_priority_best_wifi")
                ed.remove("auto_priority_best_cellular")
                ed.remove("last_working_mqtt_broker_idx")
                ed.remove("active_sim_slots")
                for (slot in 0 until ClientLogic.MAX_SIM_SLOTS) {
                    ed.remove(carrierKey(slot))
                }
                ed.commit()
            }
        }
        synchronized(secretCacheLock) {
            if (cleanCfApi.isEmpty()) {
                cachedCfApiRaw = null
                cachedCfApiPlain = null
            } else {
                cachedCfApiRaw = sealedCfApi
                cachedCfApiPlain = cleanCfApi
            }
            if (cleanCfPhone.isEmpty()) {
                cachedCfPhoneRaw = null
                cachedCfPhonePlain = null
            } else {
                cachedCfPhoneRaw = storedCfPhone
                cachedCfPhonePlain = cleanCfPhone
            }
        }
        CloudflareQuotaClient.invalidateCache()
        return committed
    }

    fun resetToDefaultsForNewProfile(): Boolean =
        applyProfileSnapshot(ClientProfileSnapshot.defaults())

    companion object {
        private val profilesLock = Any()
        private val turnUsageLock = Any()
        private val secretCacheLock = Any()
        @Volatile private var cachedCfApiRaw: String? = null
        @Volatile private var cachedCfApiPlain: String? = null
        @Volatile private var cachedCfPhoneRaw: String? = null
        @Volatile private var cachedCfPhonePlain: String? = null
    }
}
