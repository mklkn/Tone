package ru.gsmbridge.shared

import org.json.JSONObject

/** Shared v2 one-time pairing QR payload & parser used by both Tone Server and Tone Client. */
object PairQrShared {
    const val QR_TTL_MS = 5 * 60_000L

    enum class ErrorCode {
        OUTDATED_QR,
        UNKNOWN_MODE,
        MISSING_EXP,
        MISSING_ADDR,
        MISSING_KEY
    }

    class ParseException(val code: ErrorCode, message: String) : IllegalStateException(message)

    data class PairPayload(
        val mode: String,
        val addr: String,
        val pairKey: String,
        val mqttBroker: String,
        val expMs: Long
    )

    @Suppress("UNUSED_PARAMETER")
    fun parseJson(raw: String, nowMs: Long = System.currentTimeMillis()): Result<PairPayload> = runCatching {
        val o = JSONObject(raw.trim())
        if (o.optInt("v", 0) != 2) throw ParseException(ErrorCode.OUTDATED_QR, "Outdated QR — refresh QR on Tone Server")
        val mode = o.optString("m").trim()
        if (mode !in setOf("p2p", "mqtt", "vps", "cf")) throw ParseException(ErrorCode.UNKNOWN_MODE, "Unknown mode in QR")
        val exp = o.optLong("exp", 0L)
        if (exp <= 0L) throw ParseException(ErrorCode.MISSING_EXP, "QR missing expiration timestamp")
        val addr = o.optString("a").trim()
        val pairKey = o.optString("pk").trim()
        if ((mode == "p2p" || mode == "vps" || mode == "cf") && addr.isEmpty()) {
            throw ParseException(ErrorCode.MISSING_ADDR, "QR missing server address")
        }
        if (pairKey.isEmpty()) throw ParseException(ErrorCode.MISSING_KEY, "QR missing one-time key")
        PairPayload(
            mode = mode,
            addr = addr,
            pairKey = pairKey,
            mqttBroker = o.optString("b").trim(),
            expMs = exp
        )
    }
}
