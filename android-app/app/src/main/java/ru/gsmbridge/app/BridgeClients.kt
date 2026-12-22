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
        .build()
    private val wsLock = Any()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var closedByUser = false
    @Volatile var isConnected: Boolean = false
        private set

    fun connect() {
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
                prev = ws
                ws = client.newWebSocket(req, object : WebSocketListener() {
                    private fun isCurrent(socket: WebSocket): Boolean = synchronized(wsLock) { ws === socket }

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!isCurrent(webSocket)) return
                        isConnected = true
                        onStateChange(true, "$label WSS+E2E online")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!isCurrent(webSocket)) return
                        val ctrl = SharedHelpers.parseRelayControl(text)
                        if (ctrl != null) {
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
                        }
                        isConnected = false
                        onStateChange(false, "$label closed ($code): $reason")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        synchronized(wsLock) {
                            if (ws !== webSocket) return
                            ws = null
                        }
                        isConnected = false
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
        if (!isConnected) return false
        val sealed = MqttE2eCodec.sealEnvelope(e2eKey, "s2c", type, payload)
        return socket.send(String(sealed, Charsets.UTF_8))
    }

    fun requestIceRefresh(): Boolean {
        val socket = synchronized(wsLock) { ws } ?: return false
        return socket.send("""{"type":"relay.ice_request"}""")
    }

    fun hasActiveSocket(): Boolean = synchronized(wsLock) { ws != null }

    fun disconnect() {
        closedByUser = true
        isConnected = false
        val prev = synchronized(wsLock) { ws.also { ws = null } }
        prev?.close(1000, "stopped")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    fun shouldReconnect(): Boolean = !closedByUser
}
