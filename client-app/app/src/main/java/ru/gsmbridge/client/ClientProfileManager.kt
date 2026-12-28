package ru.gsmbridge.client

import android.content.Context
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

/**
 * Manages multiple isolated Tone Client profiles (per-profile settings, secrets, and SQLite DB).
 * Preserves existing single-profile installs as Profile 1 ("default" + gsm_client.db) without data loss.
 */
object ClientProfileManager {
    private const val REGISTRY_PREFS = "tone_profiles_registry"
    private const val KEY_PROFILES_JSON = "profiles_json"
    private const val KEY_ACTIVE_ID = "active_id"

    private const val SNAPSHOT_PREFS_PREFIX = "tone_profile_data_"
    private const val KEY_SNAPSHOT_JSON = "snapshot_json"
    private const val KEY_SECRETS_ENC = "secrets_enc"
    private const val PREFIX_KEYSTORE = "ks:"
    private const val PREFIX_PLAIN_FALLBACK = "plain:"
    private const val DEFAULT_PROFILE_ID = "default"

    private val lock = Any()

    data class SwitchOutcome(
        val meta: ClientProfileMeta,
        val themeChanged: Boolean,
        val languageChanged: Boolean
    )

    data class ImportApplyResult(
        val outcome: SwitchOutcome,
        val sanitizedCount: Int,
        val secretsIncluded: Boolean
    )

    fun ensureInitialized(context: Context, defaultBaseName: String = "Профиль"): ClientProfileMeta {
        val appCtx = context.applicationContext
        return synchronized(lock) { ensureInitializedLocked(appCtx, defaultBaseName) }
    }

    fun listProfiles(context: Context): List<ClientProfileMeta> {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            ensureInitializedLocked(appCtx)
            readRegistryListLocked(appCtx)
        }
    }

    fun getActiveProfile(context: Context): ClientProfileMeta {
        val appCtx = context.applicationContext
        return synchronized(lock) { ensureInitializedLocked(appCtx) }
    }

    /** Lightweight lookup for [ClientDb.getInstance] without triggering full initialization recursion. */
    fun activeDbFileName(context: Context): String {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            val reg = registryPrefs(appCtx)
            val list = ClientProfileMeta.decodeList(reg.getString(KEY_PROFILES_JSON, null))
            val activeId = reg.getString(KEY_ACTIVE_ID, null)?.trim().orEmpty()
            list.firstOrNull { it.id == activeId }?.dbFileName
                ?: list.firstOrNull()?.dbFileName
                ?: ClientDb.DEFAULT_DB_NAME
        }
    }

    fun getProfileSummary(context: Context, meta: ClientProfileMeta): Pair<List<String>, Int> {
        val appCtx = context.applicationContext
        val snap = synchronized(lock) {
            val active = ensureInitializedLocked(appCtx)
            if (meta.id == active.id) {
                ClientPrefs(appCtx).captureProfileSnapshot()
            } else {
                loadSnapshotLocked(appCtx, meta.id)
            }
        }
        return snap.summaryChannels() to snap.customTurnCount()
    }

    fun createEmptyProfile(context: Context, defaultBaseName: String): SwitchOutcome {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            val currentActive = ensureInitializedLocked(appCtx, defaultBaseName)
            val prefs = ClientPrefs(appCtx)
            val prevSnap = prefs.captureProfileSnapshot()
            saveSnapshotLocked(appCtx, currentActive.id, prevSnap)

            val now = System.currentTimeMillis()
            val profiles = readRegistryListLocked(appCtx).map {
                if (it.id == currentActive.id) it.copy(updatedAtMs = now) else it
            }
            val (updatedExisting, assignedName) = ProfileNameResolver.assignNameForNew(
                existing = profiles,
                desiredBase = defaultBaseName,
                fallback = defaultBaseName
            )
            val newId = generateUniqueProfileId(updatedExisting)
            val newMeta = ClientProfileMeta(
                id = newId,
                name = assignedName,
                isCustomName = false,
                dbFileName = "gsm_client_p_$newId.db",
                createdAtMs = now,
                updatedAtMs = now
            )
            val emptySnap = ClientProfileSnapshot.defaults()
            saveSnapshotLocked(appCtx, newId, emptySnap)
            writeRegistryLocked(appCtx, updatedExisting + newMeta, newId)
            prefs.resetToDefaultsForNewProfile()
            ClientDb.switchDatabase(appCtx, newMeta.dbFileName)

            SwitchOutcome(
                meta = newMeta,
                themeChanged = emptySnap.themeMode != prevSnap.themeMode,
                languageChanged = emptySnap.language != prevSnap.language
            )
        }
    }

    fun switchProfile(context: Context, targetId: String): SwitchOutcome? {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            val currentActive = ensureInitializedLocked(appCtx)
            val profiles = readRegistryListLocked(appCtx)
            val target = profiles.firstOrNull { it.id == targetId } ?: return@synchronized null
            if (target.id == currentActive.id) {
                return@synchronized SwitchOutcome(target, themeChanged = false, languageChanged = false)
            }
            val prefs = ClientPrefs(appCtx)
            val prevSnap = prefs.captureProfileSnapshot()
            saveSnapshotLocked(appCtx, currentActive.id, prevSnap)

            val now = System.currentTimeMillis()
            val updatedProfiles = profiles.map {
                if (it.id == currentActive.id) it.copy(updatedAtMs = now) else it
            }
            val targetSnap = loadSnapshotLocked(appCtx, target.id)
            prefs.applyProfileSnapshot(targetSnap)
            writeRegistryLocked(appCtx, updatedProfiles, target.id)
            ClientDb.switchDatabase(appCtx, target.dbFileName)

            SwitchOutcome(
                meta = target,
                themeChanged = targetSnap.themeMode != prevSnap.themeMode,
                languageChanged = targetSnap.language != prevSnap.language
            )
        }
    }

    fun renameProfile(
        context: Context,
        id: String,
        rawNewName: String,
        fallbackBase: String
    ): ClientProfileMeta? {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            val active = ensureInitializedLocked(appCtx, fallbackBase)
            val profiles = readRegistryListLocked(appCtx)
            val targetIdx = profiles.indexOfFirst { it.id == id }
            if (targetIdx < 0) return@synchronized null
            val target = profiles[targetIdx]
            val now = System.currentTimeMillis()
            val cleanDesired = ProfileNameResolver.sanitizeBaseName(rawNewName, fallbackBase)
            val oldBase = ProfileNameResolver.splitBaseAndNumber(target.name).first
            val newBase = ProfileNameResolver.splitBaseAndNumber(cleanDesired).first

            val others = profiles.filter { it.id != id }
            val rebuilt: List<ClientProfileMeta>
            val updatedTarget: ClientProfileMeta

            if (newBase.equals(oldBase, ignoreCase = true) && target.name.equals(cleanDesired, ignoreCase = true)) {
                updatedTarget = target.copy(name = cleanDesired, isCustomName = true, updatedAtMs = now)
                rebuilt = profiles.toMutableList().also { it[targetIdx] = updatedTarget }
            } else {
                val normalizedOthers = ProfileNameResolver.normalizeAfterRemovalOrRename(others, oldBase)
                val (resolvedOthers, assignedName) = ProfileNameResolver.assignNameForNew(
                    existing = normalizedOthers,
                    desiredBase = cleanDesired,
                    fallback = fallbackBase
                )
                updatedTarget = target.copy(name = assignedName, isCustomName = true, updatedAtMs = now)
                val byId = resolvedOthers.associateBy { it.id }
                rebuilt = profiles.map { p ->
                    if (p.id == id) updatedTarget else (byId[p.id] ?: p)
                }
            }
            writeRegistryLocked(appCtx, rebuilt, active.id)
            updatedTarget
        }
    }

    /**
     * Deletes profile [id] along with its stored snapshot and SQLite DB.
     * Refuses if only 1 profile remains. Returns [SwitchOutcome] if the deleted profile was active
     * (and switched to the first remaining profile), or null if refused or an inactive profile was deleted.
     */
    fun deleteProfile(context: Context, id: String): SwitchOutcome? {
        val appCtx = context.applicationContext
        return synchronized(lock) {
            val active = ensureInitializedLocked(appCtx)
            val profiles = readRegistryListLocked(appCtx)
            if (profiles.size <= 1) return@synchronized null
            val target = profiles.firstOrNull { it.id == id } ?: return@synchronized null
            val deletedBase = ProfileNameResolver.splitBaseAndNumber(target.name).first
            val remaining = ProfileNameResolver.normalizeAfterRemovalOrRename(
                profiles = profiles.filter { it.id != id },
                affectedBase = deletedBase
            )
            if (remaining.isEmpty()) return@synchronized null

            val wasActive = (active.id == id)
            val outcome = if (wasActive) {
                val next = remaining.first()
                val prefs = ClientPrefs(appCtx)
                val prevSnap = prefs.captureProfileSnapshot()
                val nextSnap = loadSnapshotLocked(appCtx, next.id)
                prefs.applyProfileSnapshot(nextSnap)
                writeRegistryLocked(appCtx, remaining, next.id)
                ClientDb.switchDatabase(appCtx, next.dbFileName)
                SwitchOutcome(
                    meta = next,
                    themeChanged = nextSnap.themeMode != prevSnap.themeMode,
                    languageChanged = nextSnap.language != prevSnap.language
                )
            } else {
                writeRegistryLocked(appCtx, remaining, active.id)
                null
            }
            deleteSnapshotPrefsLocked(appCtx, target.id)
            ClientDb.deleteProfileDatabase(appCtx, target.dbFileName)
            outcome
        }
    }

    fun onServerDeviceModelObserved(context: Context, rawModel: String): ClientProfileMeta? {
        val cleanModel = rawModel.trim()
        if (cleanModel.isEmpty()) return null
        val appCtx = context.applicationContext
        return synchronized(lock) {
            val active = ensureInitializedLocked(appCtx)
            if (active.isCustomName) return@synchronized null
            val desiredBase = ProfileNameResolver.sanitizeBaseName(cleanModel, active.name)
            val currentBase = ProfileNameResolver.splitBaseAndNumber(active.name).first
            if (currentBase.equals(desiredBase, ignoreCase = true)) return@synchronized null

            val profiles = readRegistryListLocked(appCtx)
            val others = profiles.filter { it.id != active.id }
            val normalizedOthers = ProfileNameResolver.normalizeAfterRemovalOrRename(others, currentBase)
            val (resolvedOthers, assignedName) = ProfileNameResolver.assignNameForNew(
                existing = normalizedOthers,
                desiredBase = desiredBase,
                fallback = active.name
            )
            val updatedActive = active.copy(
                name = assignedName,
                isCustomName = false,
                updatedAtMs = System.currentTimeMillis()
            )
            val byId = resolvedOthers.associateBy { it.id }
            val rebuilt = profiles.map { p ->
                if (p.id == active.id) updatedActive else (byId[p.id] ?: p)
            }
            writeRegistryLocked(appCtx, rebuilt, updatedActive.id)
            updatedActive
        }
    }

    fun exportProfileJson(
        context: Context,
        profileId: String,
        appVersion: String,
        appVersionCode: Int,
        includeSecrets: Boolean,
        password: String?
    ): String? {
        val appCtx = context.applicationContext
        val (meta, snap) = synchronized(lock) {
            val active = ensureInitializedLocked(appCtx)
            val target = readRegistryListLocked(appCtx).firstOrNull { it.id == profileId }
                ?: return null
            val snapshot = if (target.id == active.id) {
                ClientPrefs(appCtx).captureProfileSnapshot().also {
                    saveSnapshotLocked(appCtx, target.id, it)
                }
            } else {
                loadSnapshotLocked(appCtx, target.id)
            }
            target to snapshot
        }
        return ClientProfileCodec.exportToJson(
            name = meta.name,
            snapshot = snap,
            appVersion = appVersion,
            appVersionCode = appVersionCode,
            includeSecrets = includeSecrets,
            password = password
        )
    }

    fun importAsNewProfile(
        context: Context,
        rawBytes: ByteArray,
        password: String?,
        defaultBaseName: String
    ): Pair<ImportApplyResult?, ClientProfileCodec.ImportError?> {
        // Pure in-memory decode & verification first — touch nothing on error.
        val decoded = ClientProfileCodec.decodeBytes(rawBytes, password)
        if (decoded is ClientProfileCodec.ImportResult.Err) {
            return null to decoded.error
        }
        val ok = decoded as ClientProfileCodec.ImportResult.Ok
        val appCtx = context.applicationContext

        return synchronized(lock) {
            val currentActive = ensureInitializedLocked(appCtx, defaultBaseName)
            val prefs = ClientPrefs(appCtx)
            val prevSnap = prefs.captureProfileSnapshot()
            saveSnapshotLocked(appCtx, currentActive.id, prevSnap)

            val now = System.currentTimeMillis()
            val profiles = readRegistryListLocked(appCtx).map {
                if (it.id == currentActive.id) it.copy(updatedAtMs = now) else it
            }
            val desiredBase = ok.importedName.ifBlank {
                ok.snapshot.serverDeviceModel.ifBlank { defaultBaseName }
            }
            val (updatedExisting, assignedName) = ProfileNameResolver.assignNameForNew(
                existing = profiles,
                desiredBase = desiredBase,
                fallback = defaultBaseName
            )
            val newId = generateUniqueProfileId(updatedExisting)
            val newMeta = ClientProfileMeta(
                id = newId,
                name = assignedName,
                isCustomName = ok.importedName.isNotBlank(),
                dbFileName = "gsm_client_p_$newId.db",
                createdAtMs = now,
                updatedAtMs = now
            )
            saveSnapshotLocked(appCtx, newId, ok.snapshot)
            prefs.applyProfileSnapshot(ok.snapshot)
            writeRegistryLocked(appCtx, updatedExisting + newMeta, newId)
            ClientDb.switchDatabase(appCtx, newMeta.dbFileName)

            val outcome = SwitchOutcome(
                meta = newMeta,
                themeChanged = ok.snapshot.themeMode != prevSnap.themeMode,
                languageChanged = ok.snapshot.language != prevSnap.language
            )
            ImportApplyResult(
                outcome = outcome,
                sanitizedCount = ok.sanitizedCount,
                secretsIncluded = ok.secretsIncluded
            ) to null
        }
    }

    fun importOverwriteActive(
        context: Context,
        rawBytes: ByteArray,
        password: String?
    ): Pair<ImportApplyResult?, ClientProfileCodec.ImportError?> {
        // Pure in-memory decode & verification first — touch nothing on error.
        val decoded = ClientProfileCodec.decodeBytes(rawBytes, password)
        if (decoded is ClientProfileCodec.ImportResult.Err) {
            return null to decoded.error
        }
        val ok = decoded as ClientProfileCodec.ImportResult.Ok
        val appCtx = context.applicationContext

        return synchronized(lock) {
            val active = ensureInitializedLocked(appCtx)
            val prefs = ClientPrefs(appCtx)
            val prevSnap = prefs.captureProfileSnapshot()
            val now = System.currentTimeMillis()
            val updatedActive = active.copy(updatedAtMs = now)
            val profiles = readRegistryListLocked(appCtx).map {
                if (it.id == active.id) updatedActive else it
            }
            saveSnapshotLocked(appCtx, active.id, ok.snapshot)
            prefs.applyProfileSnapshot(ok.snapshot)
            writeRegistryLocked(appCtx, profiles, active.id)

            val outcome = SwitchOutcome(
                meta = updatedActive,
                themeChanged = ok.snapshot.themeMode != prevSnap.themeMode,
                languageChanged = ok.snapshot.language != prevSnap.language
            )
            ImportApplyResult(
                outcome = outcome,
                sanitizedCount = ok.sanitizedCount,
                secretsIncluded = ok.secretsIncluded
            ) to null
        }
    }

    private fun ensureInitializedLocked(
        appCtx: Context,
        defaultBaseName: String = "Профиль"
    ): ClientProfileMeta {
        val reg = registryPrefs(appCtx)
        val existing = ClientProfileMeta.decodeList(reg.getString(KEY_PROFILES_JSON, null))
        val activeId = reg.getString(KEY_ACTIVE_ID, null)?.trim().orEmpty()
        if (existing.isNotEmpty()) {
            existing.firstOrNull { it.id == activeId }?.let { return it }
            val fallback = existing.first()
            writeRegistryLocked(appCtx, existing, fallback.id)
            return fallback
        }
        val liveSnap = ClientPrefs(appCtx).captureProfileSnapshot()
        val initialName = if (liveSnap.serverDeviceModel.isNotBlank()) {
            ProfileNameResolver.sanitizeBaseName(liveSnap.serverDeviceModel, defaultBaseName)
        } else {
            ProfileNameResolver.sanitizeBaseName(defaultBaseName, "Профиль")
        }
        val now = System.currentTimeMillis()
        val initialMeta = ClientProfileMeta(
            id = DEFAULT_PROFILE_ID,
            name = initialName,
            isCustomName = false,
            dbFileName = ClientDb.DEFAULT_DB_NAME,
            createdAtMs = now,
            updatedAtMs = now
        )
        saveSnapshotLocked(appCtx, initialMeta.id, liveSnap)
        writeRegistryLocked(appCtx, listOf(initialMeta), initialMeta.id)
        return initialMeta
    }

    private fun registryPrefs(appCtx: Context) =
        appCtx.getSharedPreferences(REGISTRY_PREFS, Context.MODE_PRIVATE)

    private fun snapshotPrefs(appCtx: Context, profileId: String) =
        appCtx.getSharedPreferences("$SNAPSHOT_PREFS_PREFIX$profileId", Context.MODE_PRIVATE)

    private fun readRegistryListLocked(appCtx: Context): List<ClientProfileMeta> =
        ClientProfileMeta.decodeList(registryPrefs(appCtx).getString(KEY_PROFILES_JSON, null))

    private fun writeRegistryLocked(appCtx: Context, list: List<ClientProfileMeta>, activeId: String) {
        registryPrefs(appCtx).edit()
            .putString(KEY_PROFILES_JSON, ClientProfileMeta.encodeList(list))
            .putString(KEY_ACTIVE_ID, activeId)
            .commit()
    }

    private fun saveSnapshotLocked(appCtx: Context, profileId: String, snapshot: ClientProfileSnapshot) {
        val bodyJson = ClientProfileCodec.encodeProfileBodyWithoutSecrets("", snapshot).toString()
        val secrets = snapshot.collectAllSecrets()
        val ed = snapshotPrefs(appCtx, profileId).edit()
        ed.putString(KEY_SNAPSHOT_JSON, bodyJson)
        if (secrets.isEmpty()) {
            ed.remove(KEY_SECRETS_ENC)
        } else {
            val plainSecrets = secrets.toJson().toString()
            val sealed = ClientPrefs.SecretBox.encrypt(plainSecrets)
            val stored = if (sealed != null) {
                "$PREFIX_KEYSTORE$sealed"
            } else {
                // Clean JVM/Robolectric fallback when AndroidKeyStore is unavailable.
                "$PREFIX_PLAIN_FALLBACK${Base64.getEncoder().encodeToString(plainSecrets.toByteArray(Charsets.UTF_8))}"
            }
            ed.putString(KEY_SECRETS_ENC, stored)
        }
        ed.commit()
    }

    private fun loadSnapshotLocked(appCtx: Context, profileId: String): ClientProfileSnapshot {
        val sp = snapshotPrefs(appCtx, profileId)
        val rawBody = sp.getString(KEY_SNAPSHOT_JSON, null) ?: return ClientProfileSnapshot.defaults()
        val bodyObj = runCatching { JSONObject(rawBody) }.getOrNull() ?: return ClientProfileSnapshot.defaults()
        val (baseSnap, _) = ClientProfileCodec.decodeProfileBody(bodyObj)
        val rawSecrets = sp.getString(KEY_SECRETS_ENC, null)?.trim().orEmpty()
        if (rawSecrets.isEmpty()) return baseSnap
        val plainSecrets = when {
            rawSecrets.startsWith(PREFIX_KEYSTORE) ->
                ClientPrefs.SecretBox.decrypt(rawSecrets.removePrefix(PREFIX_KEYSTORE))
            rawSecrets.startsWith(PREFIX_PLAIN_FALLBACK) ->
                runCatching {
                    String(
                        Base64.getDecoder().decode(rawSecrets.removePrefix(PREFIX_PLAIN_FALLBACK)),
                        Charsets.UTF_8
                    )
                }.getOrNull()
            else -> null
        } ?: return baseSnap
        val secObj = runCatching { JSONObject(plainSecrets) }.getOrNull() ?: return baseSnap
        return baseSnap.withSecretsMerged(ProfileSecrets.fromJson(secObj))
    }

    private fun deleteSnapshotPrefsLocked(appCtx: Context, profileId: String) {
        val prefName = "$SNAPSHOT_PREFS_PREFIX$profileId"
        runCatching { snapshotPrefs(appCtx, profileId).edit().clear().commit() }
        runCatching { appCtx.deleteSharedPreferences(prefName) }
    }

    private fun generateUniqueProfileId(existing: List<ClientProfileMeta>): String {
        val used = existing.map { it.id }.toSet()
        repeat(16) {
            val candidate = UUID.randomUUID().toString().replace("-", "").take(8)
            if (candidate !in used) return candidate
        }
        return UUID.randomUUID().toString().replace("-", "").take(12)
    }
}
