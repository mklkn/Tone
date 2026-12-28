package ru.gsmbridge.shared

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

enum class TurnRole { ACTIVE, STANDBY, BACKUP, DISABLED }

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
    val isBuiltInCf: Boolean = false,
    val monthlyLimitGb: Double = 0.0,
    val resetDayOfMonth: Int = 0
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
        if (!isBuiltInCf && monthlyLimitGb > 0.0 && monthlyLimitGb.isFinite()) put("monthly_limit_gb", monthlyLimitGb)
        if (!isBuiltInCf && resetDayOfMonth in 1..31) put("reset_day_of_month", resetDayOfMonth)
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
            val rawLimit = if (builtIn) 0.0 else o.optDouble("monthly_limit_gb", 0.0)
            val safeLimit = if (rawLimit.isFinite() && rawLimit > 0.0) rawLimit.coerceIn(0.0, 100_000.0) else 0.0
            return TurnProfile(
                id = if (builtIn) BUILT_IN_CF_ID else id,
                name = o.optString("name").trim(),
                url = url,
                user = if (builtIn) "" else o.optString("user").trim(),
                pass = if (builtIn) "" else o.optString("pass").trim(),
                isBuiltInCf = builtIn,
                monthlyLimitGb = safeLimit,
                resetDayOfMonth = if (builtIn) 0 else o.optInt("reset_day_of_month", 0).coerceIn(0, 31)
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

        /**
         * Ranks enabled TURN profiles for TURN Auto-Priority while keeping disabled profiles in their slots.
         * Tier 0: reachable (`probe?.ok != false`) and not quota-exhausted (`id !in exhaustedIds`), ordered by RTT.
         * Tier 1: quota-exhausted (`>=100%`) but still reachable.
         * Tier 2: failed probe (`probe?.ok == false`).
         * Applies [hysteresisMs] (default 20 ms) so the current #1 healthy TURN does not flap on small RTT jitter.
         */
        fun rankForAutoPriority(
            resolved: List<ResolvedTurnProfile>,
            probes: Map<String, TurnProbeResult>,
            exhaustedIds: Set<String> = emptySet(),
            hysteresisMs: Long = 20L
        ): List<String> {
            if (resolved.size <= 1) return resolved.map { it.profile.id }
            val enabledIndices = resolved.indices.filter { resolved[it].enabled }
            if (enabledIndices.size <= 1) return resolved.map { it.profile.id }

            fun tierOf(id: String): Int {
                val probe = probes[id]
                return when {
                    probe != null && !probe.ok -> 2
                    id in exhaustedIds -> 1
                    else -> 0
                }
            }

            fun rttOf(id: String): Long {
                val probe = probes[id]
                return if (probe != null && probe.ok && probe.rttMs >= 0L) probe.rttMs else Long.MAX_VALUE
            }

            val currentFirst = resolved[enabledIndices.first()]
            val sortedEnabled = enabledIndices
                .map { resolved[it] }
                .sortedWith(
                    compareBy<ResolvedTurnProfile> { tierOf(it.profile.id) }
                        .thenBy { rttOf(it.profile.id) }
                        .thenBy { it.priority }
                )

            val best = sortedEnabled.first()
            val keepCurrentFirst = best.profile.id != currentFirst.profile.id &&
                tierOf(currentFirst.profile.id) == 0 &&
                tierOf(best.profile.id) == 0 &&
                rttOf(currentFirst.profile.id) != Long.MAX_VALUE &&
                rttOf(best.profile.id) != Long.MAX_VALUE &&
                (rttOf(currentFirst.profile.id) - rttOf(best.profile.id)) < hysteresisMs.coerceAtLeast(0L)

            val finalEnabled = if (keepCurrentFirst) {
                listOf(currentFirst) + sortedEnabled.filter { it.profile.id != currentFirst.profile.id }
            } else {
                sortedEnabled
            }

            val rebuilt = resolved.toMutableList()
            for (i in enabledIndices.indices) {
                rebuilt[enabledIndices[i]] = finalEnabled[i]
            }
            return rebuilt.map { it.profile.id }
        }

        fun toggleDisabled(currentDisabled: Set<String>, profileId: String, enabled: Boolean): Set<String> {
            val next = currentDisabled.toMutableSet()
            if (enabled) next.remove(profileId) else next.add(profileId)
            return next
        }

        /** Computes the display role (ACTIVE / STANDBY / BACKUP / DISABLED) matching [selectEnabledBatch]. */
        fun roleForResolved(
            resolved: List<ResolvedTurnProfile>,
            profileId: String,
            batchSize: Int = 2
        ): TurnRole {
            val enabledIds = resolved.filter { it.enabled }.map { it.profile.id }
            val rank = enabledIds.indexOf(profileId)
            if (rank < 0) return TurnRole.DISABLED
            val safeBatch = batchSize.coerceAtLeast(1)
            return when {
                rank == 0 -> TurnRole.ACTIVE
                rank < safeBatch -> TurnRole.STANDBY
                else -> TurnRole.BACKUP
            }
        }

        fun todayDayOfMonth(nowMs: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): Int =
            Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }.get(Calendar.DAY_OF_MONTH)

        fun effectiveResetDay(resetDayOfMonth: Int, fallbackDay: Int = 1): Int =
            if (resetDayOfMonth in 1..31) resetDayOfMonth else fallbackDay.coerceIn(1, 31)

        /** Parses decimal GB limit accepting both "." and "," (e.g. "0,5" or "0.5"). Blank returns 0.0; invalid returns null. */
        fun parseLimitGb(raw: String?): Double? {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return 0.0
            val parsed = clean.replace(',', '.').toDoubleOrNull() ?: return null
            if (!parsed.isFinite() || parsed < 0.0 || parsed > 100_000.0) return null
            return parsed
        }

        fun formatLimitGb(gb: Double): String {
            if (!gb.isFinite() || gb <= 0.0) return ""
            val rounded = kotlin.math.round(gb * 1000.0) / 1000.0
            val raw = String.format(Locale.US, "%.3f", rounded)
            return raw.trimEnd('0').trimEnd('.')
        }

        /**
         * Returns the active monthly billing-cycle key (`YYYY-MM-DD`) anchored to [resetDayOfMonth].
         * Short months clamp the day (e.g. day 31 resets on Feb 28/29, Apr 30), guaranteeing an exact
         * monthly rollover without drift.
         */
        fun currentCycleKey(
            nowMs: Long,
            resetDayOfMonth: Int,
            timeZone: TimeZone = TimeZone.getDefault()
        ): String {
            val day = effectiveResetDay(resetDayOfMonth)
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
            val maxThisMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val clampedThisMonth = day.coerceAtMost(maxThisMonth)
            val today = cal.get(Calendar.DAY_OF_MONTH)
            val startCal = Calendar.getInstance(timeZone).apply {
                clear()
                set(Calendar.YEAR, cal.get(Calendar.YEAR))
                set(Calendar.MONTH, cal.get(Calendar.MONTH))
                if (today >= clampedThisMonth) {
                    set(Calendar.DAY_OF_MONTH, clampedThisMonth)
                } else {
                    set(Calendar.DAY_OF_MONTH, 1)
                    add(Calendar.MONTH, -1)
                    val prevMax = getActualMaximum(Calendar.DAY_OF_MONTH)
                    set(Calendar.DAY_OF_MONTH, day.coerceAtMost(prevMax))
                }
            }
            return String.format(
                Locale.US,
                "%04d-%02d-%02d",
                startCal.get(Calendar.YEAR),
                startCal.get(Calendar.MONTH) + 1,
                startCal.get(Calendar.DAY_OF_MONTH)
            )
        }

        /** Returns local midnight epoch millis of the next monthly reset date for [resetDayOfMonth]. */
        fun nextResetDateMs(
            nowMs: Long,
            resetDayOfMonth: Int,
            timeZone: TimeZone = TimeZone.getDefault()
        ): Long {
            val day = effectiveResetDay(resetDayOfMonth)
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
            val maxThisMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val clampedThisMonth = day.coerceAtMost(maxThisMonth)
            val today = cal.get(Calendar.DAY_OF_MONTH)
            val nextCal = Calendar.getInstance(timeZone).apply {
                clear()
                set(Calendar.YEAR, cal.get(Calendar.YEAR))
                set(Calendar.MONTH, cal.get(Calendar.MONTH))
                if (today < clampedThisMonth) {
                    set(Calendar.DAY_OF_MONTH, clampedThisMonth)
                } else {
                    set(Calendar.DAY_OF_MONTH, 1)
                    add(Calendar.MONTH, 1)
                    val nextMax = getActualMaximum(Calendar.DAY_OF_MONTH)
                    set(Calendar.DAY_OF_MONTH, day.coerceAtMost(nextMax))
                }
            }
            return nextCal.timeInMillis
        }

        /**
         * Matches a WebRTC `local-candidate` relay [relayUrl] (e.g. `turns:turn.cloudflare.com:443?transport=tcp`)
         * back to the corresponding [TurnProfile] in [candidates] so calls can show the server name and meter bytes.
         */
        fun matchRelayUrl(relayUrl: String?, candidates: List<TurnProfile>): TurnProfile? {
            val clean = relayUrl?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val host = extractHost(clean) ?: return null
            if (host.equals("cloudflare.com", ignoreCase = true) || host.endsWith(".cloudflare.com", ignoreCase = true)) {
                candidates.firstOrNull { it.isBuiltInCf }?.let { return it }
            }
            val port = extractPort(clean)
            if (port != null) {
                candidates.firstOrNull { !it.isBuiltInCf && extractHost(it.url).equals(host, ignoreCase = true) && extractPort(it.url) == port }
                    ?.let { return it }
            }
            return candidates.firstOrNull { !it.isBuiltInCf && extractHost(it.url).equals(host, ignoreCase = true) }
        }

        internal fun extractHost(rawUrl: String): String? {
            val clean = rawUrl.trim()
            if (clean.isEmpty()) return null
            val normalized = clean.replaceFirst(Regex("^(turns?|stuns?):", RegexOption.IGNORE_CASE), "https://")
            val uri = runCatching { URI(normalized) }.getOrNull()
            return uri?.host?.trim()?.takeIf { it.isNotEmpty() }
        }

        internal fun extractPort(rawUrl: String): Int? {
            val clean = rawUrl.trim()
            if (clean.isEmpty()) return null
            val normalized = clean.replaceFirst(Regex("^(turns?|stuns?):", RegexOption.IGNORE_CASE), "https://")
            val uri = runCatching { URI(normalized) }.getOrNull()
            return uri?.port?.takeIf { it in 1..65535 }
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
