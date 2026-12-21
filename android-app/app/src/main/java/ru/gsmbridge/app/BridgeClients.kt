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
import java.util.UUID
import java.util.concurrent.TimeUnit

class BridgeWsClient(
    private val config: BridgeConfig,
    private val onMessage: (type: String, payload: JSONObject) -> Unit,
    private val onStateChange: (connected: Boolean, detail: String) -> Unit
) {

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
            onStateChange(false, "URL or token not set")
            return
        }
        val req = Request.Builder()
            .url(config.wsUrl())
            .header("Authorization", "Bearer ${config.bearerToken}")
            .build()
        val prev: WebSocket?
        synchronized(wsLock) {
            prev = ws
            ws = client.newWebSocket(req, object : WebSocketListener() {
                private fun isCurrent(webSocket: WebSocket): Boolean = synchronized(wsLock) { ws === webSocket }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!isCurrent(webSocket)) return
                    isConnected = true
                    onStateChange(true, "WSS connected")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!isCurrent(webSocket)) return
                    runCatching {
                        val obj = JSONObject(text)
                        val type = obj.optString("type", "")
                        val payload = obj.optJSONObject("payload") ?: JSONObject()
                        if (type.isNotEmpty()) onMessage(type, payload)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!isCurrent(webSocket)) return
                    isConnected = false
                    onStateChange(false, "Closed ($code): $reason")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!isCurrent(webSocket)) return
                    isConnected = false
                    onStateChange(false, "WSS error: ${t.message}")
                }
            })
        }
        prev?.cancel()
    }

    fun send(type: String, payload: JSONObject): Boolean {
        val socket = ws ?: return false
        val env = JSONObject().apply {
            put("type", type)
            put("id", UUID.randomUUID().toString())
            put("ts", System.currentTimeMillis())
            put("payload", payload)
        }
        return socket.send(env.toString())
    }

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

/** Blind E2E WebSocket client for Cloudflare Workers + Durable Object + Realtime TURN. */
class CfE2eWsClient(
    private val config: BridgeConfig,
    private val onControl: (type: String, payload: JSONObject) -> Unit,
    private val onMessage: (type: String, payload: JSONObject) -> Unit,
    private val onStateChange: (connected: Boolean, detail: String) -> Unit
) {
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
            onStateChange(false, "Cloudflare Worker URL or secret not set")
            return
        }
        val req = Request.Builder()
            .url(config.cfWsUrl("/ws/bridge/phone"))
            .header("Authorization", "Bearer ${config.cfPhoneToken}")
            .build()
        val prev: WebSocket?
        synchronized(wsLock) {
            prev = ws
            ws = client.newWebSocket(req, object : WebSocketListener() {
                private fun isCurrent(socket: WebSocket): Boolean = synchronized(wsLock) { ws === socket }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!isCurrent(webSocket)) return
                    isConnected = true
                    onStateChange(true, "Cloudflare WSS+E2E online")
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
                    if (!isCurrent(webSocket)) return
                    isConnected = false
                    onStateChange(false, "Cloudflare closed ($code): $reason")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!isCurrent(webSocket)) return
                    isConnected = false
                    onStateChange(false, "Cloudflare error: ${t.message}")
                }
            })
        }
        prev?.cancel()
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
