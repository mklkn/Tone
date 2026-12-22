package ru.gsmbridge.shared

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/** Small shared WebRTC and network helpers used by both Tone Server and Tone Client. */
object SharedHelpers {
    const val MAX_SERVER_APK_BYTES = 60L * 1024L * 1024L
    const val MAGISK_APK_ENTRY = "system/priv-app/GsmBridge/GsmBridge.apk"
    private val opusFmtpRegex = Regex("a=fmtp:(\\d+) minptime=10;useinbandfec=1")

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
        FileOutputStream(outFile).use { out ->
            val buf = ByteArray(16 * 1024)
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

    /** Accepts either a Tone Server APK or a Magisk ZIP; returns (apkFileToInstall, sha256Hex). */
    fun extractServerApkAndSha256(
        pickedFile: File,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> {
        val target = ZipFile(pickedFile).use { zf ->
            val magiskEntry = zf.getEntry(MAGISK_APK_ENTRY)
            if (magiskEntry != null) {
                zf.getInputStream(magiskEntry).use { input ->
                    copyBounded(input, extractedApkOut, maxBytes)
                }
                extractedApkOut
            } else if (zf.getEntry("AndroidManifest.xml") != null) {
                pickedFile
            } else {
                error("File does not look like a Tone Server APK or Magisk ZIP")
            }
        }
        val md = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        return target to md.digest().joinToString("") { "%02x".format(it) }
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
        val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1"
        return when (scheme) {
            "wss", "https", "mqtts" -> "wss://$rest"
            "ws", "http", "mqtt" -> if (isLocal) "ws://$rest" else "wss://$rest"
            "" -> "wss://$trimmed"
            else -> trimmed
        }
    }

    /** Normalizes an MQTT-over-WebSocket broker URL (mqtts/https -> wss, mqtt/http/ws -> ws on loopback else wss). */
    fun normalizeMqttBrokerUrl(raw: String): String = normalizeWsScheme(raw)

    /** Builds a TLS WSS URL for a relay endpoint, allowing ws:// only on exact loopback hosts. */
    fun buildRelayWsUrl(rawBaseUrl: String, path: String): String {
        var base = normalizeWsScheme(rawBaseUrl).trimEnd('/')
        val baseLower = base.lowercase(Locale.ROOT)
        for (suffix in KNOWN_RELAY_WS_SUFFIXES) {
            if (baseLower.endsWith(suffix)) {
                base = base.dropLast(suffix.length).trimEnd('/')
                break
            }
        }
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return if (base.contains("/ws/", ignoreCase = true)) base else "$base$cleanPath"
    }

    fun preferOpusFec(sdp: String): String =
        sdp.replace(opusFmtpRegex, "a=fmtp:$1 minptime=10;useinbandfec=1;usedtx=1;maxaveragebitrate=32000")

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
        val ip = rawIp.substringBefore("%").trim().lowercase().removePrefix("::ffff:")
        if (ip == "127.0.0.1" || ip == "::1") return true
        if (ip.startsWith("fd7a:115c:a1e0:")) return true
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val o1 = parts[0].toIntOrNull() ?: return false
        val o2 = parts[1].toIntOrNull() ?: return false
        return o1 == 100 && o2 in 64..127
    }
}
