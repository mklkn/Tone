package ru.gsmbridge.client

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.PairQrShared
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Exchanges a one-time 5-minute QR pairKey for the server's permanent key (off main thread). */
object PairClaimer {
    private const val CLAIM_TIMEOUT_SEC = 18L
    private val p2pHttp = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).build()

    fun claim(payload: PairQrShared.PairPayload): Result<PairQr.PairGrant> = when (payload.mode) {
        "mqtt" -> claimOverMqtt(payload)
        "cf" -> claimOverRelay(payload, pathPrefix = "/ws/pair", label = "Cloudflare Worker")
        "vps" -> claimOverRelay(payload, pathPrefix = "/ws/bridge/pair", label = "VPS Relay")
        else -> claimOverP2p(payload)
    }

    private fun claimOverP2p(payload: PairQrShared.PairPayload): Result<PairQr.PairGrant> = runCatching {
        val url = ClientLogic.buildWsUrl("p2p", payload.addr)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${payload.pairKey}")
            .build()
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<PairQr.PairGrant>?>()
        val socket = p2pHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val env = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (env.optString("type") == "pair.grant") {
                    result.set(PairQr.parseGrant(env.optJSONObject("payload") ?: JSONObject(), "p2p", payload.addr))
                    done.countDown()
                    webSocket.close(1000, "done")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                if (result.get() == null) {
                    val msg = if (code == 1000 && reason == "pair_closed") {
                        "Tone Server closed pairing — check connection and refresh QR"
                    } else {
                        "QR already used or expired (code $code)"
                    }
                    result.set(Result.failure(IllegalStateException(msg)))
                    done.countDown()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (result.get() == null) {
                    result.set(Result.failure(IllegalStateException("QR already used or expired (code $code)")))
                    done.countDown()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (result.get() == null) {
                    result.set(Result.failure(IllegalStateException("Could not reach Tone Server: ${t.message}")))
                    done.countDown()
                }
            }
        })
        try {
            if (!done.await(CLAIM_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                error("Key exchange timed out — check that server is running and QR is valid")
            }
            result.get()?.getOrThrow() ?: error("Empty key-exchange response")
        } finally {
            socket.cancel()
        }
    }

    private fun claimOverMqtt(payload: PairQrShared.PairPayload): Result<PairQr.PairGrant> = runCatching {
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<PairQr.PairGrant>?>()
        val retriedBackup = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        var tempClient: MqttE2eClient? = null
        tempClient = MqttE2eClient(
            role = "client",
            secret = payload.pairKey,
            customBrokerUrl = payload.mqttBroker,
            onMessage = { type, body ->
                if (type == "pair.grant") {
                    result.set(PairQr.parseGrant(body, "mqtt", ""))
                    done.countDown()
                }
            },
            onStateChange = { ok, _ ->
                if (ok) {
                    tempClient?.send("pair.claim", JSONObject())
                } else if (result.get() == null && !closed.get() && payload.mqttBroker.isBlank() && retriedBackup.compareAndSet(false, true)) {
                    Thread {
                        runCatching { Thread.sleep(400) }
                        if (!closed.get() && result.get() == null) tempClient?.connect()
                    }.start()
                }
            },
            onLog = {}
        )
        try {
            tempClient.connect()
            if (!done.await(CLAIM_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                error("QR already used, expired, or Tone Server is offline (MQTT)")
            }
            result.get()?.getOrThrow() ?: error("Empty key-exchange response")
        } finally {
            closed.set(true)
            tempClient.disconnect()
        }
    }

    private fun claimOverRelay(
        payload: PairQrShared.PairPayload,
        pathPrefix: String,
        label: String
    ): Result<PairQr.PairGrant> = runCatching {
        val room = MqttE2eCodec.topicId(payload.pairKey)
        val key = MqttE2eCodec.deriveKey(payload.pairKey)
        val replay = ReplayGuard()
        val url = SharedHelpers.buildRelayWsUrl(payload.addr, "$pathPrefix?room=$room&role=client")
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<PairQr.PairGrant>?>()
        val socket = p2pHttp.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val sealed = MqttE2eCodec.sealEnvelope(key, "c2s", "pair.claim", JSONObject())
                webSocket.send(String(sealed, Charsets.UTF_8))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val (type, body) = MqttE2eCodec.openEnvelope(
                    key, "s2c", replay, text.toByteArray(Charsets.UTF_8)
                ) ?: return
                if (type == "pair.grant") {
                    result.set(PairQr.parseGrant(body, payload.mode, payload.addr))
                    done.countDown()
                    webSocket.close(1000, "done")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                if (result.get() == null) {
                    val msg = if (code == 1000 && reason == "pair_closed") {
                        "Tone Server closed pairing — check connection and refresh QR"
                    } else {
                        "QR already used or expired (code $code)"
                    }
                    result.set(Result.failure(IllegalStateException(msg)))
                    done.countDown()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (result.get() == null) {
                    result.set(Result.failure(IllegalStateException("QR already used or expired (code $code)")))
                    done.countDown()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (result.get() == null) {
                    val code = response?.code
                    val msg = if (code == 410) "QR already used, expired, or Tone Server did not open pairing"
                    else "Could not reach $label: ${t.message}"
                    result.set(Result.failure(IllegalStateException(msg)))
                    done.countDown()
                }
            }
        })
        try {
            if (!done.await(CLAIM_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                error("Key exchange timed out ($label) — check that server is running")
            }
            result.get()?.getOrThrow() ?: error("Empty key-exchange response")
        } finally {
            socket.cancel()
        }
    }
}
