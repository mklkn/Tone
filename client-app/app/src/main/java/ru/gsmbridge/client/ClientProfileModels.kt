package ru.gsmbridge.client

import org.json.JSONArray
import org.json.JSONObject
import ru.gsmbridge.shared.ClientAudioProfile
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProfile
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class ClientProfileMeta(
    val id: String,
    val name: String,
    val isCustomName: Boolean,
    val dbFileName: String,
    val createdAtMs: Long,
    val updatedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("is_custom_name", isCustomName)
        put("db_file_name", dbFileName)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): ClientProfileMeta? {
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            val dbFile = o.optString("db_file_name").trim()
            if (id.isEmpty() || name.isEmpty() || dbFile.isEmpty()) return null
            val created = o.optLong("created_at_ms", 0L).coerceAtLeast(0L)
            val updated = o.optLong("updated_at_ms", created).coerceAtLeast(0L)
            return ClientProfileMeta(
                id = id,
                name = name,
                isCustomName = o.optBoolean("is_custom_name", false),
                dbFileName = dbFile,
                createdAtMs = created,
                updatedAtMs = updated
            )
        }

        fun encodeList(list: List<ClientProfileMeta>): String {
            val arr = JSONArray()
            val seen = LinkedHashSet<String>()
            for (item in list) {
                if (seen.add(item.id)) arr.put(item.toJson())
            }
            return arr.toString()
        }

        fun decodeList(raw: String?): List<ClientProfileMeta> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = mutableListOf<ClientProfileMeta>()
            val seen = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val meta = fromJson(obj) ?: continue
                if (seen.add(meta.id)) out.add(meta)
            }
            return out
        }
    }
}

data class TransportProfileSecret(
    val e2eKey: String = "",
    val relayClientToken: String = "",
    val relayPhoneToken: String = "",
    val turnPass: String = ""
) {
    fun isEmpty(): Boolean =
        e2eKey.isBlank() && relayClientToken.isBlank() && relayPhoneToken.isBlank() && turnPass.isBlank()

    fun toJson(): JSONObject = JSONObject().apply {
        if (e2eKey.isNotBlank()) put("e2e_key", e2eKey)
        if (relayClientToken.isNotBlank()) put("relay_client_token", relayClientToken)
        if (relayPhoneToken.isNotBlank()) put("relay_phone_token", relayPhoneToken)
        if (turnPass.isNotBlank()) put("turn_pass", turnPass)
    }

    companion object {
        fun fromJson(o: JSONObject?): TransportProfileSecret {
            if (o == null) return TransportProfileSecret()
            return TransportProfileSecret(
                e2eKey = o.optString("e2e_key").trim(),
                relayClientToken = o.optString("relay_client_token").trim(),
                relayPhoneToken = o.optString("relay_phone_token").trim(),
                turnPass = o.optString("turn_pass").trim()
            )
        }
    }
}

data class ProfileSecrets(
    val p2pToken: String = "",
    val mqttToken: String = "",
    val cfClientToken: String = "",
    val cfE2eKey: String = "",
    val cfPhoneToken: String = "",
    val cfApiToken: String = "",
    val vpsToken: String = "",
    val vpsE2eKey: String = "",
    val legacyTurnPass: String = "",
    val turnPasswords: Map<String, String> = emptyMap(),
    val transportSecrets: Map<String, TransportProfileSecret> = emptyMap()
) {
    fun isEmpty(): Boolean =
        p2pToken.isBlank() &&
            mqttToken.isBlank() &&
            cfClientToken.isBlank() &&
            cfE2eKey.isBlank() &&
            cfPhoneToken.isBlank() &&
            cfApiToken.isBlank() &&
            vpsToken.isBlank() &&
            vpsE2eKey.isBlank() &&
            legacyTurnPass.isBlank() &&
            turnPasswords.values.all { it.isBlank() } &&
            transportSecrets.values.all { it.isEmpty() }

    fun toJson(): JSONObject = JSONObject().apply {
        if (p2pToken.isNotBlank()) put("p2p_token", p2pToken)
        if (mqttToken.isNotBlank()) put("mqtt_token", mqttToken)
        if (cfClientToken.isNotBlank()) put("cf_client_token", cfClientToken)
        if (cfE2eKey.isNotBlank()) put("cf_e2e_key", cfE2eKey)
        if (cfPhoneToken.isNotBlank()) put("cf_phone_token", cfPhoneToken)
        if (cfApiToken.isNotBlank()) put("cf_api_token", cfApiToken)
        if (vpsToken.isNotBlank()) put("vps_token", vpsToken)
        if (vpsE2eKey.isNotBlank()) put("vps_e2e_key", vpsE2eKey)
        if (legacyTurnPass.isNotBlank()) put("legacy_turn_pass", legacyTurnPass)
        val tpObj = JSONObject()
        for ((k, v) in turnPasswords) {
            if (k.isNotBlank() && v.isNotBlank()) tpObj.put(k, v)
        }
        if (tpObj.length() > 0) put("turn_passwords", tpObj)
        val tsObj = JSONObject()
        for ((k, v) in transportSecrets) {
            if (k.isNotBlank() && !v.isEmpty()) tsObj.put(k, v.toJson())
        }
        if (tsObj.length() > 0) put("transport_secrets", tsObj)
    }

    companion object {
        fun fromJson(o: JSONObject?): ProfileSecrets {
            if (o == null) return ProfileSecrets()
            val turnPw = LinkedHashMap<String, String>()
            o.optJSONObject("turn_passwords")?.let { tp ->
                val keys = tp.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = tp.optString(k).trim()
                    if (k.isNotBlank() && v.isNotEmpty()) turnPw[k] = v
                }
            }
            val transSec = LinkedHashMap<String, TransportProfileSecret>()
            o.optJSONObject("transport_secrets")?.let { ts ->
                val keys = ts.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val sub = TransportProfileSecret.fromJson(ts.optJSONObject(k))
                    if (k.isNotBlank() && !sub.isEmpty()) transSec[k] = sub
                }
            }
            return ProfileSecrets(
                p2pToken = ClientLogic.sanitizeToken(o.optString("p2p_token")),
                mqttToken = ClientLogic.sanitizeToken(o.optString("mqtt_token")),
                cfClientToken = ClientLogic.sanitizeToken(o.optString("cf_client_token")),
                cfE2eKey = ClientLogic.sanitizeToken(o.optString("cf_e2e_key")),
                cfPhoneToken = ClientLogic.sanitizeToken(o.optString("cf_phone_token")),
                cfApiToken = ClientLogic.sanitizeToken(o.optString("cf_api_token")),
                vpsToken = ClientLogic.sanitizeToken(o.optString("vps_token")),
                vpsE2eKey = ClientLogic.sanitizeToken(o.optString("vps_e2e_key")),
                legacyTurnPass = o.optString("legacy_turn_pass").trim(),
                turnPasswords = turnPw,
                transportSecrets = transSec
            )
        }
    }
}

data class ClientProfileSnapshot(
    val connectionMode: String = "p2p",
    val activeTransportProfileId: String = "",
    val clientEnabled: Boolean = true,
    val autoPriorityEnabled: Boolean = false,
    val cfAccountId: String = "",
    val redmiAddr: String = "",
    val cfWorkerUrl: String = "",
    val vpsUrl: String = "",
    val mqttBrokerUrl: String = "",
    val turnUrl: String = "",
    val turnUser: String = "",
    val transportProfiles: List<TransportProfile> = emptyList(),
    val turnProfiles: List<TurnProfile> = emptyList(),
    val defaultSimSlot: Int = 0,
    val routingMode: String = "pc_only_silent",
    val callSoundEnabled: Boolean = true,
    val callVibrateEnabled: Boolean = true,
    val autoUpdateEnabled: Boolean = true,
    val themeMode: String = "auto",
    val language: String = "",
    val serverChargeLimitEnabled: Boolean = true,
    val serverOemKillerDisabled: Boolean = false,
    val serverDeviceModel: String = "",
    val clientAudioProfile: ClientAudioProfile = ClientAudioProfile(),
    val secrets: ProfileSecrets = ProfileSecrets()
) {
    fun summaryChannels(): List<String> {
        val seen = LinkedHashSet<String>()
        if (transportProfiles.isNotEmpty()) {
            for (p in TransportProfile.normalizeOrder(transportProfiles)) {
                val configured = p.isValidForClient() ||
                    p.addr.isNotBlank() ||
                    (p.type == "mqtt" && (p.e2eKey.isNotBlank() || p.mqttBrokerUrl.isNotBlank() || p.enabled))
                if (configured) seen.add(TransportProfile.shortTitle(p.type))
            }
        }
        if (seen.isEmpty()) {
            if (redmiAddr.isNotBlank() || secrets.p2pToken.isNotBlank()) seen.add(TransportProfile.shortTitle("p2p"))
            if (cfWorkerUrl.isNotBlank() || secrets.cfClientToken.isNotBlank()) seen.add(TransportProfile.shortTitle("cf"))
            if (vpsUrl.isNotBlank() || secrets.vpsToken.isNotBlank()) seen.add(TransportProfile.shortTitle("vps"))
            if (secrets.mqttToken.isNotBlank() || mqttBrokerUrl.isNotBlank()) seen.add(TransportProfile.shortTitle("mqtt"))
        }
        return seen.toList()
    }

    fun customTurnCount(): Int = turnProfiles.count { !it.isBuiltInCf && it.isValidCustom() }

    /** Returns a copy with all tokens, keys, and TURN passwords stripped from every field. */
    fun withoutSecrets(): ClientProfileSnapshot = copy(
        transportProfiles = transportProfiles.map {
            it.copy(
                relayPhoneToken = "",
                relayClientToken = "",
                e2eKey = "",
                turnPass = ""
            )
        },
        turnProfiles = turnProfiles.map { it.copy(pass = "") },
        secrets = ProfileSecrets()
    )

    /** Applies [incomingSecrets] onto this snapshot's secret fields, transport profiles, and TURN library. */
    fun withSecretsMerged(incomingSecrets: ProfileSecrets): ClientProfileSnapshot {
        val mergedTransports = transportProfiles.map { tp ->
            val ts = incomingSecrets.transportSecrets[tp.id]
            val fallbackE2e = when (tp.type) {
                "p2p" -> incomingSecrets.p2pToken
                "cf" -> incomingSecrets.cfE2eKey
                "vps" -> incomingSecrets.vpsE2eKey
                "mqtt" -> incomingSecrets.mqttToken
                else -> ""
            }
            val fallbackClientTok = when (tp.type) {
                "cf" -> incomingSecrets.cfClientToken
                "vps" -> incomingSecrets.vpsToken
                else -> ""
            }
            val fallbackPhoneTok = if (tp.type == "cf") incomingSecrets.cfPhoneToken else ""
            val fallbackTurnPass = if (tp.type == "mqtt") incomingSecrets.legacyTurnPass else ""
            tp.copy(
                e2eKey = ts?.e2eKey?.ifBlank { fallbackE2e } ?: fallbackE2e,
                relayClientToken = ts?.relayClientToken?.ifBlank { fallbackClientTok } ?: fallbackClientTok,
                relayPhoneToken = ts?.relayPhoneToken?.ifBlank { fallbackPhoneTok } ?: fallbackPhoneTok,
                turnPass = ts?.turnPass?.ifBlank { fallbackTurnPass } ?: fallbackTurnPass
            )
        }
        val mergedTurns = turnProfiles.map { turn ->
            val pw = incomingSecrets.turnPasswords[turn.id].orEmpty()
            turn.copy(pass = pw)
        }
        return copy(
            transportProfiles = mergedTransports,
            turnProfiles = mergedTurns,
            secrets = incomingSecrets
        )
    }

    /** Extracts a complete [ProfileSecrets] covering legacy fields, per-transport secrets, and TURN passwords. */
    fun collectAllSecrets(): ProfileSecrets {
        val turnPw = LinkedHashMap<String, String>()
        turnPw.putAll(secrets.turnPasswords)
        for (tp in turnProfiles) {
            if (!tp.isBuiltInCf && tp.pass.isNotBlank()) turnPw[tp.id] = tp.pass
        }
        val transSec = LinkedHashMap<String, TransportProfileSecret>()
        transSec.putAll(secrets.transportSecrets)
        for (p in transportProfiles) {
            val s = TransportProfileSecret(
                e2eKey = p.e2eKey,
                relayClientToken = p.relayClientToken,
                relayPhoneToken = p.relayPhoneToken,
                turnPass = p.turnPass
            )
            if (!s.isEmpty()) transSec[p.id] = s
        }
        return secrets.copy(
            turnPasswords = turnPw,
            transportSecrets = transSec
        )
    }

    companion object {
        fun defaults(): ClientProfileSnapshot = ClientProfileSnapshot()
    }
}

object ProfileNameResolver {
    private const val MAX_NAME_LEN = 40
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val NUMBER_SUFFIX_REGEX = Regex("""^(.*)\s+#([1-9]\d*)$""")

    fun splitBaseAndNumber(name: String): Pair<String, Int?> {
        val trimmed = name.trim()
        val match = NUMBER_SUFFIX_REGEX.matchEntire(trimmed) ?: return trimmed to null
        val base = match.groupValues[1].trim()
        val num = match.groupValues[2].toIntOrNull()
        return if (base.isNotEmpty() && num != null && num >= 1) base to num else trimmed to null
    }

    fun sanitizeBaseName(raw: String, fallback: String): String {
        val clean = raw.trim().replace(WHITESPACE_REGEX, " ").take(MAX_NAME_LEN).trim()
        if (clean.isNotEmpty()) return clean
        val fb = fallback.trim().replace(WHITESPACE_REGEX, " ").take(MAX_NAME_LEN).trim()
        return fb.ifEmpty { "Профиль" }
    }

    /**
     * Resolves a unique name for a newly created / imported / renamed profile:
     * - No existing profile shares base B (case-insensitive): returns existing unchanged + B (no #N).
     * - 1 existing profile shares base B without #N: renames it to "B #1" and returns "B #2".
     * - 2+ existing profiles share base B (or single already numbered): leaves existing untouched,
     *   assigns smallest unused positive integer k >= 1 ("B #k").
     */
    fun assignNameForNew(
        existing: List<ClientProfileMeta>,
        desiredBase: String,
        fallback: String
    ): Pair<List<ClientProfileMeta>, String> {
        val sanitized = sanitizeBaseName(desiredBase, fallback)
        val base = splitBaseAndNumber(sanitized).first.ifBlank { sanitizeBaseName(fallback, "Профиль") }
        val matchingIndices = existing.indices.filter {
            splitBaseAndNumber(existing[it].name).first.equals(base, ignoreCase = true)
        }
        if (matchingIndices.isEmpty()) {
            return existing to base
        }
        if (matchingIndices.size == 1) {
            val idx = matchingIndices[0]
            val only = existing[idx]
            val (onlyBase, onlyNum) = splitBaseAndNumber(only.name)
            if (onlyNum == null) {
                val updated = existing.toMutableList()
                updated[idx] = only.copy(name = "$onlyBase #1")
                return updated to "$base #2"
            }
            val nextNum = if (onlyNum == 1) 2 else 1
            return existing to "$base #$nextNum"
        }
        val used = HashSet<Int>()
        for (idx in matchingIndices) {
            splitBaseAndNumber(existing[idx].name).second?.let { used.add(it) }
        }
        var k = 1
        while (k in used) k++
        return existing to "$base #$k"
    }

    /**
     * After a profile with [affectedBase] is removed or renamed away:
     * - If exactly 1 profile remains with base [affectedBase] and it has "#N", strips "#N" back to pure base.
     * - If 2+ profiles remain, leaves their existing "#N" numbers completely untouched.
     */
    fun normalizeAfterRemovalOrRename(
        profiles: List<ClientProfileMeta>,
        affectedBase: String
    ): List<ClientProfileMeta> {
        val base = splitBaseAndNumber(affectedBase.trim()).first
        if (base.isEmpty()) return profiles
        val matchingIndices = profiles.indices.filter {
            splitBaseAndNumber(profiles[it].name).first.equals(base, ignoreCase = true)
        }
        if (matchingIndices.size != 1) return profiles
        val idx = matchingIndices[0]
        val only = profiles[idx]
        val (onlyBase, onlyNum) = splitBaseAndNumber(only.name)
        if (onlyNum == null) return profiles
        val updated = profiles.toMutableList()
        updated[idx] = only.copy(name = onlyBase)
        return updated
    }

    fun previewNameForNew(
        existing: List<ClientProfileMeta>,
        desiredBase: String,
        fallback: String
    ): String = assignNameForNew(existing, desiredBase, fallback).second
}

object ClientProfileCodec {
    const val FORMAT_ID = "tone-client-profile"
    const val CURRENT_SCHEMA_VERSION = 1
    const val MAX_FILE_BYTES = 1_048_576
    const val PBKDF2_ITERATIONS = 210_000
    const val MIN_PASSWORD_LENGTH = 6

    private const val KDF_ALGO = "PBKDF2WithHmacSHA256"
    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val MIN_ALLOWED_KDF_ITER = 10_000
    private const val MAX_ALLOWED_KDF_ITER = 2_000_000

    private val VALID_ROUTING_MODES = setOf("pc_only_silent", "phone_and_pc", "reject_if_pc_offline")
    private val VALID_THEME_MODES = setOf("dark", "auto", "light")
    private val VALID_LANGUAGES = setOf("", "ru", "en")
    private val AAD_BYTES = FORMAT_ID.toByteArray(Charsets.UTF_8)

    data class ProfileFilePreview(
        val name: String,
        val channels: List<String>,
        val turnCount: Int,
        val hasEncryptedSecrets: Boolean,
        val secretsExcluded: Boolean,
        val schemaVersion: Int,
        val appVersion: String
    )

    sealed class ImportError {
        object TooLarge : ImportError()
        object InvalidFile : ImportError()
        data class UnsupportedVersion(val appVersion: String, val minSchema: Int) : ImportError()
        object PasswordRequired : ImportError()
        object WrongPassword : ImportError()
    }

    sealed class ImportResult {
        data class Ok(
            val snapshot: ClientProfileSnapshot,
            val importedName: String,
            val sanitizedCount: Int,
            val secretsIncluded: Boolean
        ) : ImportResult()

        data class Err(val error: ImportError) : ImportResult()
    }

    fun exportToJson(
        name: String,
        snapshot: ClientProfileSnapshot,
        appVersion: String,
        appVersionCode: Int,
        includeSecrets: Boolean,
        password: String?
    ): String {
        val cleanSnap = snapshot.withoutSecrets()
        val root = JSONObject().apply {
            put("format", FORMAT_ID)
            put("schema_version", CURRENT_SCHEMA_VERSION)
            put("min_supported_schema_version", CURRENT_SCHEMA_VERSION)
            put("app_version", appVersion.trim())
            put("app_version_code", appVersionCode)
            put("exported_at_ms", System.currentTimeMillis())
            put("secrets_mode", if (includeSecrets) "encrypted" else "excluded")
            put("profile", encodeProfileBodyWithoutSecrets(name, cleanSnap))
        }
        if (includeSecrets) {
            val pwd = password?.trim().orEmpty()
            require(pwd.length >= MIN_PASSWORD_LENGTH) {
                "Password must be at least $MIN_PASSWORD_LENGTH characters when exporting secrets"
            }
            val secretsJson = snapshot.collectAllSecrets().toJson().toString()
            root.put("secrets_enc", encryptSecretsJson(secretsJson, pwd))
        }
        return root.toString(2)
    }

    internal fun encodeProfileBodyWithoutSecrets(name: String, snapshot: ClientProfileSnapshot): JSONObject {
        val clean = snapshot.withoutSecrets()
        val transportsArr = JSONArray()
        for (p in TransportProfile.normalizeOrder(clean.transportProfiles)) {
            transportsArr.put(p.toJson(includeServerSecrets = false))
        }
        val turnsArr = JSONArray()
        val seenTurns = LinkedHashSet<String>()
        for (t in clean.turnProfiles) {
            if (!t.isBuiltInCf && t.isValidCustom() && seenTurns.add(t.id)) {
                turnsArr.put(t.copy(pass = "").toJson())
            }
        }
        return JSONObject().apply {
            put("name", name.trim())
            put("connection_mode", clean.connectionMode)
            put("active_transport_profile_id", clean.activeTransportProfileId)
            put("client_enabled", clean.clientEnabled)
            put("auto_priority_enabled", clean.autoPriorityEnabled)
            put("cf_account_id", clean.cfAccountId)
            put("redmi_addr", clean.redmiAddr)
            put("cf_worker_url", clean.cfWorkerUrl)
            put("vps_url", clean.vpsUrl)
            put("mqtt_broker_url", clean.mqttBrokerUrl)
            put("turn_url", clean.turnUrl)
            put("turn_user", clean.turnUser)
            put("default_sim_slot", clean.defaultSimSlot)
            put("routing_mode", clean.routingMode)
            put("call_sound_enabled", clean.callSoundEnabled)
            put("call_vibrate_enabled", clean.callVibrateEnabled)
            put("auto_update_enabled", clean.autoUpdateEnabled)
            put("theme_mode", clean.themeMode)
            put("language", clean.language)
            put("server_charge_limit_enabled", clean.serverChargeLimitEnabled)
            put("server_oem_killer_disabled", clean.serverOemKillerDisabled)
            put("server_device_model", clean.serverDeviceModel)
            put("client_audio_profile", clean.clientAudioProfile.toJson())
            put("transport_profiles", transportsArr)
            put("turn_profiles", turnsArr)
        }
    }

    fun inspectBytes(
        rawBytes: ByteArray,
        targetVersion: Int = CURRENT_SCHEMA_VERSION
    ): Pair<ProfileFilePreview?, ImportError?> {
        val (root, err) = parseAndValidateEnvelope(rawBytes, targetVersion)
        if (err != null || root == null) return null to (err ?: ImportError.InvalidFile)
        val migrated = migrateToCurrent(root, targetVersion)
        val profileObj = migrated.opt("profile") as? JSONObject ?: return null to ImportError.InvalidFile
        val secretsMode = resolveSecretsMode(migrated) ?: return null to ImportError.InvalidFile
        val (parsedSnap, _) = decodeProfileBody(profileObj)
        val name = (profileObj.opt("name") as? String)?.trim().orEmpty()
        val preview = ProfileFilePreview(
            name = name,
            channels = parsedSnap.summaryChannels(),
            turnCount = parsedSnap.customTurnCount(),
            hasEncryptedSecrets = secretsMode == "encrypted",
            secretsExcluded = secretsMode == "excluded",
            schemaVersion = root.optInt("schema_version", 1),
            appVersion = root.optString("app_version").trim()
        )
        return preview to null
    }

    /**
     * Sequential migration chain for forward/backward schema evolution.
     * Does not mutate the input object and never drops unknown fields.
     */
    fun migrateToCurrent(root: JSONObject, targetVersion: Int = CURRENT_SCHEMA_VERSION): JSONObject {
        val copy = JSONObject(root.toString())
        var ver = copy.optInt("schema_version", 1)
        while (ver < targetVersion) {
            when (ver) {
                // Sequential migrations go here as future schema versions are added (e.g. 1 -> migrateV1ToV2(copy); ver = 2).
                else -> break
            }
        }
        copy.put("schema_version", ver)
        return copy
    }

    fun decodeBytes(
        rawBytes: ByteArray,
        password: String? = null,
        targetVersion: Int = CURRENT_SCHEMA_VERSION
    ): ImportResult {
        val (root, err) = parseAndValidateEnvelope(rawBytes, targetVersion)
        if (err != null || root == null) return ImportResult.Err(err ?: ImportError.InvalidFile)
        val migrated = migrateToCurrent(root, targetVersion)
        val profileObj = migrated.opt("profile") as? JSONObject ?: return ImportResult.Err(ImportError.InvalidFile)
        val secretsMode = resolveSecretsMode(migrated) ?: return ImportResult.Err(ImportError.InvalidFile)

        val secretsIncluded: Boolean
        val decodedSecrets: ProfileSecrets
        if (secretsMode == "encrypted") {
            val pwd = password?.trim().orEmpty()
            if (pwd.isEmpty()) return ImportResult.Err(ImportError.PasswordRequired)
            val encObj = migrated.opt("secrets_enc") as? JSONObject
                ?: return ImportResult.Err(ImportError.InvalidFile)
            val (plainSecretsJson, decErr) = decryptSecretsJson(encObj, pwd)
            if (decErr != null || plainSecretsJson == null) {
                return ImportResult.Err(decErr ?: ImportError.InvalidFile)
            }
            val secObj = runCatching { JSONObject(plainSecretsJson) }.getOrNull()
                ?: return ImportResult.Err(ImportError.InvalidFile)
            decodedSecrets = ProfileSecrets.fromJson(secObj)
            secretsIncluded = true
        } else {
            // Explicitly ignore any unencrypted plaintext `secrets` block in hand-crafted files.
            decodedSecrets = ProfileSecrets()
            secretsIncluded = false
        }

        val (baseSnap, sanitizedCount) = decodeProfileBody(profileObj)
        val finalSnap = if (secretsIncluded) baseSnap.withSecretsMerged(decodedSecrets) else baseSnap.withoutSecrets()
        val importedName = (profileObj.opt("name") as? String)?.trim().orEmpty()
        return ImportResult.Ok(
            snapshot = finalSnap,
            importedName = importedName,
            sanitizedCount = sanitizedCount,
            secretsIncluded = secretsIncluded
        )
    }

    private fun parseAndValidateEnvelope(
        rawBytes: ByteArray,
        targetVersion: Int
    ): Pair<JSONObject?, ImportError?> {
        if (rawBytes.size > MAX_FILE_BYTES) return null to ImportError.TooLarge
        if (rawBytes.isEmpty()) return null to ImportError.InvalidFile
        val text = runCatching { String(rawBytes, Charsets.UTF_8) }.getOrNull()
            ?: return null to ImportError.InvalidFile
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return null to ImportError.InvalidFile
        val formatVal = root.opt("format")
        if (formatVal !is String || formatVal != FORMAT_ID) {
            return null to ImportError.InvalidFile
        }
        val schemaNum = exactInt(root.opt("schema_version")) ?: return null to ImportError.InvalidFile
        if (schemaNum < 1) return null to ImportError.InvalidFile

        val minSchema = if (root.has("min_supported_schema_version") && !root.isNull("min_supported_schema_version")) {
            exactInt(root.opt("min_supported_schema_version")) ?: return null to ImportError.InvalidFile
        } else {
            if (schemaNum == 1) 1 else schemaNum
        }
        if (minSchema < 1) return null to ImportError.InvalidFile
        if (minSchema > targetVersion) {
            val appVer = (root.opt("app_version") as? String)?.trim().orEmpty()
            return null to ImportError.UnsupportedVersion(appVer, minSchema)
        }
        if (root.opt("profile") !is JSONObject) return null to ImportError.InvalidFile
        return root to null
    }

    private fun resolveSecretsMode(root: JSONObject): String? {
        val rawMode = root.opt("secrets_mode")
        val mode = when {
            rawMode == null || rawMode === JSONObject.NULL ->
                if (root.opt("secrets_enc") is JSONObject) "encrypted" else "excluded"
            rawMode is String -> rawMode.trim().lowercase(Locale.ROOT)
            else -> return null
        }
        return when (mode) {
            "encrypted" -> if (root.opt("secrets_enc") is JSONObject) "encrypted" else null
            "excluded" -> "excluded"
            else -> null
        }
    }

    private fun exactInt(value: Any?): Int? {
        if (value !is Number) return null
        val d = value.toDouble()
        if (!d.isFinite()) return null
        val i = value.toInt()
        return if (d == i.toDouble()) i else null
    }

    internal fun decodeProfileBody(o: JSONObject): Pair<ClientProfileSnapshot, Int> {
        val defaults = ClientProfileSnapshot.defaults()
        var sanitized = 0

        fun readString(key: String, default: String, sanitizeTok: Boolean = false): String {
            if (!o.has(key) || o.isNull(key)) return default
            val v = o.opt(key)
            if (v !is String) {
                sanitized++
                return default
            }
            return if (sanitizeTok) ClientLogic.sanitizeToken(v) else v.trim()
        }

        fun readBool(key: String, default: Boolean): Boolean {
            if (!o.has(key) || o.isNull(key)) return default
            val v = o.opt(key)
            if (v !is Boolean) {
                sanitized++
                return default
            }
            return v
        }

        fun readEnum(key: String, allowed: Set<String>, default: String, lowercase: Boolean = true): String {
            if (!o.has(key) || o.isNull(key)) return default
            val v = o.opt(key)
            if (v !is String) {
                sanitized++
                return default
            }
            val clean = if (lowercase) v.trim().lowercase(Locale.ROOT) else v.trim()
            if (clean !in allowed) {
                sanitized++
                return default
            }
            return clean
        }

        val connectionMode = readEnum("connection_mode", TransportProfile.VALID_TYPES, defaults.connectionMode)
        val activeTransportProfileId = readString("active_transport_profile_id", defaults.activeTransportProfileId)
        val clientEnabled = readBool("client_enabled", defaults.clientEnabled)
        val autoPriorityEnabled = readBool("auto_priority_enabled", defaults.autoPriorityEnabled)
        val cfAccountId = readString("cf_account_id", defaults.cfAccountId)
        val redmiAddr = readString("redmi_addr", defaults.redmiAddr, sanitizeTok = true)
        val cfWorkerUrl = readString("cf_worker_url", defaults.cfWorkerUrl, sanitizeTok = true).trimEnd('/')
        val vpsUrl = readString("vps_url", defaults.vpsUrl, sanitizeTok = true)
        val mqttBrokerUrl = readString("mqtt_broker_url", defaults.mqttBrokerUrl, sanitizeTok = true)

        val rawTurnUrl = readString("turn_url", defaults.turnUrl, sanitizeTok = true)
        val turnUrl = if (rawTurnUrl.isBlank()) {
            ""
        } else {
            val clean = SharedHelpers.sanitizeTurnUrl(rawTurnUrl)
            if (clean == null) {
                sanitized++
                ""
            } else clean
        }
        val turnUser = readString("turn_user", defaults.turnUser)

        val defaultSimSlot = if (!o.has("default_sim_slot") || o.isNull("default_sim_slot")) {
            defaults.defaultSimSlot
        } else {
            val slot = exactInt(o.opt("default_sim_slot"))
            if (slot == null || slot !in 0 until ClientLogic.MAX_SIM_SLOTS) {
                sanitized++
                defaults.defaultSimSlot
            } else slot
        }

        val routingMode = readEnum("routing_mode", VALID_ROUTING_MODES, defaults.routingMode)
        val callSoundEnabled = readBool("call_sound_enabled", defaults.callSoundEnabled)
        val callVibrateEnabled = readBool("call_vibrate_enabled", defaults.callVibrateEnabled)
        val autoUpdateEnabled = readBool("auto_update_enabled", defaults.autoUpdateEnabled)
        val themeMode = readEnum("theme_mode", VALID_THEME_MODES, defaults.themeMode)
        val language = readEnum("language", VALID_LANGUAGES, defaults.language)
        val serverChargeLimitEnabled = readBool("server_charge_limit_enabled", defaults.serverChargeLimitEnabled)
        val serverOemKillerDisabled = readBool("server_oem_killer_disabled", defaults.serverOemKillerDisabled)
        val serverDeviceModel = readString("server_device_model", defaults.serverDeviceModel)
        val clientAudioProfile = if (!o.has("client_audio_profile") || o.isNull("client_audio_profile")) {
            defaults.clientAudioProfile
        } else {
            val rawCap = o.opt("client_audio_profile")
            if (rawCap is JSONObject) ClientAudioProfile.fromJson(rawCap)
            else {
                sanitized++
                defaults.clientAudioProfile
            }
        }

        val transportProfiles = mutableListOf<TransportProfile>()
        if (o.has("transport_profiles") && !o.isNull("transport_profiles")) {
            val rawArr = o.opt("transport_profiles")
            if (rawArr !is JSONArray) {
                sanitized++
            } else {
                for (i in 0 until rawArr.length()) {
                    val item = rawArr.opt(i) as? JSONObject
                    if (item == null) {
                        sanitized++
                        continue
                    }
                    val (parsed, itemSanitized) = decodeTransportProfileWithoutSecrets(item, i)
                    sanitized += itemSanitized
                    if (parsed != null) transportProfiles.add(parsed)
                }
            }
        }

        val turnProfiles = mutableListOf<TurnProfile>()
        val seenTurnIds = LinkedHashSet<String>()
        if (o.has("turn_profiles") && !o.isNull("turn_profiles")) {
            val rawArr = o.opt("turn_profiles")
            if (rawArr !is JSONArray) {
                sanitized++
            } else {
                for (i in 0 until rawArr.length()) {
                    val item = rawArr.opt(i) as? JSONObject
                    if (item == null) {
                        sanitized++
                        continue
                    }
                    val (parsed, itemSanitized) = decodeTurnProfileWithoutSecrets(item)
                    sanitized += itemSanitized
                    if (parsed != null && !parsed.isBuiltInCf && seenTurnIds.add(parsed.id)) {
                        turnProfiles.add(parsed)
                    }
                }
            }
        }

        val snapshot = ClientProfileSnapshot(
            connectionMode = connectionMode,
            activeTransportProfileId = activeTransportProfileId,
            clientEnabled = clientEnabled,
            autoPriorityEnabled = autoPriorityEnabled,
            cfAccountId = cfAccountId,
            redmiAddr = redmiAddr,
            cfWorkerUrl = cfWorkerUrl,
            vpsUrl = vpsUrl,
            mqttBrokerUrl = mqttBrokerUrl,
            turnUrl = turnUrl,
            turnUser = turnUser,
            transportProfiles = TransportProfile.normalizeOrder(transportProfiles),
            turnProfiles = turnProfiles,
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
            secrets = ProfileSecrets()
        )
        return snapshot to sanitized
    }

    private fun decodeTransportProfileWithoutSecrets(
        o: JSONObject,
        fallbackPriority: Int
    ): Pair<TransportProfile?, Int> {
        var sanitized = 0
        val rawType = o.opt("type")
        val type = if (rawType is String) rawType.trim().lowercase(Locale.ROOT) else ""
        if (type !in TransportProfile.VALID_TYPES) {
            return null to 1
        }
        val id = (o.opt("id") as? String)?.trim()?.ifBlank { type } ?: type
        val label = if (!o.has("label") || o.isNull("label")) "" else {
            (o.opt("label") as? String)?.trim() ?: run { sanitized++; "" }
        }
        val enabled = if (!o.has("enabled") || o.isNull("enabled")) true else {
            (o.opt("enabled") as? Boolean) ?: run { sanitized++; true }
        }
        val priority = if (!o.has("priority") || o.isNull("priority")) fallbackPriority else {
            exactInt(o.opt("priority"))?.takeIf { it >= 0 } ?: run { sanitized++; fallbackPriority }
        }
        val addr = if (!o.has("addr") || o.isNull("addr")) "" else {
            (o.opt("addr") as? String)?.trim()?.trimEnd('/') ?: run { sanitized++; "" }
        }
        val p2pPort = if (!o.has("p2p_port") || o.isNull("p2p_port")) 8765 else {
            exactInt(o.opt("p2p_port"))?.takeIf { it in 1024..65534 } ?: run { sanitized++; 8765 }
        }
        val mqttBrokerUrl = if (!o.has("mqtt_broker") || o.isNull("mqtt_broker")) "" else {
            (o.opt("mqtt_broker") as? String)?.trim() ?: run { sanitized++; "" }
        }
        val turnUrl = if (!o.has("turn_url") || o.isNull("turn_url")) "" else {
            val raw = (o.opt("turn_url") as? String)?.trim()
            if (raw == null) {
                sanitized++
                ""
            } else if (raw.isEmpty()) {
                ""
            } else {
                SharedHelpers.sanitizeTurnUrl(raw) ?: run { sanitized++; "" }
            }
        }
        val turnUser = if (!o.has("turn_user") || o.isNull("turn_user")) "" else {
            (o.opt("turn_user") as? String)?.trim() ?: run { sanitized++; "" }
        }
        val turnOrder = decodeStringListChecked(o, "turn_order") { sanitized++ }
        val disabledTurnIds = decodeStringListChecked(o, "disabled_turn_ids") { sanitized++ }.toSet()
        val autoTurnPriority = if (!o.has("auto_turn_priority") || o.isNull("auto_turn_priority")) true else {
            (o.opt("auto_turn_priority") as? Boolean) ?: run { sanitized++; true }
        }
        // Intentionally strip any plaintext secret keys from the unencrypted transport object.
        return TransportProfile(
            id = id,
            type = type,
            label = label,
            enabled = enabled,
            priority = priority,
            addr = addr,
            p2pPort = p2pPort,
            relayPhoneToken = "",
            relayClientToken = "",
            e2eKey = "",
            mqttBrokerUrl = mqttBrokerUrl,
            turnUrl = turnUrl,
            turnUser = turnUser,
            turnPass = "",
            turnOrder = turnOrder,
            disabledTurnIds = disabledTurnIds,
            autoTurnPriority = autoTurnPriority
        ) to sanitized
    }

    private fun decodeTurnProfileWithoutSecrets(o: JSONObject): Pair<TurnProfile?, Int> {
        var sanitized = 0
        val id = (o.opt("id") as? String)?.trim().orEmpty()
        if (id.isEmpty() || id == TurnProfile.BUILT_IN_CF_ID || o.optBoolean("built_in_cf", false)) {
            return null to 1
        }
        val rawUrl = (o.opt("url") as? String)?.trim().orEmpty()
        val cleanUrl = SharedHelpers.sanitizeTurnUrl(rawUrl) ?: return null to 1
        val name = if (!o.has("name") || o.isNull("name")) "" else {
            (o.opt("name") as? String)?.trim() ?: run { sanitized++; "" }
        }
        val user = if (!o.has("user") || o.isNull("user")) "" else {
            (o.opt("user") as? String)?.trim() ?: run { sanitized++; "" }
        }
        val monthlyLimitGb = if (!o.has("monthly_limit_gb") || o.isNull("monthly_limit_gb")) {
            0.0
        } else {
            val raw = o.opt("monthly_limit_gb")
            val num = (raw as? Number)?.toDouble()
            if (num == null || !num.isFinite() || num < 0.0 || num > 100_000.0) {
                sanitized++
                0.0
            } else num
        }
        val resetDay = if (!o.has("reset_day_of_month") || o.isNull("reset_day_of_month")) {
            0
        } else {
            val d = exactInt(o.opt("reset_day_of_month"))
            if (d == null || d !in 0..31) {
                sanitized++
                0
            } else d
        }
        return TurnProfile(
            id = id,
            name = name,
            url = cleanUrl,
            user = user,
            pass = "",
            isBuiltInCf = false,
            monthlyLimitGb = monthlyLimitGb,
            resetDayOfMonth = resetDay
        ) to sanitized
    }

    private fun decodeStringListChecked(
        o: JSONObject,
        key: String,
        onInvalid: () -> Unit
    ): List<String> {
        if (!o.has(key) || o.isNull(key)) return emptyList()
        val raw = o.opt(key)
        if (raw !is JSONArray) {
            onInvalid()
            return emptyList()
        }
        val out = mutableListOf<String>()
        val seen = LinkedHashSet<String>()
        for (i in 0 until raw.length()) {
            val item = raw.opt(i)
            if (item !is String) {
                onInvalid()
                continue
            }
            val s = item.trim()
            if (s.isNotEmpty() && seen.add(s)) out.add(s)
        }
        return out
    }

    private fun deriveAesKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            val skf = SecretKeyFactory.getInstance(KDF_ALGO)
            SecretKeySpec(skf.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun encryptSecretsJson(plainJson: String, password: String): JSONObject {
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val key = deriveAesKey(password, salt, PBKDF2_ITERATIONS)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(AAD_BYTES)
        val ct = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return JSONObject().apply {
            put("kdf", KDF_ALGO)
            put("iter", PBKDF2_ITERATIONS)
            put("salt", enc.encodeToString(salt))
            put("iv", enc.encodeToString(iv))
            put("ct", enc.encodeToString(ct))
        }
    }

    private fun decryptSecretsJson(encObj: JSONObject, password: String): Pair<String?, ImportError?> {
        val kdf = (encObj.opt("kdf") as? String)?.trim().orEmpty()
        if (kdf != KDF_ALGO) return null to ImportError.InvalidFile
        val iter = exactInt(encObj.opt("iter")) ?: return null to ImportError.InvalidFile
        if (iter !in MIN_ALLOWED_KDF_ITER..MAX_ALLOWED_KDF_ITER) return null to ImportError.InvalidFile
        val saltB64 = (encObj.opt("salt") as? String)?.trim().orEmpty()
        val ivB64 = (encObj.opt("iv") as? String)?.trim().orEmpty()
        val ctB64 = (encObj.opt("ct") as? String)?.trim().orEmpty()
        if (saltB64.isEmpty() || ivB64.isEmpty() || ctB64.isEmpty()) return null to ImportError.InvalidFile
        val dec = Base64.getDecoder()
        val salt = runCatching { dec.decode(saltB64) }.getOrNull() ?: return null to ImportError.InvalidFile
        val iv = runCatching { dec.decode(ivB64) }.getOrNull() ?: return null to ImportError.InvalidFile
        val ct = runCatching { dec.decode(ctB64) }.getOrNull() ?: return null to ImportError.InvalidFile
        if (salt.size != SALT_BYTES || iv.size != IV_BYTES || ct.size <= 16) {
            return null to ImportError.InvalidFile
        }
        return try {
            val key = deriveAesKey(password, salt, iter)
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
            plain to null
        } catch (_: AEADBadTagException) {
            null to ImportError.WrongPassword
        } catch (_: Exception) {
            null to ImportError.WrongPassword
        }
    }
}
