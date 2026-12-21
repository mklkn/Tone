package ru.gsmbridge.shared

import org.json.JSONObject

/** Shared v2 one-time pairing QR payload & parser used by both Tone Server and Tone Client. */
object PairQrShared {
    const val QR_TTL_MS = 5 * 60_000L

    data class PairPayload(
        val mode: String,
        val addr: String,
        val pairKey: String,
        val mqttBroker: String,
        val expMs: Long
    )

    fun parseJson(raw: String, nowMs: Long = System.currentTimeMillis()): Result<PairPayload> = runCatching {
        val o = JSONObject(raw.trim())
        if (o.optInt("v", 0) != 2) error("Outdated QR — refresh QR on Tone Server (v0.5.1+)")
        val mode = o.optString("m").trim()
        if (mode !in setOf("p2p", "mqtt", "vps", "cf")) error("Unknown mode in QR")
        val exp = o.optLong("exp", 0L)
        if (exp <= 0L) error("QR missing expiration timestamp")
        if (mode == "vps" && nowMs > exp) error("QR expired (5 min)")
        val addr = o.optString("a").trim()
        val pairKey = o.optString("pk").trim()
        if ((mode == "p2p" || mode == "vps" || mode == "cf") && addr.isEmpty()) error("QR missing server address")
        if ((mode == "p2p" || mode == "mqtt" || mode == "cf") && pairKey.isEmpty()) error("QR missing one-time key")
        PairPayload(
            mode = mode,
            addr = addr,
            pairKey = pairKey,
            mqttBroker = o.optString("b").trim(),
            expMs = exp
        )
    }
}
