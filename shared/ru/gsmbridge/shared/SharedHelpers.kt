package ru.gsmbridge.shared

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.net.URI
import java.util.Locale

/** Small shared WebRTC and network helpers used by both Tone Server and Tone Client. */
object SharedHelpers {
    private val opusFmtpRegex = Regex("a=fmtp:(\\d+) minptime=10;useinbandfec=1")

    /** Builds a TLS WSS URL for a relay endpoint, allowing ws:// only on exact loopback hosts. */
    fun buildRelayWsUrl(rawBaseUrl: String, path: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        val candidate = if (trimmed.contains("://")) trimmed else "wss://$trimmed"
        val host = runCatching { URI(candidate).host?.lowercase(Locale.ROOT)?.trim('[', ']') }.getOrNull()
        val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1"
        val base = when {
            trimmed.startsWith("wss://") -> trimmed
            trimmed.startsWith("ws://") -> if (isLocal) trimmed else "wss://" + trimmed.removePrefix("ws://")
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> if (isLocal) "ws://" + trimmed.removePrefix("http://") else "wss://" + trimmed.removePrefix("http://")
            else -> "wss://$trimmed"
        }
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return if (base.contains("/ws/")) base else "$base$cleanPath"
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
