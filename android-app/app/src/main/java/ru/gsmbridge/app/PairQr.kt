package ru.gsmbridge.app

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import ru.gsmbridge.shared.PairQrShared

/** Compact one-time 5-minute pairing payload (never embeds the permanent bearerToken). */
object PairQr {
    const val QR_TTL_MS = PairQrShared.QR_TTL_MS
    fun parseJson(raw: String, nowMs: Long = System.currentTimeMillis()) = PairQrShared.parseJson(raw, nowMs)

    class OneTimePairStore {
        private data class Session(
            val key: String,
            val mode: String,
            val expiresAtMs: Long,
            var used: Boolean = false
        )

        @Volatile private var active: Session? = null

        @Synchronized
        fun create(key: String, mode: String, nowMs: Long = System.currentTimeMillis()): Long {
            val exp = nowMs + QR_TTL_MS
            active = Session(key = key, mode = mode, expiresAtMs = exp, used = false)
            return exp
        }

        /** Atomically validates & burns the pairing key so it can only ever succeed once. */
        @Synchronized
        fun redeem(candidate: String, mode: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            val s = active ?: return false
            if (s.used || s.mode != mode || nowMs > s.expiresAtMs) {
                if (nowMs > s.expiresAtMs) active = null
                return false
            }
            if (!P2pWsServer.constantTimeEquals(candidate, s.key)) return false
            s.used = true
            active = null
            return true
        }

        @Synchronized
        fun clear() {
            active = null
        }
    }

    fun buildJson(
        mode: String,
        p2pAddr: String,
        vpsUrl: String,
        pairKey: String,
        mqttBroker: String,
        cfWorkerUrl: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): Pair<String, Long> {
        val exp = nowMs + QR_TTL_MS
        val obj = JSONObject().apply {
            put("v", 2)
            put("m", mode)
            put("exp", exp)
            when (mode) {
                "p2p" -> {
                    put("a", p2pAddr.trim())
                    put("pk", pairKey.trim())
                }
                "mqtt" -> {
                    put("pk", pairKey.trim())
                    if (mqttBroker.isNotBlank()) put("b", mqttBroker.trim())
                }
                "cf" -> {
                    put("a", cfWorkerUrl.trim().trimEnd('/'))
                    put("pk", pairKey.trim())
                }
                "vps" -> {
                    // Never leak the phone bearer token into a client QR (VPS uses separate tokens).
                    put("a", vpsUrl.trim())
                }
            }
        }
        return obj.toString() to exp
    }

    fun renderQrBitmap(content: String, sizePx: Int = 560): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 2,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }
}
