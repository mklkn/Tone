package ru.gsmbridge.app

import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import ru.gsmbridge.shared.SharedHelpers
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Lightweight RFC 6455 WebSocket server embedded in Tone Server for direct Tailscale P2P.
 * Speaks a JSON envelope {type, id, ts, payload} compatible with VPS/Cloudflare/MQTT relays.
 */
class P2pWsServer(
    port: Int,
    private val expectedToken: String,
    private val onClientMessage: (type: String, payload: JSONObject) -> Unit,
    private val onClientCountChange: (count: Int) -> Unit,
    private val onLog: (String) -> Unit,
    private val onPairRedeem: ((candidatePairKey: String) -> JSONObject?)? = null,
    private val onStarted: (() -> Unit)? = null,
    private val onFatalError: ((Exception) -> Unit)? = null
) : WebSocketServer(InetSocketAddress(port)) {

    private val authedClients = CopyOnWriteArraySet<WebSocket>()

    init {
        isReuseAddr = true
        connectionLostTimeout = 5
    }

    override fun onStart() {
        onLog("P2P WS listening on port $port")
        onStarted?.invoke()
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val remoteIp = conn.remoteSocketAddress?.address?.hostAddress ?: ""
        val localAddr = conn.localSocketAddress?.address
        if (!isTailscaleOrLoopback(remoteIp) || !isAllowedLocalAddress(localAddr)) {
            onLog("P2P WS: rejected non-Tailscale address ($remoteIp on ${localAddr?.hostAddress ?: "?"})")
            conn.close(4403, "tailscale_only")
            return
        }
        val header = handshake.getFieldValue("Authorization") ?: ""
        val provided = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""

        if (!constantTimeEquals(provided, expectedToken)) {
            val grant = onPairRedeem?.invoke(provided)
            if (grant != null) {
                runCatching { conn.send(wrap("pair.grant", grant)) }
                conn.close(1000, "paired")
                onLog("P2P WS: client claimed key via one-time QR")
                return
            }
            onLog("P2P WS: client rejected (invalid token)")
            conn.close(4401, "unauthorized")
            return
        }
        authedClients.add(conn)
        onLog("P2P WS: client connected (${conn.remoteSocketAddress?.address?.hostAddress})")
        onClientCountChange(authedClients.size)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        if (conn !in authedClients) return
        if (message.length > 65536) return
        runCatching {
            val obj = JSONObject(message)
            val type = obj.optString("type", "")
            val payload = obj.optJSONObject("payload") ?: JSONObject()
            if (type == "ping") {
                val pong = JSONObject()
                val probeId = payload.optString("probe_id")
                if (probeId.isNotBlank()) pong.put("probe_id", probeId)
                conn.send(wrap("pong", pong))
            } else if (type.isNotEmpty()) {
                onClientMessage(type, payload)
            }
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        if (authedClients.remove(conn)) {
            onLog("P2P WS: client disconnected ($code)")
            onClientCountChange(authedClients.size)
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        onLog("P2P WS err: ${ex.message}")
        if (conn == null) onFatalError?.invoke(ex)
    }

    fun sendToClients(type: String, payload: JSONObject): Boolean {
        val text = wrap(type, payload)
        var sent = false
        for (c in authedClients) {
            if (c.isOpen) {
                runCatching {
                    c.send(text)
                    sent = true
                }
            }
        }
        return sent
    }

    fun hasClients(): Boolean = authedClients.any { it.isOpen }

    private fun wrap(type: String, payload: JSONObject): String = JSONObject().apply {
        put("type", type)
        put("id", UUID.randomUUID().toString())
        put("ts", System.currentTimeMillis())
        put("payload", payload)
    }.toString()

    companion object {
        internal fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            return MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8)
            )
        }

        internal fun isTailscaleOrLoopback(rawIp: String): Boolean = SharedHelpers.isTailscaleOrLoopback(rawIp)

        internal fun isAllowedLocalAddress(localAddr: InetAddress?): Boolean {
            if (localAddr == null) return false
            if (localAddr.isLoopbackAddress) return true
            val ifaceName = runCatching { NetworkInterface.getByInetAddress(localAddr)?.name }.getOrNull()
            return SharedHelpers.isTailscaleInterfaceName(ifaceName)
        }
    }
}
