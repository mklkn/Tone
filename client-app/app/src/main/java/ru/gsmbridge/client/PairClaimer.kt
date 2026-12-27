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
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exchanges a one-time 5-minute QR pairKey for the server's permanent key (off main thread). */
object PairClaimer {
    enum class ErrorCode {
        INVALID_P2P_ADDR,
        RESOLVE_FAILED,
        NON_TAILSCALE_P2P,
        SERVER_CLOSED_PAIRING,
        QR_USED_OR_EXPIRED,
        UNREACHABLE,
        TIMEOUT,
        EMPTY_RESPONSE
    }

    class PairClaimException(
        val code: ErrorCode,
        val detail: String = "",
        message: String
    ) : IllegalStateException(message)

    private const val CLAIM_TIMEOUT_SEC = 18L
    private const val MAX_MQTT_ATTEMPTS = 3
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun claim(payload: PairQrShared.PairPayload): Result<PairQr.PairGrant> = when (payload.mode) {
        "mqtt" -> claimOverMqtt(payload)
        "cf" -> claimOverRelay(payload, pathPrefix = "/ws/pair", label = "Cloudflare Worker")
        "vps" -> claimOverRelay(payload, pathPrefix = "/ws/bridge/pair", label = "VPS Relay")
        else -> claimOverP2p(payload)
    }

    private fun claimOverP2p(payload: PairQrShared.PairPayload): Result<PairQr.PairGrant> = runCatching {
        val (rawHost, port) = SharedHelpers.normalizeP2pHostPort(payload.addr)
            ?: throw PairClaimException(ErrorCode.INVALID_P2P_ADDR, message = "Invalid Tailscale server address")
        val host = rawHost.trim('[', ']')
        val resolvedIp = runCatching { InetAddress.getByName(host).hostAddress }.getOrNull()
            ?: throw PairClaimException(ErrorCode.RESOLVE_FAILED, message = "Could not resolve Tone Server address")
        if (!SharedHelpers.isTailscaleOrLoopback(resolvedIp)) {
            throw PairClaimException(ErrorCode.NON_TAILSCALE_P2P, message = "Direct P2P pairing is allowed only over Tailscale (100.64.0.0/10)")
        }
        val pinnedHost = if (':' in resolvedIp) "[$resolvedIp]" else resolvedIp
        val url = "ws://$pinnedHost:$port/"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${payload.pairKey}")
            .build()
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<PairQr.PairGrant>?>()
        val socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val env = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (env.optString("type") == "pair.grant") {
                    result.compareAndSet(null, PairQr.parseGrant(env.optJSONObject("payload") ?: JSONObject(), "p2p", payload.addr))
                    done.countDown()
                    webSocket.close(1000, "done")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                val ex = if (code == 1000 && reason == "pair_closed") {
                    PairClaimException(ErrorCode.SERVER_CLOSED_PAIRING, message = "Tone Server closed pairing — check connection and refresh QR")
                } else {
                    PairClaimException(ErrorCode.QR_USED_OR_EXPIRED, detail = "$code", message = "QR already used or expired (code $code)")
                }
                result.compareAndSet(null, Result.failure(ex))
                done.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                result.compareAndSet(
                    null,
                    Result.failure(PairClaimException(ErrorCode.QR_USED_OR_EXPIRED, detail = "$code", message = "QR already used or expired (code $code)"))
                )
                done.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val d = t.message ?: t.javaClass.simpleName
                result.compareAndSet(
                    null,
                    Result.failure(PairClaimException(ErrorCode.UNREACHABLE, detail = "Tone Server: $d", message = "Could not reach Tone Server: $d"))
                )
                done.countDown()
            }
        })
        try {
            if (!done.await(CLAIM_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                throw PairClaimException(ErrorCode.TIMEOUT, detail = "Tailscale", message = "Key exchange timed out — check that server is running and QR is valid")
            }
            result.get()?.getOrThrow() ?: throw PairClaimException(ErrorCode.EMPTY_RESPONSE, message = "Empty key-exchange response")
        } finally {
            socket.cancel()
        }
    }

    private fun claimOverMqtt(payload: PairQrShared.PairPayload): Result<PairQr.PairGrant> = runCatching {
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<PairQr.PairGrant>?>()
        val closed = AtomicBoolean(false)
        val failedAttempts = AtomicInteger(0)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val claimTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
        var tempClient: MqttE2eClient? = null
        tempClient = MqttE2eClient(
            role = "client",
            secret = payload.pairKey,
            customBrokerUrl = payload.mqttBroker,
            onMessage = { type, body ->
                if (type == "pair.grant") {
                    result.compareAndSet(null, PairQr.parseGrant(body, "mqtt", ""))
                    done.countDown()
                }
            },
            onStateChange = { ok, detail ->
                if (closed.get() || result.get() != null) return@MqttE2eClient
                if (ok) {
                    tempClient?.send("pair.claim", JSONObject())
                    claimTaskRef.getAndSet(null)?.cancel(false)
                    runCatching {
                        val task = scheduler.scheduleWithFixedDelay({
                            if (!closed.get() && result.get() == null && tempClient?.isConnected == true) {
                                tempClient?.send("pair.claim", JSONObject())
                            }
                        }, 2L, 2L, TimeUnit.SECONDS)
                        claimTaskRef.set(task)
                    }
                } else {
                    claimTaskRef.getAndSet(null)?.cancel(false)
                    val fatal = detail.contains("invalid broker URL", ignoreCase = true)
                    if (fatal || failedAttempts.incrementAndGet() >= MAX_MQTT_ATTEMPTS) {
                        result.compareAndSet(
                            null,
                            Result.failure(
                                PairClaimException(
                                    ErrorCode.UNREACHABLE,
                                    detail = "Tone Relay: $detail",
                                    message = "Could not reach Tone Relay: $detail"
                                )
                            )
                        )
                        done.countDown()
                    } else {
                        runCatching {
                            scheduler.schedule({
                                if (!closed.get() && result.get() == null) tempClient?.connect()
                            }, 400L, TimeUnit.MILLISECONDS)
                        }
                    }
                }
            },
            onLog = {},
            rotateOnFirstOpenFailure = true
        )
        try {
            tempClient.connect()
            if (!done.await(CLAIM_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                throw PairClaimException(ErrorCode.TIMEOUT, detail = "Tone Relay", message = "QR already used, expired, or Tone Server is offline (Tone Relay)")
            }
            result.get()?.getOrThrow() ?: throw PairClaimException(ErrorCode.EMPTY_RESPONSE, message = "Empty key-exchange response")
        } finally {
            closed.set(true)
            claimTaskRef.getAndSet(null)?.cancel(false)
            scheduler.shutdownNow()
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
        val socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val sealed = MqttE2eCodec.sealEnvelope(key, "c2s", "pair.claim", JSONObject())
                webSocket.send(String(sealed, Charsets.UTF_8))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val (type, body) = MqttE2eCodec.openEnvelope(
                    key, "s2c", replay, text.toByteArray(Charsets.UTF_8)
                ) ?: return
                if (type == "pair.grant") {
                    result.compareAndSet(null, PairQr.parseGrant(body, payload.mode, payload.addr))
                    done.countDown()
                    webSocket.close(1000, "done")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                val ex = if (code == 1000 && reason == "pair_closed") {
                    PairClaimException(ErrorCode.SERVER_CLOSED_PAIRING, message = "Tone Server closed pairing — check connection and refresh QR")
                } else {
                    PairClaimException(ErrorCode.QR_USED_OR_EXPIRED, detail = "$code", message = "QR already used or expired (code $code)")
                }
                result.compareAndSet(null, Result.failure(ex))
                done.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                result.compareAndSet(
                    null,
                    Result.failure(PairClaimException(ErrorCode.QR_USED_OR_EXPIRED, detail = "$code", message = "QR already used or expired (code $code)"))
                )
                done.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val ex = if (code == 410) {
                    PairClaimException(ErrorCode.QR_USED_OR_EXPIRED, detail = "410", message = "QR already used, expired, or Tone Server did not open pairing")
                } else {
                    val d = t.message ?: t.javaClass.simpleName
                    PairClaimException(ErrorCode.UNREACHABLE, detail = "$label: $d", message = "Could not reach $label: $d")
                }
                result.compareAndSet(null, Result.failure(ex))
                done.countDown()
            }
        })
        try {
            if (!done.await(CLAIM_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                throw PairClaimException(ErrorCode.TIMEOUT, detail = label, message = "Key exchange timed out ($label) — check that server is running")
            }
            result.get()?.getOrThrow() ?: throw PairClaimException(ErrorCode.EMPTY_RESPONSE, message = "Empty key-exchange response")
        } finally {
            socket.cancel()
        }
    }
}
