package ru.gsmbridge.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import java.util.concurrent.TimeUnit

/** Blind E2E WebSocket client for Cloudflare Workers and self-hosted VPS relays. */
class CfE2eWsClient(
    private val config: BridgeConfig,
    private val onControl: (type: String, payload: JSONObject) -> Unit,
    private val onMessage: (type: String, payload: JSONObject) -> Unit,
    private val onStateChange: (connected: Boolean, detail: String) -> Unit,
    private val mode: String = config.mode,
    private val onLog: ((String) -> Unit)? = null
) {
    private val isVps = mode == "vps"
    private val label = if (isVps) "VPS" else "Cloudflare"
    private val e2eKey = MqttE2eCodec.deriveKey(config.bearerToken)
    private val replay = ReplayGuard()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val wsLock = Any()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var closedByUser = false
    @Volatile private var disposed = false
    @Volatile var isConnected: Boolean = false
        private set

    fun connect() {
        if (disposed) return
        closedByUser = false
        if (!config.isConfigured()) {
            onStateChange(false, "$label URL or token not set")
            return
        }
        val wsUrl = if (isVps) {
            SharedHelpers.buildRelayWsUrl(config.serverBaseUrl, "/ws/bridge/phone")
        } else {
            config.cfWsUrl("/ws/bridge/phone")
        }
        val phoneToken = if (isVps) config.vpsPhoneToken else config.cfPhoneToken
        if (wsUrl.isBlank() || phoneToken.isBlank()) {
            onLog?.invoke("$label invalid URL or token")
            onStateChange(false, "invalid URL or token")
            return
        }
        val req = runCatching {
            Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer $phoneToken")
                .build()
        }.getOrElse { err ->
            onLog?.invoke("$label invalid URL or token: ${err.message}")
            onStateChange(false, "invalid URL or token")
            return
        }
        var prev: WebSocket? = null
        val created = runCatching {
            synchronized(wsLock) {
                if (disposed) return
                prev = ws
                ws = null
                isConnected = false
                ws = client.newWebSocket(req, object : WebSocketListener() {
                    private var welcomeSeen = false
                    private fun isCurrent(socket: WebSocket): Boolean = synchronized(wsLock) { ws === socket }

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val opened = synchronized(wsLock) {
                            if (ws !== webSocket || disposed) false
                            else {
                                isConnected = true
                                true
                            }
                        }
                        if (opened) onStateChange(true, "$label WSS+E2E online")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!isCurrent(webSocket)) return
                        val ctrl = SharedHelpers.parseRelayControl(text)
                        if (ctrl != null) {
                            if (ctrl.first == "relay.welcome") {
                                if (welcomeSeen) return
                                welcomeSeen = true
                            }
                            onControl(ctrl.first, ctrl.second)
                            return
                        }
                        val (type, payload) = MqttE2eCodec.openEnvelope(
                            e2eKey, "c2s", replay, text.toByteArray(Charsets.UTF_8)
                        ) ?: return
                        onMessage(type, payload)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        synchronized(wsLock) {
                            if (ws !== webSocket) return
                            ws = null
                            isConnected = false
                        }
                        onStateChange(false, "$label closed ($code): $reason")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        synchronized(wsLock) {
                            if (ws !== webSocket) return
                            ws = null
                            isConnected = false
                        }
                        onStateChange(false, "$label error: ${t.message}")
                    }
                })
            }
        }
        prev?.cancel()
        created.onFailure { err ->
            isConnected = false
            onLog?.invoke("$label connect failed: ${err.message}")
            onStateChange(false, "invalid URL or token")
        }
    }

    fun send(type: String, payload: JSONObject): Boolean {
        val socket = synchronized(wsLock) { ws } ?: return false
        if (!isConnected || disposed) return false
        val sealed = MqttE2eCodec.sealEnvelope(e2eKey, "s2c", type, payload)
        return socket.send(String(sealed, Charsets.UTF_8))
    }

    fun sendControl(type: String): Boolean {
        val socket = synchronized(wsLock) { ws } ?: return false
        if (!isConnected || disposed) return false
        return socket.send(JSONObject().put("type", type).toString())
    }

    fun requestIceRefresh(): Boolean = sendControl("relay.ice_request")

    fun hasActiveSocket(): Boolean = synchronized(wsLock) { ws != null }

    fun disconnect() {
        closedByUser = true
        disposed = true
        val wasConnected: Boolean
        val prev: WebSocket?
        synchronized(wsLock) {
            wasConnected = isConnected
            isConnected = false
            prev = ws
            ws = null
        }
        if (!wasConnected) prev?.cancel() else prev?.close(1000, "stopped")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    fun shouldReconnect(): Boolean = !closedByUser && !disposed

    companion object {
        /**
         * One-shot non-disruptive relay verification: connects to /ws/bridge/phone with [phoneToken],
         * waits for relay.welcome, extracts client_token, and immediately closes the probe socket.
         */
        fun probeRelayWelcome(
            mode: String,
            baseUrl: String,
            phoneToken: String,
            timeoutMs: Long = 10_000L
        ): Pair<String?, String> {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val cleanTok = phoneToken.trim()
            if (cleanUrl.isBlank() || cleanTok.isBlank()) return null to "empty_url_or_token"
            val wsUrl = SharedHelpers.buildRelayWsUrl(cleanUrl, "/ws/bridge/phone")
            if (wsUrl.isBlank()) return null to "invalid_url"
            val req = runCatching {
                Request.Builder()
                    .url(wsUrl)
                    .header("Authorization", "Bearer $cleanTok")
                    .build()
            }.getOrElse { return null to "invalid_url" }

            val http = OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val latch = java.util.concurrent.CountDownLatch(1)
            val resultRef = java.util.concurrent.atomic.AtomicReference<Pair<String?, String>?>(null)
            var probeWs: WebSocket? = null
            try {
                probeWs = http.newWebSocket(req, object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val ctrl = SharedHelpers.parseRelayControl(text) ?: return
                        if (ctrl.first == "relay.welcome") {
                            val ct = ctrl.second.optString("client_token").trim()
                            val res = if (ct.isNotBlank()) ct to "ok" else null to "missing_client_token"
                            resultRef.compareAndSet(null, res)
                            runCatching { webSocket.close(1000, "probe_done") }
                            latch.countDown()
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        resultRef.compareAndSet(null, null to "closed_${code}${if (reason.isNotBlank()) ":$reason" else ""}")
                        runCatching { webSocket.close(code, reason) }
                        latch.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        resultRef.compareAndSet(null, null to "closed_${code}${if (reason.isNotBlank()) ":$reason" else ""}")
                        latch.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val detail = if (response != null) "http_${response.code}" else (t.message?.take(60) ?: "connect_error")
                        resultRef.compareAndSet(null, null to detail)
                        latch.countDown()
                    }
                })
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                return resultRef.get() ?: (null to "timeout")
            } catch (t: Throwable) {
                return null to (t.message?.take(60) ?: "probe_error")
            } finally {
                runCatching { probeWs?.cancel() }
                runCatching { http.dispatcher.executorService.shutdown() }
                runCatching { http.connectionPool.evictAll() }
            }
        }
    }
}
