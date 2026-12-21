package ru.gsmbridge.client

import org.json.JSONArray
import org.json.JSONObject
import ru.gsmbridge.shared.SharedHelpers
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Pure testable helpers shared by ClientDb, ClientService, and MainActivity. */
object ClientLogic {

    private val otpKeywordRegex = Regex(
        """(?i)(?:код|code|otp|парол[ья]|password|pin|подтвержд\w*|verification)[^0-9]{0,20}(\d{4,8})\b"""
    )
    private val otpAfterDigitRegex = Regex(
        """(?i)\b(\d{4,8})\s*(?:—|-|:)?\s*(?:ваш\s+)?(?:код|code|otp|парол[ья]|для\s+входа|confirmation)"""
    )
    private val standaloneOtpRegex = Regex("""(?<!\d)(\d{4,6})(?!\d)""")

    /** Returns non-blank value or null; guards against org.json returning literal "null" for JSONObject.NULL. */
    fun optCleanString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key)) return null
        val v = obj.optString(key, "").trim()
        return if (v.isEmpty() || v == "null") null else v
    }

    /** Formats persistent service notification text while connected. */
    fun formatOnlineNotification(batteryPct: Int?, isCharging: Boolean, onlineLabel: String = "Онлайн"): String {
        if (batteryPct == null || batteryPct < 0) return onlineLabel
        val charge = if (isCharging) " ⚡" else ""
        return "$onlineLabel | $batteryPct%$charge"
    }

    /** True when an incoming call alert should not replace the currently active call. */
    fun shouldIgnoreReplaceActiveCall(activeCallId: String?, activeCallState: String): Boolean {
        return !activeCallId.isNullOrBlank() && activeCallState != "idle"
    }

    /** True when a non-terminal call.state event should be ignored (blank ID or belongs to a recently ended call). */
    fun shouldIgnoreStaleCallState(callId: String, isTerminal: Boolean, activeCallId: String?, endedCallIds: Set<String>): Boolean {
        if (isTerminal) return activeCallId == null
        if (callId.isBlank() || callId in endedCallIds) return true
        return activeCallId != null && callId != activeCallId
    }

    /** Returns the chronometer base timestamp excluding accumulated/active hold duration. */
    fun callChronometerBaseMs(
        connectedAtMs: Long,
        heldTotalMs: Long,
        holdStartedAtMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        if (connectedAtMs <= 0L) return 0L
        val currentHold = if (holdStartedAtMs > 0L) (nowMs - holdStartedAtMs).coerceAtLeast(0L) else 0L
        return connectedAtMs + heldTotalMs.coerceAtLeast(0L) + currentHold
    }

    /** True when a terminated call should be recorded as missed rather than rejected/ended. */
    fun isUnansweredIncoming(
        direction: String,
        connectedAtMs: Long,
        state: String,
        callId: String,
        lastRejectedCallId: String?
    ): Boolean {
        if (direction != "incoming" || connectedAtMs > 0L) return false
        return state == "missed" || (state == "ended" && callId != lastRejectedCallId)
    }

    /** True when a synced "android:*" SMS represents an optimistic "client:*" (outgoing) or "live:*" (incoming) row. */
    fun isDuplicateSyncedSms(
        existingExtId: String,
        existingDir: String,
        existingSlot: Int,
        existingAddr: String,
        existingBody: String,
        existingTs: Long,
        newExtId: String,
        newDir: String,
        newSlot: Int,
        newAddr: String,
        newBody: String,
        newTs: Long
    ): Boolean {
        if (!newExtId.startsWith("android:") || existingDir != newDir) return false
        val expectedPrefix = when (newDir) {
            "outgoing" -> "client:"
            "incoming" -> "live:"
            else -> return false
        }
        if (!existingExtId.startsWith(expectedPrefix)) return false
        if (existingSlot != newSlot) return false
        if (existingBody != newBody) return false
        if (normalizeSmsAddress(existingAddr) != normalizeSmsAddress(newAddr)) return false
        return abs(existingTs - newTs) <= 60_000L
    }

    /** Extracts a 4-8 digit OTP/2FA code from SMS body while avoiding years/amounts/phone numbers. */
    fun extractOtpCode(body: String): String? {
        if (body.isBlank()) return null
        otpKeywordRegex.find(body)?.groupValues?.getOrNull(1)?.let { return it }
        otpAfterDigitRegex.find(body)?.groupValues?.getOrNull(1)?.let { return it }
        val candidates = standaloneOtpRegex.findAll(body)
            .map { it.groupValues[1] }
            .filter { c ->
                val n = c.toIntOrNull()
                !(c.length == 4 && n != null && n in 1990..2099)
            }
            .toList()
        // Fallback only for unambiguous single short code inside a brief message
        return if (body.length <= 80 && candidates.size == 1 && !body.contains("+7")) candidates[0] else null
    }

    /** Formats a day header label for Call History (localized labels & month names). */
    fun formatDateHeader(
        tsMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        todayLabel: String = "Сегодня",
        yesterdayLabel: String = "Вчера",
        locale: Locale = Locale("ru")
    ): String {
        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val calTs = Calendar.getInstance().apply { timeInMillis = tsMs }
        val sameYear = calNow.get(Calendar.YEAR) == calTs.get(Calendar.YEAR)
        val dayDiff = if (sameYear) calNow.get(Calendar.DAY_OF_YEAR) - calTs.get(Calendar.DAY_OF_YEAR) else -1
        return when (dayDiff) {
            0 -> todayLabel
            1 -> yesterdayLabel
            else -> SimpleDateFormat(if (sameYear) "d MMMM" else "d MMMM yyyy", locale).format(Date(tsMs))
        }
    }

    const val MAX_SIM_SLOTS = 4

    /** Clamps a SIM slot index to the supported range 0..3 (SIM 1..4). */
    fun normalizeSimSlot(slot: Int): Int = slot.coerceIn(0, MAX_SIM_SLOTS - 1)

    /** Parses comma-separated active slot indices (e.g. "0,1,2") into sorted distinct valid slots. */
    fun parseSimSlots(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return listOf(0)
        val slots = raw.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 0 until MAX_SIM_SLOTS }
            .distinct()
            .sorted()
        return slots.ifEmpty { listOf(0) }
    }

    /** Returns sorted distinct valid union of active SIM slots and any historical DB slots. */
    fun mergeSimSlots(activeSlots: List<Int>, dbSlots: List<Int> = emptyList()): List<Int> {
        val merged = (activeSlots + dbSlots)
            .filter { it in 0 until MAX_SIM_SLOTS }
            .distinct()
            .sorted()
        return merged.ifEmpty { listOf(0) }
    }

    /** Keeps currentSlot if present in availableSlots, otherwise falls back to the first available slot. */
    fun resolveSelectedSim(currentSlot: Int, availableSlots: List<Int>): Int {
        return if (currentSlot in availableSlots) currentSlot else (availableSlots.firstOrNull() ?: 0)
    }

    const val LOW_BATTERY_THRESHOLD_PCT = 15

    /** True when the server battery is at or below threshold while not charging. */
    fun isLowBattery(batteryPct: Int, isCharging: Boolean, thresholdPct: Int = LOW_BATTERY_THRESHOLD_PCT): Boolean {
        return batteryPct in 0..thresholdPct && !isCharging
    }

    /** True when enough time has passed since last alert to emit another notification. */
    fun shouldEmitAlert(lastSentMs: Long, nowMs: Long, cooldownMs: Long = 30 * 60_000L): Boolean {
        return lastSentMs == 0L || (nowMs - lastSentMs) >= cooldownMs
    }

    private val phoneNoiseRegex = Regex("""[\s\u00A0\u202F()\-–—.]""")
    private val githubRepoRegex = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""")
    private val leadingSemverRegex = Regex("""^v?(\d+(?:\.\d+)*)""")
    private val expandedAssetHrefRegex = Regex("""href="(/[^"/]+/[^"/]+/releases/download/[^"]+)"""")
    private val expandedAssetShaRegex = Regex("""sha256:([0-9a-fA-F]{64})""")

    /** Converts GitHub's expanded_assets HTML fragment into the JSON array format expected by [findReleaseAsset]. */
    fun parseExpandedAssetsJson(repo: String, html: String): String {
        val matches = expandedAssetHrefRegex.findAll(html).toList()
        val arr = JSONArray()
        val prefix = "/$repo/releases/download/"
        for (i in matches.indices) {
            val href = matches[i].groupValues[1]
            if (!href.startsWith(prefix, ignoreCase = true)) continue
            val name = href.substringAfterLast('/')
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else html.length
            val chunk = html.substring(matches[i].range.last + 1, end)
            val obj = JSONObject()
                .put("name", name)
                .put("browser_download_url", "https://github.com$href")
            expandedAssetShaRegex.find(chunk)?.groupValues?.getOrNull(1)?.let { sha ->
                obj.put("digest", "sha256:${sha.lowercase(Locale.ROOT)}")
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val sha256: String?
    )

    /** Normalizes phone numbers (strips spaces, NBSP, parens, dashes, dots; keeps only leading '+' + digits). */
    fun normalizePhone(raw: String): String {
        val cleaned = raw.trim().replace(phoneNoiseRegex, "")
        val plus = cleaned.startsWith("+")
        val digits = cleaned.filter { it.isDigit() }
        return if (digits.isEmpty()) "" else (if (plus) "+$digits" else digits)
    }

    /** Normalizes dial/USSD input: strips formatting chars while keeping leading '+', digits, '*', and '#'. */
    fun normalizeDialNumber(raw: String): String {
        val cleaned = raw.trim().replace(phoneNoiseRegex, "")
        val plus = cleaned.startsWith("+")
        val body = cleaned.filter { it.isDigit() || it == '*' || it == '#' }
        return if (body.isEmpty()) "" else (if (plus && !body.startsWith("*") && !body.startsWith("#")) "+$body" else body)
    }

    /** Keeps alphanumeric SMS sender IDs (e.g. "T-Bank", "MTS") untouched while normalizing numeric phone numbers. */
    fun normalizeSmsAddress(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.any { it.isLetter() }) trimmed else normalizePhone(trimmed)
    }

    /** Normalizes "owner/repo" or "https://github.com/owner/repo" into "owner/repo". */
    fun normalizeGithubRepo(raw: String): String? {
        val s = raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .trimEnd('/')
            .removeSuffix(".git")
        return if (githubRepoRegex.matches(s)) s else null
    }

    /** Compares leading dotted version numbers (e.g. "v0.4.1" > "0.4.0-silent-relay"). */
    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val rParts = leadingSemverRegex.find(remoteTag.trim())?.groupValues?.get(1)
            ?.split('.')?.map { it.toIntOrNull() ?: 0 } ?: return false
        val cParts = leadingSemverRegex.find(currentVersion.trim())?.groupValues?.get(1)
            ?.split('.')?.map { it.toIntOrNull() ?: 0 } ?: return true
        val n = maxOf(rParts.size, cParts.size)
        for (i in 0 until n) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    /** True only when a server release asset exists AND live server version is known and older than remoteTag. */
    fun isServerUpdateAvailable(hasServerAsset: Boolean, remoteTag: String, serverVersion: String?): Boolean =
        hasServerAsset && !serverVersion.isNullOrBlank() && isNewerVersion(remoteTag, serverVersion)

    /** Finds an APK (or Magisk ZIP for server) asset in GitHub Release assets JSON matching the given filename prefix. */
    fun findReleaseAsset(
        assetsJson: String,
        prefix: String,
        allowZip: Boolean = prefix.contains("server", ignoreCase = true)
    ): ReleaseAsset? {
        val arr = runCatching { JSONArray(assetsJson) }.getOrNull() ?: return null
        val p = prefix.lowercase(Locale.ROOT)
        var zipFallback: ReleaseAsset? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val lower = name.lowercase(Locale.ROOT)
            val url = o.optString("browser_download_url").trim()
            if (!lower.startsWith(p) || url.isBlank()) continue
            val rawDigest = optCleanString(o, "digest")
            val sha = rawDigest?.removePrefix("sha256:")?.takeIf { it.length == 64 }
            if (lower.endsWith(".apk")) {
                return ReleaseAsset(name, url, sha)
            }
            if (allowZip && lower.endsWith(".zip") && zipFallback == null) {
                zipFallback = ReleaseAsset(name, url, sha)
            }
        }
        return zipFallback
    }

    private val anySchemePrefixRegex = Regex("""^(?:ws|wss|http|https)://""", RegexOption.IGNORE_CASE)

    /** Maps P2P WS host:port (e.g. 100.64.1.2:8765 or [fd7a::1]:8765) to OTA HTTP URL on port+1 (8766). */
    fun buildBridgeUpdateUrl(p2pAddr: String): String? {
        val clean = p2pAddr.trim().replaceFirst(anySchemePrefixRegex, "").trimEnd('/')
        if (clean.isBlank()) return null
        val (host, wsPort) = when {
            clean.startsWith("[") -> {
                val close = clean.indexOf(']')
                if (close < 0) return null
                val h = clean.substring(0, close + 1)
                val rest = clean.substring(close + 1)
                val p = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: 8765 else 8765
                h to p
            }
            clean.count { it == ':' } > 1 -> "[$clean]" to 8765
            else -> {
                val colon = clean.lastIndexOf(':')
                val h = if (colon > 0) clean.substring(0, colon) else clean
                val p = if (colon > 0) clean.substring(colon + 1).toIntOrNull() ?: 8765 else 8765
                h to p
            }
        }
        if (host.isBlank()) return null
        return "http://$host:${wsPort + 1}/update"
    }

    /** Normalizes phone numbers (last 10 digits) or alpha sender IDs for matching/cancelling notifications. */
    fun notificationKey(addressOrNumber: String): String {
        val digits = addressOrNumber.filter { it.isDigit() }
        return if (digits.length >= 7) digits.takeLast(10) else addressOrNumber.trim().lowercase(Locale.ROOT)
    }

    /** Fixed 5-second reconnect delay so connection recovers quickly without toggling the switch. */
    fun backoffDelayMs(): Long = 5_000L

    /**
     * Builds WebSocket URL for P2P Tailscale or VPS mode without embedding bearer tokens in the query string.
     * VPS mode upgrades http/ws to wss except for loopback testing.
     */
    fun buildWsUrl(mode: String, addrOrUrl: String): String {
        val trimmed = addrOrUrl.trim().trimEnd('/')
        return if (mode == "vps" || mode == "cf") {
            SharedHelpers.buildRelayWsUrl(trimmed, "/ws/bridge/web")
        } else {
            val base = when {
                trimmed.startsWith("ws://", ignoreCase = true) || trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
                trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) ->
                    "ws://${trimmed.replaceFirst(anySchemePrefixRegex, "")}"
                else -> "ws://$trimmed"
            }
            "$base/"
        }
    }
}
