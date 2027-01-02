package ru.gsmbridge.client

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import ru.gsmbridge.shared.SharedHelpers
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Pure testable helpers shared by ClientDb, ClientService, and MainActivity. */
object ClientLogic {

    private val otpKeywordAnchorRegex = Regex(
        """(?iu)(?<!\p{L})(?:код|code|otp|парол[ья]|password|pin(?:code|код)?|подтвержд\p{L}*|verification)(?!\p{L})"""
    )
    private val otpTokenRegex = Regex("""(?<!\d)(\d{3,4}[-\s]\d{3,4}|\d{4,8})(?!\d)""")
    private val otpAfterDigitRegex = Regex(
        """(?iu)(?<!\d)(\d{3,4}[-\s]\d{3,4}|\d{4,8})(?!\d)\s*(?:—|-|:)?\s*(?:ваш\s+)?(?:код|code|otp|парол[ья]|для\s+входа|confirmation)(?!\p{L})"""
    )
    private val standaloneOtpRegex = Regex("""(?<!\d)(\d{4,6})(?!\d)""")
    private val phoneNumberRegex = Regex("""(?<!\d)(?:\+\d{1,3}[\s\-()]*)?(?:\d{1,4}[\s\-()]+){2,}\d{2,4}(?!\d)""")
    private val cardMaskPrefixRegex = Regex("""(?iu)(?:[*•·]\s*|(?:карт\p{L}*|card|сч[её]т\p{L}*)\s*[*•·#-]?\s*)$""")
    private val currencyPrefixRegex = Regex("""(?iu)(?:[$€£₽¥₸₴]\s*|(?:^|[^\p{L}])(?:usd|eur|rub|rur|gbp|kzt|byn|uah)\s+)$""")
    private val decimalSuffixRegex = Regex("""^[.,]\d{1,2}(?!\d)""")
    private val currencySuffixRegex = Regex("""(?iu)^\s*(?:[$€£₽¥₸₴]|(?:р\.?|руб(?:\.|\p{L}*)?|rub|rur|usd|eur|gbp|kzt|byn|uah)(?!\p{L}))""")

    /** Returns non-blank value or null; guards against org.json returning literal "null" for JSONObject.NULL. */
    fun optCleanString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key)) return null
        val v = obj.optString(key, "").trim()
        return if (v.isEmpty() || v == "null") null else v
    }

    /** Formats battery badge for header and service notification (♻️ when charge limit pauses/discharges, ⚡ when actively charging). */
    fun formatBatteryBadge(
        batteryPct: Int,
        isCharging: Boolean,
        chargeLimitActive: Boolean = false,
        chargePaused: Boolean = false
    ): String {
        val icon = when {
            chargeLimitActive && chargePaused -> " ♻️"
            isCharging -> " ⚡"
            else -> ""
        }
        return "$batteryPct%$icon"
    }

    /** Formats persistent service notification text while connected (e.g. "🟢 Tailscale | 66% ⚡ | Wi-Fi"). */
    fun formatOnlineNotification(
        batteryPct: Int?,
        isCharging: Boolean,
        onlineLabel: String = "🟢",
        chargeLimitActive: Boolean = false,
        chargePaused: Boolean = false,
        channelName: String = "",
        netType: String = ""
    ): String {
        val details = mutableListOf<String>()
        if (channelName.isNotBlank()) details.add(channelName.trim())
        if (batteryPct != null && batteryPct >= 0) {
            details.add(formatBatteryBadge(batteryPct, isCharging, chargeLimitActive, chargePaused))
        }
        if (netType.isNotBlank()) details.add(netType.trim())
        if (details.isEmpty()) return onlineLabel
        val isEmojiPrefix = onlineLabel.isNotBlank() && onlineLabel.none { it.isLetterOrDigit() }
        val sep = if (isEmojiPrefix) " " else " | "
        return "$onlineLabel$sep${details.joinToString(" | ")}"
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

    private fun isInsidePhoneNumber(body: String, start: Int, endExclusive: Int): Boolean {
        for (pm in phoneNumberRegex.findAll(body)) {
            val digits = pm.value.count { it.isDigit() }
            if (digits >= 7 && start >= pm.range.first && endExclusive <= pm.range.last + 1) {
                return true
            }
        }
        return false
    }

    private fun isCardMaskOrMoney(body: String, start: Int, endExclusive: Int): Boolean {
        val prefix = body.substring(0, start)
        val suffix = body.substring(endExclusive)
        if (prefix.endsWith("+")) return true
        if (prefix.length >= 2 && (prefix.last() == '.' || prefix.last() == ',') && prefix[prefix.length - 2].isDigit()) return true
        if (cardMaskPrefixRegex.containsMatchIn(prefix)) return true
        if (currencyPrefixRegex.containsMatchIn(prefix)) return true
        if (decimalSuffixRegex.containsMatchIn(suffix)) return true
        if (currencySuffixRegex.containsMatchIn(suffix)) return true
        if (isInsidePhoneNumber(body, start, endExclusive)) return true
        return false
    }

    /** Extracts a 4-8 digit OTP/2FA code from SMS body while avoiding years/card masks/amounts/phone numbers. */
    fun extractOtpCode(body: String): String? {
        if (body.isBlank()) return null
        for (kw in otpKeywordAnchorRegex.findAll(body)) {
            val winStart = kw.range.last + 1
            val winEnd = minOf(body.length, winStart + 48)
            val window = body.substring(winStart, winEnd)
            for (tm in otpTokenRegex.findAll(window)) {
                val absStart = winStart + tm.range.first
                val absEnd = winStart + tm.range.last + 1
                if (!isCardMaskOrMoney(body, absStart, absEnd)) {
                    val normalized = tm.groupValues[1].filter { it.isDigit() }
                    if (normalized.length in 4..8) return normalized
                }
            }
        }
        for (m in otpAfterDigitRegex.findAll(body)) {
            val g = m.groups[1] ?: continue
            if (!isCardMaskOrMoney(body, g.range.first, g.range.last + 1)) {
                val normalized = g.value.filter { it.isDigit() }
                if (normalized.length in 4..8) return normalized
            }
        }
        val rawStandalone = standaloneOtpRegex.findAll(body).toList()
        val hasMoneyOrCard = rawStandalone.any { isCardMaskOrMoney(body, it.range.first, it.range.last + 1) }
        val candidates = rawStandalone.filter { m ->
            val c = m.groupValues[1]
            val n = c.toIntOrNull()
            !(c.length == 4 && n != null && n in 1990..2099) &&
                !isCardMaskOrMoney(body, m.range.first, m.range.last + 1)
        }
        // Fallback only for unambiguous single short code inside a brief message without phone numbers, cards, or amounts
        if (body.length <= 80 && !hasMoneyOrCard && candidates.size == 1 && !body.contains("+7") &&
            phoneNumberRegex.findAll(body).none { it.value.count(Char::isDigit) >= 7 }
        ) {
            return candidates[0].groupValues[1]
        }
        return null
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
        if (sameYear && calNow.get(Calendar.DAY_OF_YEAR) == calTs.get(Calendar.DAY_OF_YEAR)) {
            return todayLabel
        }
        val calYesterday = (calNow.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (calYesterday.get(Calendar.YEAR) == calTs.get(Calendar.YEAR) &&
            calYesterday.get(Calendar.DAY_OF_YEAR) == calTs.get(Calendar.DAY_OF_YEAR)
        ) {
            return yesterdayLabel
        }
        return SimpleDateFormat(if (sameYear) "d MMMM" else "d MMMM yyyy", locale).format(Date(tsMs))
    }

    /** Formats time-of-day (HH:mm) for Call History rows where the day header already states the date. */
    fun formatCallTime(tsMs: Long, locale: Locale = Locale.getDefault()): String {
        return SimpleDateFormat("HH:mm", locale).format(Date(tsMs))
    }

    /**
     * Formats smart relative timestamps for the SMS thread list:
     * today -> "16:50", yesterday -> "Вчера" / "Yesterday",
     * same year -> "25 дек" / "Dec 25", previous years -> "25.12.25".
     */
    fun formatSmsThreadTime(
        tsMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        yesterdayLabel: String = "Вчера",
        locale: Locale = Locale("ru")
    ): String {
        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val calTs = Calendar.getInstance().apply { timeInMillis = tsMs }
        val sameYear = calNow.get(Calendar.YEAR) == calTs.get(Calendar.YEAR)
        if (sameYear && calNow.get(Calendar.DAY_OF_YEAR) == calTs.get(Calendar.DAY_OF_YEAR)) {
            return SimpleDateFormat("HH:mm", locale).format(Date(tsMs))
        }
        val calYesterday = (calNow.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (calYesterday.get(Calendar.YEAR) == calTs.get(Calendar.YEAR) &&
            calYesterday.get(Calendar.DAY_OF_YEAR) == calTs.get(Calendar.DAY_OF_YEAR)
        ) {
            return yesterdayLabel
        }
        if (sameYear) {
            val pattern = if (locale.language.equals("en", ignoreCase = true)) "MMM d" else "d MMM"
            return SimpleDateFormat(pattern, locale).format(Date(tsMs)).trimEnd('.')
        }
        return SimpleDateFormat("dd.MM.yy", locale).format(Date(tsMs))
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

    private val phoneNoiseRegex = Regex("""[\s\u00A0\u202F\p{Cf}()\-–—.]""")
    private val whitespaceRegex = Regex("""\s+""")

    /** Strips spaces, tabs, and newlines (\r/\n) so pasted tokens never corrupt HTTP headers or MQTT topics. */
    fun sanitizeToken(raw: String): String = raw.replace(whitespaceRegex, "")

    /** Pure check for Tailscale CGNAT IPv4 (100.64.0.0/10) or IPv6 (fd7a:115c:a1e0::/48) addresses. */
    fun isTailscaleAddress(addr: InetAddress): Boolean {
        val bytes = addr.address
        return when (bytes.size) {
            4 -> (bytes[0].toInt() and 0xFF) == 100 && (bytes[1].toInt() and 0xFF) in 64..127
            16 -> (bytes[0].toInt() and 0xFF) == 0xFD &&
                (bytes[1].toInt() and 0xFF) == 0x7A &&
                (bytes[2].toInt() and 0xFF) == 0x11 &&
                (bytes[3].toInt() and 0xFF) == 0x5C &&
                (bytes[4].toInt() and 0xFF) == 0xA1 &&
                (bytes[5].toInt() and 0xFF) == 0xE0
            else -> false
        }
    }

    /** Checks active VPN networks via ConnectivityManager for a Tailscale IP (never defaults to true on error). */
    @Suppress("DEPRECATION")
    fun hasLocalTailscaleInterface(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        for (network in cm.allNetworks.orEmpty()) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(network) ?: continue
            if (lp.linkAddresses.any { isTailscaleAddress(it.address) }) return@runCatching true
        }
        false
    }.getOrDefault(false)

    /** Resolves (playSound, doVibrate) for incoming call ringing respecting user toggles, ringer mode, and DND. */
    fun shouldRingAndVibrate(
        soundEnabled: Boolean,
        vibrateEnabled: Boolean,
        ringerMode: Int,
        dndSilenced: Boolean
    ): Pair<Boolean, Boolean> {
        if (dndSilenced || ringerMode == AudioManager.RINGER_MODE_SILENT) return false to false
        val playSound = soundEnabled && ringerMode == AudioManager.RINGER_MODE_NORMAL
        return playSound to vibrateEnabled
    }
    private val bidiFormatRegex = Regex("""\p{Cf}""")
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

    private val ussdCodeRegex = Regex("""^[#*][0-9*#+]+#$""")

    /** Formats uptime in seconds concisely (e.g. "2д 4ч", "35м", "2d 4h", "35m"). */
    fun formatUptime(totalSec: Long, isRussian: Boolean): String {
        val sec = totalSec.coerceAtLeast(0L)
        val days = sec / 86_400L
        val hours = (sec % 86_400L) / 3_600L
        val mins = (sec % 3_600L) / 60L
        return if (isRussian) {
            when {
                days > 0L -> "${days}д ${hours}ч"
                hours > 0L -> "${hours}ч ${mins}м"
                else -> "${mins}м"
            }
        } else {
            when {
                days > 0L -> "${days}d ${hours}h"
                hours > 0L -> "${hours}h ${mins}m"
                else -> "${mins}m"
            }
        }
    }

    /** Shows "Restart Tailscale" button only when Tailscale P2P is active or configured (kept visible on Tone Relay backup). */
    fun shouldShowTailscaleRestart(
        activeMode: String,
        redmiAddr: String,
        profiles: List<ru.gsmbridge.shared.TransportProfile>
    ): Boolean {
        if (activeMode == "p2p") return true
        if (profiles.any { it.enabled && it.type == "p2p" && it.isValidForClient() }) return true
        return profiles.isEmpty() && redmiAddr.isNotBlank()
    }

    /** Pre-connect audio timeout: gives Tailscale/ICE enough room and leaves full headroom for Option B relay auto-retry. */
    fun preConnectTimeoutMs(mode: String): Long =
        if (mode == "p2p") 10_000L else 15_000L

    /** Returns true when a server service restart has completed (observed disconnect or service_uptime_sec drop). */
    fun isServiceRestartObserved(
        prevServiceUptimeSec: Long,
        newServiceUptimeSec: Long,
        sawDisconnect: Boolean
    ): Boolean {
        if (sawDisconnect) return true
        return prevServiceUptimeSec > 5L && newServiceUptimeSec in 0 until prevServiceUptimeSec
    }

    /** True for standard GSM USSD / MMI codes like *100#, #100#, *#21#, *100*1#. */
    fun isUssdCode(raw: String): Boolean {
        val clean = normalizeDialNumber(raw)
        return clean.length >= 3 && ussdCodeRegex.matches(clean)
    }

    /** True when [raw] represents a dialable phone number or USSD/MMI code (not an alphanumeric SMS sender). */
    fun isDialablePhone(raw: String): Boolean {
        if (raw.isBlank() || raw.any { it.isLetter() }) return false
        return normalizeDialNumber(raw).any { it.isDigit() }
    }

    /** Normalizes dial/USSD input: strips formatting chars while keeping digits, '*', '#', and '+' at start or after '*'/'#'. */
    fun normalizeDialNumber(raw: String): String {
        val cleaned = raw.trim().replace(phoneNoiseRegex, "")
        val out = StringBuilder(cleaned.length)
        for (ch in cleaned) {
            when {
                ch.isDigit() -> out.append(ch)
                ch == '*' || ch == '#' -> {
                    if (out.length == 1 && out[0] == '+') out.setLength(0)
                    out.append(ch)
                }
                ch == '+' -> {
                    val prev = out.lastOrNull()
                    if (out.isEmpty() || prev == '*' || prev == '#') out.append(ch)
                }
            }
        }
        val res = out.toString()
        return if (res == "+") "" else res
    }

    /** Keeps alphanumeric SMS sender IDs (e.g. "T-Bank", "MTS") untouched while normalizing numeric phone numbers. */
    fun normalizeSmsAddress(raw: String): String {
        val trimmed = raw.replace(bidiFormatRegex, "").trim()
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

    private val officialReleasePrefixRegex = Regex(
        """^https://github\.com/mklkn/(?:tone-remote-sim|tone)/releases/download/""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Picks the GitHub Releases asset prefix accepted by the connected server version:
     * servers <= 1.1.3 only allowlist `/mklkn/tone/releases/download/` (which GitHub 302-redirects to
     * `mklkn/tone-remote-sim`), while servers >= 1.1.4 accept the canonical `mklkn/tone-remote-sim` prefix.
     */
    fun normalizeServerGithubOtaUrl(url: String, serverVersion: String?): String {
        val targetPrefix = if (serverVersion.isNullOrBlank() || isNewerVersion("1.1.4", serverVersion)) {
            "https://github.com/mklkn/tone/releases/download/"
        } else {
            "https://github.com/mklkn/tone-remote-sim/releases/download/"
        }
        return url.replaceFirst(officialReleasePrefixRegex, targetPrefix)
    }

    private val sha256DigestRegex = Regex("""^sha256:([0-9a-fA-F]{64})$""", RegexOption.IGNORE_CASE)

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
            val sha = rawDigest?.let { sha256DigestRegex.matchEntire(it)?.groupValues?.get(1)?.lowercase(Locale.ROOT) }
            if (lower.endsWith(".apk")) {
                return ReleaseAsset(name, url, sha)
            }
            if (allowZip && lower.endsWith(".zip") && zipFallback == null) {
                zipFallback = ReleaseAsset(name, url, sha)
            }
        }
        return zipFallback
    }

    /** Maps P2P WS host:port (e.g. 100.64.1.2:8765 or [fd7a::1]:8765) to OTA HTTP URL on port+1 (8766). */
    fun buildBridgeUpdateUrl(p2pAddr: String): String? {
        val (host, wsPort) = SharedHelpers.normalizeP2pHostPort(p2pAddr, defaultPort = 8765) ?: return null
        val otaPort = (wsPort + 1).coerceAtMost(65535)
        return "http://$host:$otaPort/update"
    }

    /** Normalizes phone numbers (last 10 digits) or alpha sender IDs for matching/cancelling notifications. */
    fun notificationKey(addressOrNumber: String): String {
        val digits = addressOrNumber.filter { it.isDigit() }
        return if (digits.length >= 7) digits.takeLast(10) else addressOrNumber.trim().lowercase(Locale.ROOT)
    }

    enum class PeerHeartbeatAction { NONE, SEND_PING, TIMEOUT }

    /**
     * Skips bulky full DB dumps on relay switches/reconnects when the client already has local history,
     * keeping signaling well under ISP 16 KB TLS thresholds and public MQTT broker burst limits.
     */
    fun shouldUseLiteSync(
        mode: String,
        hasFullSyncInSession: Boolean,
        hasLocalSyncedData: Boolean,
        isManualSync: Boolean
    ): Boolean {
        if (isManualSync) return false
        if (mode == "p2p") return false
        return hasFullSyncInSession || hasLocalSyncedData
    }

    /** Evaluates end-to-end server reachability on both direct Tailscale P2P and relay transports. */
    fun evaluatePeerHeartbeat(
        mode: String,
        connected: Boolean,
        phoneOnline: Boolean,
        lastSeenMonoMs: Long,
        lastPingSentMonoMs: Long,
        nowMonoMs: Long
    ): PeerHeartbeatAction {
        if (!connected || !phoneOnline || lastSeenMonoMs <= 0L) return PeerHeartbeatAction.NONE
        val (timeoutMs, pingAfterMs, pingRepeatMs) = when (mode) {
            "p2p" -> Triple(10_000L, 6_000L, 3_000L)
            "cf", "vps" -> Triple(32_000L, 18_000L, 10_000L)
            "mqtt" -> Triple(35_000L, 18_000L, 10_000L)
            else -> return PeerHeartbeatAction.NONE
        }
        val silenceMs = (nowMonoMs - lastSeenMonoMs).coerceAtLeast(0L)
        if (silenceMs >= timeoutMs) return PeerHeartbeatAction.TIMEOUT
        val sincePingMs = if (lastPingSentMonoMs > 0L) (nowMonoMs - lastPingSentMonoMs).coerceAtLeast(0L) else Long.MAX_VALUE
        if (silenceMs >= pingAfterMs && sincePingMs >= pingRepeatMs) return PeerHeartbeatAction.SEND_PING
        return PeerHeartbeatAction.NONE
    }

    const val CF_ROTATE_THRESHOLD_BYTES = 4_000L
    const val CF_ROTATE_PRECALL_BYTES = 2_000L
    const val CF_ROTATE_HARD_CAP_BYTES = 12_000L
    const val CF_MAX_SOCKET_AGE_MS = 45_000L

    /** Decides whether Client should proactively open a fresh Cloudflare WebSocket before hitting ISP 16 KB/idle cutoffs. */
    fun shouldRotateCfSocket(
        mode: String,
        currentBytes: Long,
        minBytes: Long,
        lastAttemptMonoMs: Long,
        lastFailMonoMs: Long,
        nowMonoMs: Long,
        socketOpenedMonoMs: Long = 0L,
        maxAgeMs: Long = CF_MAX_SOCKET_AGE_MS,
        freezeUntilMonoMs: Long = 0L
    ): Boolean {
        if (mode != "cf") return false
        val sinceAttempt = if (lastAttemptMonoMs > 0L) nowMonoMs - lastAttemptMonoMs else Long.MAX_VALUE
        val sinceFail = if (lastFailMonoMs > 0L) nowMonoMs - lastFailMonoMs else Long.MAX_VALUE
        val ageMs = if (socketOpenedMonoMs > 0L) nowMonoMs - socketOpenedMonoMs else 0L
        return SharedHelpers.shouldRotateRelaySocket(
            bytesOnSocket = currentBytes,
            socketAgeMs = ageMs,
            sinceLastRotateMs = sinceAttempt,
            sinceLastFailMs = sinceFail,
            nowMonoMs = nowMonoMs,
            freezeUntilMonoMs = freezeUntilMonoMs,
            byteThreshold = minBytes.coerceAtLeast(1L),
            hardByteCap = CF_ROTATE_HARD_CAP_BYTES,
            ageThresholdMs = if (socketOpenedMonoMs > 0L) maxAgeMs else 0L,
            minIntervalMs = 600L,
            failBackoffMs = 5_000L
        )
    }

    /**
     * Orders channel types for the unified Connection card strictly by user-set [priority] (disabled channels
     * stay in place!), optionally pinning an explicit [pendingSwitchType] to #1 when [pinPendingToTop] is true.
     */
    fun orderChannelsForUi(
        profiles: List<ru.gsmbridge.shared.TransportProfile>,
        pendingSwitchType: String?,
        canonicalOrder: List<String> = listOf("p2p", "cf", "mqtt", "vps"),
        pinPendingToTop: Boolean = true
    ): List<Triple<String, ru.gsmbridge.shared.TransportProfile?, Boolean>> {
        val configured = profiles.filter { it.isValidForClient() }
            .sortedWith(
                compareBy<ru.gsmbridge.shared.TransportProfile> {
                    if (pinPendingToTop && pendingSwitchType != null && it.type == pendingSwitchType) 0 else 1
                }.thenBy { it.priority }
            )
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<Triple<String, ru.gsmbridge.shared.TransportProfile?, Boolean>>()
        for (p in configured) {
            if (seen.add(p.type)) out.add(Triple(p.type, p, true))
        }
        for (t in canonicalOrder) {
            if (seen.add(t)) {
                out.add(Triple(t, profiles.firstOrNull { it.type == t }, false))
            }
        }
        return out
    }

    /**
     * Toggles [type] in-place WITHOUT changing its priority position. Returns null if disabling the last enabled channel.
     * The active transport is always the highest-priority enabled channel.
     */
    fun applyChannelToggle(
        profiles: List<ru.gsmbridge.shared.TransportProfile>,
        type: String,
        nowEnabled: Boolean
    ): List<ru.gsmbridge.shared.TransportProfile>? {
        val valid = profiles.filter { it.isValidForClient() }
        val target = valid.firstOrNull { it.type == type } ?: return null
        val enabledCount = valid.count { it.enabled }
        if (!nowEnabled && target.enabled && enabledCount <= 1) return null
        val updated = profiles.map { if (it.id == target.id) it.copy(enabled = nowEnabled) else it }
        return ru.gsmbridge.shared.TransportProfile.normalizeOrder(updated)
    }

    enum class CallQualityTier { CONNECTING, GOOD, FAIR, POOR }

    data class CallMetricsSnapshot(
        val channelTitle: String,
        val pathLabel: String?,
        val rttMs: Int?,
        val lossPct: Double?,
        val kbps: Int?,
        val routeLabel: String = ""
    ) {
        fun qualityTier(): CallQualityTier = when {
            rttMs == null && lossPct == null -> CallQualityTier.CONNECTING
            (rttMs != null && rttMs > 350) || (lossPct != null && lossPct > 5.0) -> CallQualityTier.POOR
            (rttMs != null && rttMs >= 150) || (lossPct != null && lossPct >= 2.0) -> CallQualityTier.FAIR
            else -> CallQualityTier.GOOD
        }

        fun routeSummary(): String {
            val cleanChannel = channelTitle.replace(whitespaceRegex, " ").trim()
            val cleanPath = pathLabel?.replace(whitespaceRegex, " ")?.trim().orEmpty()
            val parts = mutableListOf<String>()
            if (cleanChannel.isNotEmpty()) parts.add(cleanChannel)
            if (cleanPath.isNotEmpty() && !cleanPath.equals(cleanChannel, ignoreCase = true)) parts.add(cleanPath)
            return parts.joinToString(" · ")
        }

        fun compactPillSummary(connectingFallback: String): String {
            val parts = mutableListOf<String>()
            val route = routeSummary()
            if (route.isNotEmpty()) parts.add(route)
            if (rttMs != null && rttMs >= 0) parts.add("$rttMs ms")
            return if (parts.isNotEmpty()) parts.joinToString(" · ") else connectingFallback
        }
    }

    /** Formats live WebRTC call quality metrics for the active call screen. */
    fun formatCallMetrics(
        channelTitle: String,
        pathLabel: String?,
        rttMs: Int?,
        lossPct: Double?,
        kbps: Int?,
        routeLabel: String = ""
    ): String {
        val parts = mutableListOf<String>()
        val cleanChannel = channelTitle.replace(whitespaceRegex, " ").trim()
        val cleanPath = pathLabel?.replace(whitespaceRegex, " ")?.trim().orEmpty()
        if (cleanChannel.isNotEmpty()) parts.add(cleanChannel)
        if (cleanPath.isNotEmpty() && !cleanPath.equals(cleanChannel, ignoreCase = true)) parts.add(cleanPath)
        if (rttMs != null && rttMs >= 0) parts.add("$rttMs ms")
        if (lossPct != null && lossPct >= 0.0) parts.add("${String.format(Locale.US, "%.1f", lossPct)}%")
        if (kbps != null && kbps > 0) parts.add("$kbps kbps")
        if (parts.isEmpty() && routeLabel.isNotBlank()) parts.add(routeLabel.trim())
        return parts.joinToString(" · ")
    }

    data class AutoPriorityDecision(
        val orderedProfiles: List<ru.gsmbridge.shared.TransportProfile>,
        val shouldSwitchTo: ru.gsmbridge.shared.TransportProfile?
    )

    /**
     * Scores a configured transport profile for Smart Auto-Priority (lower score = better).
     * Reachable voice-capable channels always beat no-TURN SMS-only and unreachable channels.
     */
    fun scoreChannelForAutoPriority(
        profile: ru.gsmbridge.shared.TransportProfile,
        probe: ru.gsmbridge.shared.ChannelProbeResult?,
        cfHasTurn: Boolean?,
        recentDropCount: Int = 0,
        preferredTypeForNetwork: String = "",
        mqttHasTurn: Boolean? = null,
        inCooldown: Boolean = false,
        serverChannelReachable: Boolean? = null
    ): Int {
        val tierBase = when (profile.type) {
            "p2p" -> 0
            "vps" -> 30
            "cf" -> {
                val hasCustomTurn = SharedHelpers.sanitizeTurnUrl(profile.turnUrl) != null
                when {
                    cfHasTurn == true || hasCustomTurn -> 60
                    cfHasTurn == false -> 350
                    else -> 80
                }
            }
            "mqtt" -> {
                val hasTurn = mqttHasTurn ?: (SharedHelpers.sanitizeTurnUrl(profile.turnUrl) != null)
                if (hasTurn) 150 else 1_000
            }
            else -> 500
        }
        val reachAndRtt = when {
            probe == null -> 5_000
            !probe.ok -> 10_000
            else -> probe.rttMs.coerceIn(0L, 3_000L).toInt()
        }
        val dropPenalty = recentDropCount.coerceIn(0, 6) * 250
        val cooldownPenalty = if (inCooldown) 8_000 else 0
        val serverUnreachablePenalty = if (serverChannelReachable == false) 9_000 else 0
        val netBonus = if (probe?.ok == true && !inCooldown && serverChannelReachable != false &&
            preferredTypeForNetwork.isNotBlank() && preferredTypeForNetwork == profile.type
        ) -25 else 0
        return tierBase + reachAndRtt + dropPenalty + cooldownPenalty + serverUnreachablePenalty + netBonus
    }

    /**
     * Ranks enabled configured profiles by Smart Auto-Priority while keeping disabled profiles in their existing slots.
     * Applies >= 100-point anti-flap hysteresis before recommending a live switch away from a healthy active channel.
     */
    fun evaluateAutoPriority(
        profiles: List<ru.gsmbridge.shared.TransportProfile>,
        probes: Map<String, ru.gsmbridge.shared.ChannelProbeResult>,
        activeMode: String,
        phoneOnline: Boolean,
        cfHasTurn: Boolean? = null,
        recentDropsByType: Map<String, Int> = emptyMap(),
        preferredTypeForNetwork: String = "",
        forceSwitchIfBetter: Boolean = false,
        mqttHasTurn: Boolean? = null,
        cooldownTypes: Set<String> = emptySet(),
        serverChannelHealth: Map<String, Boolean> = emptyMap()
    ): AutoPriorityDecision {
        val norm = ru.gsmbridge.shared.TransportProfile.normalizeOrder(profiles)
        val enabledIndices = norm.indices.filter { norm[it].enabled && norm[it].isValidForClient() }
        if (enabledIndices.size <= 1) {
            return AutoPriorityDecision(norm, null)
        }
        val scores = HashMap<String, Int>(enabledIndices.size * 2)
        for (idx in enabledIndices) {
            val p = norm[idx]
            scores[p.type] = scoreChannelForAutoPriority(
                profile = p,
                probe = probes[p.type],
                cfHasTurn = cfHasTurn,
                recentDropCount = recentDropsByType[p.type] ?: 0,
                preferredTypeForNetwork = preferredTypeForNetwork,
                mqttHasTurn = mqttHasTurn,
                inCooldown = p.type in cooldownTypes,
                serverChannelReachable = serverChannelHealth[p.type]
            )
        }
        val sortedEnabled = enabledIndices
            .map { norm[it] }
            .sortedWith(compareBy<ru.gsmbridge.shared.TransportProfile> { scores[it.type] ?: Int.MAX_VALUE }.thenBy { it.priority })

        val best = sortedEnabled.firstOrNull()
        val cur = sortedEnabled.firstOrNull { it.type == activeMode }
        val bestProbeOk = best != null && probes[best.type]?.ok == true &&
            best.type !in cooldownTypes && serverChannelHealth[best.type] != false
        val bestScore = best?.let { scores[it.type] } ?: Int.MAX_VALUE
        val curScore = cur?.let { scores[it.type] } ?: Int.MAX_VALUE
        val curUnhealthy = !phoneOnline || cur == null || probes[cur.type]?.ok == false ||
            cur.type in cooldownTypes || serverChannelHealth[cur.type] == false
        val clearWin = (curScore - bestScore) >= 100
        val shouldSwitch = if (best != null && best.type != activeMode && bestProbeOk &&
            (curUnhealthy || forceSwitchIfBetter || clearWin)
        ) best else null

        // Preserve anti-flap hysteresis in the returned order: if we decided NOT to switch away from
        // the current active channel, keep it pinned at #0 so FailoverController doesn't treat it as backup.
        val finalEnabled = if (shouldSwitch == null && cur != null && sortedEnabled.firstOrNull()?.id != cur.id) {
            listOf(cur) + sortedEnabled.filter { it.id != cur.id }
        } else {
            sortedEnabled
        }
        val rebuilt = norm.toMutableList()
        for (i in enabledIndices.indices) {
            rebuilt[enabledIndices[i]] = finalEnabled[i]
        }
        val ordered = ru.gsmbridge.shared.TransportProfile.normalizeOrder(
            rebuilt.mapIndexed { i, p -> p.copy(priority = i) }
        )
        return AutoPriorityDecision(ordered, shouldSwitch)
    }

    /** Progressive reconnect delay (500ms -> 1.5s -> 4s) so transient relay drops recover in ~1.5-2s instead of 7-10s. */
    fun backoffDelayMs(consecutiveFailures: Int = 0): Long = when {
        consecutiveFailures <= 0 -> 500L
        consecutiveFailures == 1 -> 1_500L
        else -> 4_000L
    }

    /**
     * Returns true when [channelType] requires TURN for voice calls AND is confirmed to have no TURN configured.
     * P2P (Tailscale) does not require TURN -> always false.
     * CF/VPS remain false while dynamic TURN availability is still unknown (null).
     */
    fun isChannelWithoutTurn(
        channelType: String,
        hasEnabledTurn: Boolean,
        dynamicTurnKnown: Boolean? = null
    ): Boolean = when (channelType) {
        "p2p" -> false
        "mqtt" -> !hasEnabledTurn
        "cf" -> !hasEnabledTurn && dynamicTurnKnown == false
        "vps" -> dynamicTurnKnown == false
        else -> false
    }

    /**
     * Channel switch alerts (push + toast) are shown ONLY when switching onto a channel without TURN,
     * once per channel stay to avoid duplicate alerts on transient reconnects.
     */
    fun shouldShowNoTurnSwitchAlert(
        switched: Boolean,
        newChannelType: String,
        newChannelId: String,
        hasEnabledTurn: Boolean,
        dynamicTurnKnown: Boolean?,
        alreadyNotifiedChannelId: String?
    ): Boolean {
        if (!switched) return false
        if (!isChannelWithoutTurn(newChannelType, hasEnabledTurn, dynamicTurnKnown)) return false
        val key = newChannelId.ifBlank { newChannelType }
        return alreadyNotifiedChannelId != key
    }

    enum class NotificationAnswerAction {
        ANSWER_DIRECT,
        OPEN_UI_AUTO_ANSWER,
        OPEN_UI_ONLY,
        ANSWER_BLOCKED_SHOW_UI
    }

    /** Resolves what tapping Answer on an incoming-call notification should do given lockscreen, mic permission, and TURN state. */
    fun resolveNotificationAnswerAction(
        isLocked: Boolean,
        hasMicPerm: Boolean,
        blockedNoTurn: Boolean
    ): NotificationAnswerAction = when {
        blockedNoTurn -> NotificationAnswerAction.ANSWER_BLOCKED_SHOW_UI
        !isLocked && hasMicPerm -> NotificationAnswerAction.ANSWER_DIRECT
        hasMicPerm -> NotificationAnswerAction.OPEN_UI_AUTO_ANSWER
        else -> NotificationAnswerAction.OPEN_UI_ONLY
    }

    /**
     * Builds WebSocket URL for P2P Tailscale or VPS mode without embedding bearer tokens in the query string.
     * VPS mode upgrades http/ws to wss except for loopback testing.
     */
    fun buildWsUrl(mode: String, addrOrUrl: String): String {
        val trimmed = addrOrUrl.trim().trimEnd('/')
        return if (mode == "vps" || mode == "cf") {
            SharedHelpers.buildRelayWsUrl(trimmed, "/ws/bridge/web")
        } else {
            val (host, port) = SharedHelpers.normalizeP2pHostPort(trimmed) ?: return ""
            val scheme = if (trimmed.startsWith("wss://", ignoreCase = true)) "wss" else "ws"
            "$scheme://$host:$port/"
        }
    }
}
