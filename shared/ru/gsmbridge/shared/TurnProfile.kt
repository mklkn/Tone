package ru.gsmbridge.shared

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Reusable TURN server profile shared across Cloudflare and Tone Relay channels.
 * Each channel independently controls enabled state (`disabledTurnIds`) and priority (`turnOrder`).
 */
data class TurnProfile(
    val id: String,
    val name: String = "",
    val url: String = "",
    val user: String = "",
    val pass: String = "",
    val isBuiltInCf: Boolean = false
) {
    fun displayTitle(builtInTitle: String = BUILT_IN_CF_DEFAULT_NAME): String = when {
        isBuiltInCf -> name.ifBlank { builtInTitle }
        name.isNotBlank() -> name
        else -> hostSummary(url).ifBlank { "TURN" }
    }

    fun isValidCustom(): Boolean =
        !isBuiltInCf && SharedHelpers.sanitizeTurnUrl(url) != null

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        if (name.isNotBlank()) put("name", name)
        if (url.isNotBlank()) put("url", url)
        if (user.isNotBlank()) put("user", user)
        if (pass.isNotBlank()) put("pass", pass)
        if (isBuiltInCf) put("built_in_cf", true)
    }

    companion object {
        const val BUILT_IN_CF_ID = "cf_builtin"
        const val BUILT_IN_CF_DEFAULT_NAME = "Cloudflare Realtime"

        fun builtInCf(name: String = BUILT_IN_CF_DEFAULT_NAME): TurnProfile = TurnProfile(
            id = BUILT_IN_CF_ID,
            name = name,
            isBuiltInCf = true
        )

        fun hostSummary(rawUrl: String): String {
            val clean = rawUrl.trim()
            if (clean.isEmpty()) return ""
            val normalized = clean
                .replaceFirst(Regex("^turns?:", RegexOption.IGNORE_CASE), "https://")
            val uri = runCatching { URI(normalized) }.getOrNull()
            val host = uri?.host?.takeIf { it.isNotBlank() }
            if (host != null) {
                val port = if (uri.port in 1..65535) ":${uri.port}" else ""
                val scheme = clean.substringBefore(':', "turn").lowercase(Locale.ROOT)
                return "$scheme:$host$port"
            }
            return clean.substringBefore('?').take(48)
        }

        fun fromJson(o: JSONObject): TurnProfile? {
            val id = o.optString("id").trim()
            if (id.isBlank()) return null
            val builtIn = o.optBoolean("built_in_cf", false) || id == BUILT_IN_CF_ID
            val url = if (builtIn) "" else o.optString("url").trim()
            if (!builtIn && SharedHelpers.sanitizeTurnUrl(url) == null) return null
            return TurnProfile(
                id = if (builtIn) BUILT_IN_CF_ID else id,
                name = o.optString("name").trim(),
                url = url,
                user = if (builtIn) "" else o.optString("user").trim(),
                pass = if (builtIn) "" else o.optString("pass").trim(),
                isBuiltInCf = builtIn
            )
        }

        fun encodeList(profiles: List<TurnProfile>): String {
            val arr = JSONArray()
            val seen = LinkedHashSet<String>()
            for (p in profiles) {
                if (p.isBuiltInCf || !p.isValidCustom()) continue
                if (seen.add(p.id)) arr.put(p.toJson())
            }
            return arr.toString()
        }

        fun decodeList(raw: String?): List<TurnProfile> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = mutableListOf<TurnProfile>()
            val seen = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val parsed = fromJson(obj) ?: continue
                if (parsed.isBuiltInCf) continue
                if (seen.add(parsed.id)) out.add(parsed)
            }
            return out
        }

        /**
         * Resolves the ordered list of TURN profiles visible inside a specific channel (`cf` or `mqtt`),
         * combining the shared custom library and optional built-in Cloudflare Realtime TURN.
         * Newly added profiles not yet listed in [turnOrder] append automatically as enabled backups.
         */
        fun resolveForChannel(
            customLibrary: List<TurnProfile>,
            turnOrder: List<String>,
            disabledTurnIds: Set<String>,
            cfBuiltInAvailable: Boolean,
            builtInName: String = BUILT_IN_CF_DEFAULT_NAME
        ): List<ResolvedTurnProfile> {
            val pool = LinkedHashMap<String, TurnProfile>()
            if (cfBuiltInAvailable) {
                pool[BUILT_IN_CF_ID] = builtInCf(builtInName)
            }
            for (p in customLibrary) {
                if (!p.isBuiltInCf && p.isValidCustom() && p.id !in pool) {
                    pool[p.id] = p
                }
            }
            val ordered = mutableListOf<TurnProfile>()
            val placed = HashSet<String>()
            for (id in turnOrder) {
                val p = pool[id] ?: continue
                if (placed.add(id)) ordered.add(p)
            }
            for ((id, p) in pool) {
                if (placed.add(id)) ordered.add(p)
            }
            return ordered.mapIndexed { idx, p ->
                ResolvedTurnProfile(
                    profile = p,
                    enabled = p.id !in disabledTurnIds,
                    priority = idx
                )
            }
        }

        fun resolveForChannel(
            customLibrary: List<TurnProfile>,
            channelProfile: TransportProfile?,
            cfBuiltInAvailable: Boolean,
            builtInName: String = BUILT_IN_CF_DEFAULT_NAME
        ): List<ResolvedTurnProfile> = resolveForChannel(
            customLibrary = customLibrary,
            turnOrder = channelProfile?.turnOrder.orEmpty(),
            disabledTurnIds = channelProfile?.disabledTurnIds.orEmpty(),
            cfBuiltInAvailable = cfBuiltInAvailable,
            builtInName = builtInName
        )

        /**
         * Returns the [batchIndex]-th slice of enabled TURN profiles (default batchSize=2 for Option B
         * parallel Top-2 instant fallback, escalating to #3+ on batchIndex=1, etc.).
         */
        fun selectEnabledBatch(
            resolved: List<ResolvedTurnProfile>,
            batchIndex: Int = 0,
            batchSize: Int = 2
        ): List<TurnProfile> {
            val enabled = resolved.filter { it.enabled }.map { it.profile }
            val safeSize = batchSize.coerceAtLeast(1)
            val start = batchIndex.coerceAtLeast(0) * safeSize
            if (start >= enabled.size) return emptyList()
            return enabled.subList(start, (start + safeSize).coerceAtMost(enabled.size))
        }

        fun toggleDisabled(currentDisabled: Set<String>, profileId: String, enabled: Boolean): Set<String> {
            val next = currentDisabled.toMutableSet()
            if (enabled) next.remove(profileId) else next.add(profileId)
            return next
        }

        /** Migrates a legacy single-TURN triple into the shared library without creating duplicates. */
        fun migrateLegacyTurn(
            existingLibrary: List<TurnProfile>,
            legacyUrl: String,
            legacyUser: String,
            legacyPass: String,
            defaultName: String = "TURN"
        ): List<TurnProfile> {
            val cleanUrl = SharedHelpers.sanitizeTurnUrl(legacyUrl) ?: return existingLibrary
            val cleanUser = legacyUser.trim()
            val cleanPass = legacyPass.trim()
            val dup = existingLibrary.any {
                it.url.equals(cleanUrl, ignoreCase = true) && it.user == cleanUser
            }
            if (dup) return existingLibrary
            val id = "turn_${Integer.toHexString(("$cleanUrl|$cleanUser").hashCode())}"
            val label = defaultName.ifBlank { hostSummary(cleanUrl).ifBlank { "TURN" } }
            return existingLibrary + TurnProfile(
                id = id,
                name = label,
                url = cleanUrl,
                user = cleanUser,
                pass = cleanPass,
                isBuiltInCf = false
            )
        }
    }
}

data class ResolvedTurnProfile(
    val profile: TurnProfile,
    val enabled: Boolean,
    val priority: Int
)
