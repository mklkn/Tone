package ru.gsmbridge.client

import org.json.JSONObject
import ru.gsmbridge.shared.PairQrShared
import ru.gsmbridge.shared.TransportProfile

/** Parser for Tone Server's one-time 5-minute pairing QR payload (v2: never holds permanent token). */
object PairQr {
    data class PairGrant(
        val mode: String,
        val token: String,
        val addr: String,
        val mqttBroker: String,
        val turnUrl: String,
        val turnUser: String,
        val turnPass: String,
        val cfClientToken: String = "",
        val vpsClientToken: String = "",
        val profiles: List<TransportProfile> = emptyList()
    )

    fun parseJson(raw: String, nowMs: Long = System.currentTimeMillis()) = PairQrShared.parseJson(raw, nowMs)

    fun parseGrant(p: JSONObject, fallbackMode: String, fallbackAddr: String): Result<PairGrant> = runCatching {
        val token = p.optString("token").trim()
        if (token.isEmpty()) error("Server did not return permanent key")
        val resolvedMode = p.optString("mode").trim().ifBlank { fallbackMode }
        val cfClientToken = p.optString("cf_client_token").trim()
        val vpsClientToken = p.optString("vps_client_token").trim().ifEmpty { cfClientToken }
        if (resolvedMode == "cf" && cfClientToken.isEmpty()) error("Server did not return cf_client_token")
        if (resolvedMode == "vps" && vpsClientToken.isEmpty()) error("Server did not return vps_client_token")
        val profiles = p.optJSONArray("profiles")?.let { TransportProfile.decodeList(it.toString()) } ?: emptyList()
        PairGrant(
            mode = resolvedMode,
            token = token,
            addr = p.optString("addr").trim().ifBlank { fallbackAddr },
            mqttBroker = p.optString("mqtt_broker").trim(),
            turnUrl = p.optString("turn_url").trim(),
            turnUser = p.optString("turn_user").trim(),
            turnPass = p.optString("turn_pass").trim(),
            cfClientToken = cfClientToken,
            vpsClientToken = vpsClientToken,
            profiles = profiles
        )
    }
}
