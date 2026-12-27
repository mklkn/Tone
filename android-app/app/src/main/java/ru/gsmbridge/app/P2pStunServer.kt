package ru.gsmbridge.app

import ru.gsmbridge.shared.SharedHelpers
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Minimal RFC 5389 UDP STUN Binding responder bound to the P2P port.
 * Responds strictly to Tailscale / loopback peers so Android libwebrtc can gather a working
 * unbound (0.0.0.0) UDP candidate traversing Tailscale's VpnService tun0 without relying on
 * external STUN servers.
 */
class P2pStunServer(
    val listenPort: Int,
    private val onLog: (String) -> Unit = {}
) {
    @Volatile private var running = false
    @Volatile private var socket: DatagramSocket? = null
    @Volatile var boundPort: Int = -1
        private set
    private var readyLatch = CountDownLatch(1)
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        boundPort = -1
        readyLatch = CountDownLatch(1)
        val latch = readyLatch
        val targetPort = listenPort
        val t = Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(targetPort))
                }
                socket = sock
                boundPort = sock.localPort
                latch.countDown()
                onLog("P2P STUN listening on UDP :${sock.localPort}")
                val buf = ByteArray(512)
                val packet = DatagramPacket(buf, buf.size)
                while (running && !sock.isClosed) {
                    packet.length = buf.size
                    sock.receive(packet)
                    val remote = packet.address ?: continue
                    val remoteIp = remote.hostAddress ?: continue
                    if (!SharedHelpers.isTailscaleOrLoopback(remoteIp)) continue
                    val resp = buildBindingResponse(packet.data, packet.length, remote, packet.port) ?: continue
                    runCatching {
                        sock.send(DatagramPacket(resp, resp.size, remote, packet.port))
                    }.onFailure { err ->
                        if (running) onLog("P2P STUN send err: ${err.message}")
                    }
                }
            } catch (e: SocketException) {
                if (running) onLog("P2P STUN socket err: ${e.message}")
            } catch (e: Exception) {
                if (running) onLog("P2P STUN err: ${e.message}")
            } finally {
                latch.countDown()
                runCatching { sock?.close() }
                if (socket === sock) socket = null
                running = false
            }
        }, "tone-p2p-stun").apply { isDaemon = true }
        thread = t
        t.start()
    }

    internal fun awaitBoundPort(timeoutMs: Long = 2_000L): Int {
        readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return boundPort
    }

    fun stop() {
        running = false
        val sock = socket
        socket = null
        runCatching { sock?.close() }
        thread?.interrupt()
        thread = null
    }

    companion object {
        private const val STUN_HEADER_LEN = 20
        private const val MSG_BINDING_REQUEST = 0x0001
        private const val MSG_BINDING_RESPONSE = 0x0101
        private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020
        private val MAGIC_COOKIE = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)

        /**
         * Parses an RFC 5389 STUN Binding Request and builds a Binding Success Response containing
         * XOR-MAPPED-ADDRESS for IPv4 or IPv6, or returns null for non-STUN / non-Binding packets.
         */
        internal fun buildBindingResponse(
            request: ByteArray,
            length: Int,
            remoteAddress: InetAddress,
            remotePort: Int
        ): ByteArray? {
            if (length < STUN_HEADER_LEN || request.size < length) return null
            val msgType = ((request[0].toInt() and 0xFF) shl 8) or (request[1].toInt() and 0xFF)
            if (msgType != MSG_BINDING_REQUEST) return null
            for (i in 0 until 4) {
                if (request[4 + i] != MAGIC_COOKIE[i]) return null
            }
            if (remotePort !in 1..65535) return null

            val addrBytes = remoteAddress.address
            val isV4 = remoteAddress is Inet4Address && addrBytes.size == 4
            val isV6 = remoteAddress is Inet6Address && addrBytes.size == 16
            if (!isV4 && !isV6) return null

            val attrValueLen = if (isV4) 8 else 20
            val bodyLen = 4 + attrValueLen
            val out = ByteArray(STUN_HEADER_LEN + bodyLen)

            // STUN Header
            out[0] = ((MSG_BINDING_RESPONSE ushr 8) and 0xFF).toByte()
            out[1] = (MSG_BINDING_RESPONSE and 0xFF).toByte()
            out[2] = ((bodyLen ushr 8) and 0xFF).toByte()
            out[3] = (bodyLen and 0xFF).toByte()
            System.arraycopy(MAGIC_COOKIE, 0, out, 4, 4)
            System.arraycopy(request, 8, out, 8, 12) // Transaction ID

            // XOR-MAPPED-ADDRESS attribute
            var p = STUN_HEADER_LEN
            out[p++] = ((ATTR_XOR_MAPPED_ADDRESS ushr 8) and 0xFF).toByte()
            out[p++] = (ATTR_XOR_MAPPED_ADDRESS and 0xFF).toByte()
            out[p++] = ((attrValueLen ushr 8) and 0xFF).toByte()
            out[p++] = (attrValueLen and 0xFF).toByte()
            out[p++] = 0x00 // reserved
            out[p++] = if (isV4) 0x01 else 0x02

            val xPort = remotePort xor 0x2112
            out[p++] = ((xPort ushr 8) and 0xFF).toByte()
            out[p++] = (xPort and 0xFF).toByte()

            if (isV4) {
                for (i in 0 until 4) {
                    out[p++] = (addrBytes[i].toInt() xor MAGIC_COOKIE[i].toInt()).toByte()
                }
            } else {
                for (i in 0 until 4) {
                    out[p++] = (addrBytes[i].toInt() xor MAGIC_COOKIE[i].toInt()).toByte()
                }
                for (i in 0 until 12) {
                    out[p++] = (addrBytes[4 + i].toInt() xor request[8 + i].toInt()).toByte()
                }
            }
            return out
        }
    }
}
