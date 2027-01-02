package ru.gsmbridge.shared

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.PersistableBundle
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Small shared WebRTC and network helpers used by both Tone Server and Tone Client. */
object SharedHelpers {
    const val MAX_SERVER_APK_BYTES = 60L * 1024L * 1024L

    /** Monotonic clock in ms that advances across Android Doze (elapsedRealtime) with JVM test fallback. */
    fun monoMs(): Long {
        val elapsed = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
        return if (elapsed > 0L) elapsed else System.nanoTime() / 1_000_000L
    }
    const val MAGISK_APK_ENTRY = "system/priv-app/GsmBridge/GsmBridge.apk"
    private const val IO_BUF_BYTES = 256 * 1024
    private val opusRtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+opus/48000(?:/\\d+)?[ \\t]*\\r?$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val fmtpLineRegex = Regex("^a=fmtp:(\\d+)\\s+([^\\r\\n]+)", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val anySchemePrefixRegex = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
    private val turnUrlRegex = Regex(
        "^turns?:(\\[[0-9a-fA-F:.]+]|[^\\s,:/?@#\\[\\]]+)(?::(\\d{1,5}))?(?:\\?[^\\s,#]*)?$",
        RegexOption.IGNORE_CASE
    )

    fun copyBounded(
        input: InputStream,
        outFile: File,
        maxBytes: Long,
        digest: MessageDigest? = null,
        totalBytes: Long = -1L,
        onProgress: ((percent: Int) -> Unit)? = null
    ): Long {
        var total = 0L
        var lastPct = Int.MIN_VALUE
        if (onProgress != null && totalBytes <= 0L) onProgress(-1)
        BufferedOutputStream(FileOutputStream(outFile), IO_BUF_BYTES).use { out ->
            val buf = ByteArray(IO_BUF_BYTES)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) {
                    total += n
                    if (total > maxBytes) error("File exceeds limit of ${maxBytes / (1024 * 1024)} MB")
                    digest?.update(buf, 0, n)
                    out.write(buf, 0, n)
                    if (onProgress != null && totalBytes > 0L) {
                        val pct = ((total * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
                n = input.read(buf)
            }
        }
        return total
    }

    /** Accepts either a Tone Server APK or a Magisk ZIP; extracts and hashes in a single pass. */
    fun extractServerApkAndSha256(
        pickedFile: File,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> {
        val md = MessageDigest.getInstance("SHA-256")
        val target = ZipFile(pickedFile).use { zf ->
            val magiskEntry = zf.getEntry(MAGISK_APK_ENTRY)
            if (magiskEntry != null) {
                zf.getInputStream(magiskEntry).use { input ->
                    copyBounded(input, extractedApkOut, maxBytes, digest = md)
                }
                return extractedApkOut to md.digest().joinToString("") { "%02x".format(it) }
            } else if (zf.getEntry("AndroidManifest.xml") != null) {
                if (pickedFile.length() > maxBytes) error("File exceeds limit of ${maxBytes / (1024 * 1024)} MB")
                pickedFile
            } else {
                error("File does not look like a Tone Server APK or Magisk ZIP")
            }
        }
        BufferedInputStream(target.inputStream(), IO_BUF_BYTES).use { input ->
            val buf = ByteArray(IO_BUF_BYTES)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        return target to md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Streams a Magisk ZIP or raw APK directly from a content URI without copying the whole ZIP first.
     * Computes SHA-256 on the fly in one pass.
     */
    fun extractServerApkFromStream(
        openStream: () -> InputStream?,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> {
        val md = MessageDigest.getInstance("SHA-256")
        var sawManifest = false
        val first = openStream() ?: error("Failed to read file")
        first.use { raw ->
            ZipInputStream(BufferedInputStream(raw, IO_BUF_BYTES)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (name == MAGISK_APK_ENTRY) {
                        copyBounded(zis, extractedApkOut, maxBytes, digest = md)
                        return extractedApkOut to md.digest().joinToString("") { "%02x".format(it) }
                    }
                    if (name == "AndroidManifest.xml") {
                        sawManifest = true
                        break
                    }
                    entry = zis.nextEntry
                }
            }
        }
        if (!sawManifest) error("File does not look like a Tone Server APK or Magisk ZIP")
        val second = openStream() ?: error("Failed to read file")
        second.use { raw ->
            copyBounded(raw, extractedApkOut, maxBytes, digest = md)
        }
        return extractedApkOut to md.digest().joinToString("") { "%02x".format(it) }
    }

    private val KNOWN_RELAY_WS_SUFFIXES = listOf(
        "/ws/bridge/phone",
        "/ws/bridge/web",
        "/ws/bridge/pair",
        "/ws/pair"
    )

    private fun normalizeWsScheme(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val schemeEnd = trimmed.indexOf("://")
        val scheme = if (schemeEnd > 0) trimmed.substring(0, schemeEnd).lowercase(Locale.ROOT) else ""
        val rest = if (schemeEnd > 0) trimmed.substring(schemeEnd + 3) else trimmed
        val candidate = "wss://$rest"
        val host = runCatching { URI(candidate).host?.lowercase(Locale.ROOT)?.trim('[', ']') }.getOrNull()
        val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1"
        return when (scheme) {
            "wss", "https", "mqtts" -> "wss://$rest"
            "ws", "http", "mqtt" -> if (isLocal) "ws://$rest" else "wss://$rest"
            "" -> if (isLocal) "ws://$trimmed" else "wss://$trimmed"
            else -> trimmed
        }
    }

    /** Normalizes an MQTT-over-WebSocket broker URL (mqtts/https -> wss, mqtt/http/ws -> ws on loopback else wss). */
    fun normalizeMqttBrokerUrl(raw: String): String = normalizeWsScheme(raw)

    /** Builds a TLS WSS URL for a relay endpoint, allowing ws:// only on exact loopback hosts. */
    fun buildRelayWsUrl(rawBaseUrl: String, path: String): String {
        if (rawBaseUrl.isBlank()) return ""
        var base = normalizeWsScheme(rawBaseUrl)
            .substringBefore('#')
            .substringBefore('?')
            .trimEnd('/')
        if (base.isEmpty()) return ""
        val baseLower = base.lowercase(Locale.ROOT)
        for (suffix in KNOWN_RELAY_WS_SUFFIXES) {
            if (baseLower.endsWith(suffix)) {
                base = base.dropLast(suffix.length).trimEnd('/')
                break
            }
        }
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        if (!cleanPath.contains('?') && (base.endsWith(cleanPath, ignoreCase = true) || base.contains("/ws/", ignoreCase = true))) {
            return base
        }
        return "$base$cleanPath"
    }

    /**
     * Parses a P2P host/port string (IPv4, hostname, bare or bracketed IPv6, optional scheme/path/:port).
     * Returns (bracketedOrIpv4Host, clampedPort) or null if blank or malformed.
     */
    fun normalizeP2pHostPort(raw: String, defaultPort: Int = 8765): Pair<String, Int>? {
        val clean = raw.trim()
            .replaceFirst(anySchemePrefixRegex, "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .trim()
        if (clean.isBlank()) return null
        val fallbackPort = defaultPort.coerceIn(1, 65535)
        val (host, port) = when {
            clean.startsWith("[") -> {
                val close = clean.indexOf(']')
                if (close <= 1) return null
                val h = clean.substring(0, close + 1)
                val rest = clean.substring(close + 1)
                val p = when {
                    rest.isEmpty() -> fallbackPort
                    rest.startsWith(":") -> rest.substring(1).toIntOrNull()?.coerceIn(1, 65535) ?: return null
                    else -> return null
                }
                h to p
            }
            clean.count { it == ':' } > 1 -> "[$clean]" to fallbackPort
            else -> {
                val colon = clean.lastIndexOf(':')
                if (colon == 0) return null
                val h = if (colon > 0) clean.substring(0, colon) else clean
                val p = if (colon > 0) {
                    clean.substring(colon + 1).toIntOrNull()?.coerceIn(1, 65535) ?: return null
                } else {
                    fallbackPort
                }
                h to p
            }
        }
        if (host.isBlank() || host.any { it.isWhitespace() }) return null
        return host to port
    }

    fun preferOpusFec(sdp: String): String {
        val opusPts = opusRtpmapRegex.findAll(sdp).map { it.groupValues[1] }.toSet()
        return fmtpLineRegex.replace(sdp) { match ->
            val pt = match.groupValues[1]
            val rawParams = match.groupValues[2]
            val isTarget = if (opusPts.isNotEmpty()) {
                pt in opusPts
            } else {
                rawParams.contains("useinbandfec", ignoreCase = true) ||
                    rawParams.contains("minptime=10", ignoreCase = true)
            }
            if (!isTarget) return@replace match.value
            val parts = rawParams.split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            val keys = parts.map { it.substringBefore('=').trim().lowercase(Locale.ROOT) }.toSet()
            if ("useinbandfec" !in keys) parts.add("useinbandfec=1")
            if ("usedtx" !in keys) parts.add("usedtx=1")
            if ("maxaveragebitrate" !in keys) parts.add("maxaveragebitrate=32000")
            "a=fmtp:$pt ${parts.joinToString(";")}"
        }
    }

    /**
     * Unified anti-TSPU WebSocket rotation policy shared by Tone Relay (MQTT) and Cloudflare relay clients.
     */
    fun shouldRotateRelaySocket(
        bytesOnSocket: Long,
        socketAgeMs: Long,
        sinceLastRotateMs: Long,
        sinceLastFailMs: Long,
        nowMonoMs: Long = 0L,
        freezeUntilMonoMs: Long = 0L,
        byteThreshold: Long = 4_000L,
        hardByteCap: Long = 12_000L,
        ageThresholdMs: Long = 45_000L,
        minIntervalMs: Long = 600L,
        failBackoffMs: Long = 5_000L
    ): Boolean {
        if (sinceLastRotateMs < minIntervalMs || sinceLastFailMs < failBackoffMs) return false
        if (freezeUntilMonoMs > 0L && nowMonoMs < freezeUntilMonoMs) {
            return hardByteCap > 0L && bytesOnSocket >= hardByteCap
        }
        val byteHit = byteThreshold > 0L && bytesOnSocket >= byteThreshold
        val ageHit = ageThresholdMs > 0L && socketAgeMs >= ageThresholdMs
        return byteHit || ageHit
    }

    /** Validates and trims a TURN/TURNS URI (RFC 7065), requiring a non-empty host and valid optional port 1..65535. */
    fun sanitizeTurnUrl(raw: String): String? {
        val trimmed = raw.trim()
        val m = turnUrlRegex.matchEntire(trimmed) ?: return null
        val host = m.groupValues[1]
        if (host.startsWith("[") && !host.contains(':')) return null
        val portStr = m.groupValues[2]
        if (portStr.isNotEmpty()) {
            val port = portStr.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        return trimmed
    }

    /** Parses a plaintext Cloudflare relay.* control frame; returns null for E2E ciphertext or other JSON. */
    fun parseRelayControl(text: String): Pair<String, JSONObject>? {
        if (!text.startsWith("{")) return null
        return runCatching {
            val obj = JSONObject(text)
            val t = obj.optString("type")
            if (t.startsWith("relay.")) t to (obj.optJSONObject("payload") ?: JSONObject()) else null
        }.getOrNull()
    }

    fun parseIceServers(arr: JSONArray): List<PeerConnection.IceServer> {
        val out = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val urls = when (val raw = o.opt("urls")) {
                is JSONArray -> (0 until raw.length()).mapNotNull { raw.optString(it).takeIf(String::isNotBlank) }
                is String -> listOfNotNull(raw.takeIf(String::isNotBlank))
                else -> emptyList()
            }
            if (urls.isEmpty()) continue
            val b = PeerConnection.IceServer.builder(urls)
            val user = o.optString("username")
            val cred = o.optString("credential")
            if (user.isNotBlank() && cred.isNotBlank()) b.setUsername(user).setPassword(cred)
            out.add(b.createIceServer())
        }
        return out
    }

    private val mtkChipRegex = Regex("^mt\\d+.*")

    fun isMediaTekHal(hardware: String, board: String, socManufacturer: String = ""): Boolean {
        val hw = hardware.trim().lowercase(Locale.ROOT)
        val brd = board.trim().lowercase(Locale.ROOT)
        val soc = socManufacturer.trim().lowercase(Locale.ROOT)
        return mtkChipRegex.matches(hw) || mtkChipRegex.matches(brd) ||
            hw.contains("mtk") || hw.contains("mediatek") ||
            brd.contains("mtk") || brd.contains("mediatek") ||
            soc.contains("mediatek")
    }

    fun isMediaTekHal(): Boolean = isMediaTekHal(
        hardware = Build.HARDWARE ?: "",
        board = Build.BOARD ?: "",
        socManufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER ?: "" else ""
    )

    fun readSystemProperty(key: String): String = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, key) as? String
    }.getOrNull()?.trim().orEmpty()

    fun detectRomFamily(
        manufacturer: String = Build.MANUFACTURER ?: "",
        miuiVersion: String = readSystemProperty("ro.miui.ui.version.name"),
        emuiVersion: String = readSystemProperty("ro.build.version.emui")
    ): String {
        val mfg = manufacturer.trim().lowercase(Locale.ROOT)
        return when {
            miuiVersion.isNotEmpty() || "xiaomi" in mfg || "redmi" in mfg || "poco" in mfg -> "MIUI/HyperOS"
            emuiVersion.isNotEmpty() || "huawei" in mfg || "honor" in mfg -> "EMUI/MagicOS"
            "oppo" in mfg || "realme" in mfg || "oneplus" in mfg -> "ColorOS/OxygenOS"
            "vivo" in mfg || "iqoo" in mfg -> "OriginOS/Funtouch"
            "samsung" in mfg -> "OneUI"
            else -> "AOSP"
        }
    }

    fun isTailscaleInterfaceName(name: String?): Boolean {
        val n = name?.trim()?.lowercase(Locale.ROOT) ?: return false
        return n.startsWith("tun") || n.startsWith("tailscale")
    }

    fun isTailscaleOrLoopback(rawIp: String): Boolean {
        val ip = rawIp.substringBefore("%").trim().lowercase(Locale.ROOT).removePrefix("::ffff:")
        if (ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1") return true
        if (ip.startsWith("fd7a:115c:a1e0:")) return true
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val o1 = parts[0].toIntOrNull() ?: return false
        val o2 = parts[1].toIntOrNull() ?: return false
        return o1 == 100 && o2 in 64..127
    }

    /**
     * Normalizes BatteryManager CURRENT_NOW sign across HALs using learned [chargingCurrentSign]
     * (+1 when charging is positive, -1 when inverted as on MediaTek/Redmi), including idle/bypass readings.
     */
    fun normalizeBatteryCurrentWithPolarity(
        rawMa: Int,
        chargingCurrentSign: Int,
        isCharging: Boolean,
        isDischarging: Boolean
    ): Int {
        val mag = kotlin.math.abs(rawMa.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return when {
            isCharging -> mag
            isDischarging -> -mag
            chargingCurrentSign < 0 -> if (rawMa == Int.MIN_VALUE) Int.MAX_VALUE else -rawMa
            else -> rawMa
        }
    }

    /** Copies sensitive text (keys, tokens, OTPs) to the system clipboard with EXTRA_IS_SENSITIVE set. */
    fun copySensitiveToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, text)
        val extraKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }
        clip.description.extras = PersistableBundle().apply {
            putBoolean(extraKey, true)
        }
        cm.setPrimaryClip(clip)
    }

    /** Formats a privacy-safe diagnostic summary for an ICE candidate (e.g. "srflx udp 100.x"). */
    fun summarizeIceCandidate(sdp: String): String {
        val parts = sdp.trim().split(Regex("\\s+"))
        if (parts.size < 8) return "cand"
        val proto = parts[2].lowercase(Locale.ROOT)
        val ip = parts[4]
        val typIdx = parts.indexOf("typ")
        val typ = if (typIdx >= 0 && typIdx + 1 < parts.size) parts[typIdx + 1] else "?"
        val scope = when {
            isTailscaleOrLoopback(ip) -> if (ip.startsWith("100.")) "100.x" else if (ip.contains(':')) "ts6" else "lo"
            ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.") -> "lan"
            ip.contains(':') -> "v6"
            else -> "pub"
        }
        return "$typ $proto $scope"
    }

    /**
     * Skips dead-weight host TCP ICE candidates on WAN relays (Cloudflare / Tone Relay)
     * to keep WebRTC signaling compact (critical under ISP 16 KB TLS thresholds).
     */
    fun shouldSkipIceCandidateForRelay(mode: String, candidateSdp: String): Boolean {
        if (mode != "cf" && mode != "mqtt") return false
        val parts = candidateSdp.trim().split(Regex("\\s+"))
        if (parts.size < 8) return false
        val proto = parts[2].lowercase(Locale.ROOT)
        val typIdx = parts.indexOf("typ")
        val typ = if (typIdx >= 0 && typIdx + 1 < parts.size) parts[typIdx + 1].lowercase(Locale.ROOT) else ""
        return typ == "host" && proto == "tcp"
    }

    val ALLOWED_GITHUB_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "codeload.github.com"
    )

    /** Allows only HTTPS:443 URLs on official GitHub release hosts without userinfo or path traversal. */
    fun isAllowedGithubUrl(url: HttpUrl): Boolean {
        if (!url.isHttps) return false
        if (url.port != 443) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (url.host.lowercase(Locale.ROOT) !in ALLOWED_GITHUB_HOSTS) return false
        val encoded = url.encodedPath
        if (encoded.contains("..") || encoded.contains('\\') ||
            encoded.contains("%2e", ignoreCase = true) || encoded.contains("%5c", ignoreCase = true)
        ) return false
        if (url.pathSegments.any { it == ".." }) return false
        return true
    }

    /** Executes a GitHub request validating every HTTP redirect hop against [ALLOWED_GITHUB_HOSTS] over HTTPS:443. */
    fun executeGithubWithAllowedRedirects(
        client: OkHttpClient,
        initialReq: Request,
        userAgent: String,
        maxRedirects: Int = 5
    ): Response {
        var req = initialReq
        if (!isAllowedGithubUrl(req.url)) error("Disallowed update host: ${req.url.host}")
        repeat(maxRedirects + 1) { hop ->
            val resp = client.newCall(req).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val loc = resp.header("Location").orEmpty()
                resp.close()
                if (hop >= maxRedirects) error("Too many redirects")
                val nextUrl = req.url.resolve(loc)
                if (nextUrl == null || !isAllowedGithubUrl(nextUrl)) {
                    error("Disallowed update redirect target")
                }
                val nextBuilder = Request.Builder()
                    .url(nextUrl)
                    .header("User-Agent", userAgent)
                if (nextUrl.host.equals("api.github.com", ignoreCase = true)) {
                    nextBuilder
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                }
                req = nextBuilder.build()
            } else {
                return resp
            }
        }
        error("Too many redirects")
    }

    /** Extracts lowercase SHA-256 hashes of an APK's signing certificates (API 28+ signingInfo with legacy fallback). */
    @Suppress("DEPRECATION")
    fun extractCertSha256Hashes(info: PackageInfo): Set<String> {
        val sigs: Array<Signature>? = info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: info.signatures
        if (sigs.isNullOrEmpty()) return emptySet()
        return sigs.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun certsMatch(installed: Set<String>, candidate: Set<String>): Boolean =
        installed.isNotEmpty() && installed == candidate

    /**
     * Verifies that a downloaded APK matches this app's package name, does not downgrade versionCode,
     * and carries the exact same signing certificate set as the installed app. Returns null when valid.
     */
    @Suppress("DEPRECATION")
    fun verifyApkMatchesInstalled(
        context: Context,
        apkFile: File,
        includeCertPrefixesOnMismatch: Boolean = false
    ): String? {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
            ?: return "installed_info_unavailable"
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return "invalid_apk"
        if (archive.packageName != context.packageName) return "package_mismatch"
        if (archive.longVersionCode < installed.longVersionCode) return "downgrade_rejected"
        val instSigs = extractCertSha256Hashes(installed)
        val archSigs = extractCertSha256Hashes(archive)
        if (certsMatch(instSigs, archSigs)) return null
        if (!includeCertPrefixesOnMismatch) return "signature_mismatch"
        val i = instSigs.joinToString(",") { it.take(8) }.ifEmpty { "empty" }
        val a = archSigs.joinToString(",") { it.take(8) }.ifEmpty { "empty" }
        return "signature_mismatch (installed=$i, apk=$a)"
    }
}
