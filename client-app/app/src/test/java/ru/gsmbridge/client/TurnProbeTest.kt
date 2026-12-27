package ru.gsmbridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.TurnProbe
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TurnProbeTest {

    private fun buildError401(txId: ByteArray, realm: String, nonce: String): ByteArray {
        val attrs = ByteArrayOutputStream()
        TurnProbe.writeAttr(attrs, 0x0009, byteArrayOf(0, 0, 4, 1))
        TurnProbe.writeAttr(attrs, 0x0014, realm.toByteArray(Charsets.UTF_8))
        TurnProbe.writeAttr(attrs, 0x0015, nonce.toByteArray(Charsets.UTF_8))
        val body = attrs.toByteArray()
        val hdr = ByteBuffer.allocate(20).apply {
            putShort(0x0113.toShort())
            putShort(body.size.toShort())
            putInt(0x2112A442)
            put(txId, 0, 12)
        }.array()
        return hdr + body
    }

    private fun buildAllocateSuccess(txId: ByteArray): ByteArray {
        val attrs = ByteArrayOutputStream()
        TurnProbe.writeAttr(attrs, 0x000D, byteArrayOf(0, 0, 2, 0x58))
        val body = attrs.toByteArray()
        val hdr = ByteBuffer.allocate(20).apply {
            putShort(0x0103.toShort())
            putShort(body.size.toShort())
            putInt(0x2112A442)
            put(txId, 0, 12)
        }.array()
        return hdr + body
    }

    private fun verifyMessageIntegrity(pkt: ByteArray, expectedUser: String, realm: String, expectedPass: String): Boolean {
        val len = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        var pos = 20
        val end = 20 + len
        while (pos + 4 <= end) {
            val aType = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
            val aLen = ((pkt[pos + 2].toInt() and 0xFF) shl 8) or (pkt[pos + 3].toInt() and 0xFF)
            if (aType == 0x0008 && aLen == 20 && pos + 24 <= end) {
                val provided = pkt.copyOfRange(pos + 4, pos + 24)
                val prefix = pkt.copyOfRange(0, pos)
                val key = TurnProbe.computeLongTermKey(expectedUser, realm, expectedPass)
                val expected = TurnProbe.computeHmacSha1(key, prefix)
                return provided.contentEquals(expected)
            }
            pos += 4 + ((aLen + 3) and 0xFFFC)
        }
        return false
    }

    @Test
    fun parseTurnUrl_handlesUdpTcpTlsAndInvalid() {
        val u1 = TurnProbe.parseTurnUrl("turn:turn.example.com:3478")!!
        assertEquals("turn", u1.scheme)
        assertEquals("turn.example.com", u1.host)
        assertEquals(3478, u1.port)
        assertEquals("auto", u1.transport)

        val u2 = TurnProbe.parseTurnUrl("turn:1.2.3.4:443?transport=tcp")!!
        assertEquals("tcp", u2.transport)
        assertEquals(443, u2.port)

        val u3 = TurnProbe.parseTurnUrl("turns:turn.cloudflare.com:5349?transport=tcp")!!
        assertEquals("tls", u3.transport)
        assertEquals(5349, u3.port)

        assertEquals(null, TurnProbe.parseTurnUrl("https://not-a-turn.example"))
        assertEquals(null, TurnProbe.parseTurnUrl("stun:stun.example.com:3478"))
        assertEquals(null, TurnProbe.parseTurnUrl("turn://turn.example.com:3478"))
        assertEquals(null, TurnProbe.parseTurnUrl("turn:turn.example.com:99999"))
        assertEquals(null, TurnProbe.parseTurnUrl("turn:turn.example.com:0"))
        assertEquals(null, TurnProbe.parseTurnUrl("turn:turn.example.com:abc"))
    }

    @Test
    fun probeTls_failsCleanlyOnPlaintextServerWithoutLeaking() {
        val ss = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val server = Thread {
            ss.soTimeout = 3_000
            runCatching {
                ss.accept().use { client ->
                    client.getOutputStream().write("NOT-TLS\r\n".toByteArray())
                    client.getOutputStream().flush()
                }
            }
        }.apply { start() }
        try {
            val res = TurnProbe.probe("turns:127.0.0.1:${ss.localPort}", "u", "p", timeoutMs = 1_500)
            assertFalse(res.ok)
            assertEquals("tls", res.transport)
        } finally {
            ss.close()
            server.join(2_000)
        }
    }

    @Test
    fun probeUdp_succeedsWithValidLongTermAuthAndRejectsBadPassword() {
        val realm = "tone.test"
        val nonce = "n1234567890"
        val sock = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val ready = CountDownLatch(1)
        val server = Thread {
            sock.soTimeout = 4_000
            ready.countDown()
            val buf = ByteArray(2048)
            var handled = 0
            while (handled < 6) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: Throwable) {
                    break
                }
                val data = buf.copyOf(pkt.length)
                val parsed = TurnProbe.parseStunMessage(data) ?: continue
                handled++
                if (parsed.type == 0x0004) continue // Refresh(0) cleanup
                val reply = if (verifyMessageIntegrity(data, "alice", realm, "s3cr3t")) {
                    buildAllocateSuccess(parsed.txId)
                } else {
                    buildError401(parsed.txId, realm, nonce)
                }
                sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
            }
        }
        server.start()
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        try {
            val okRes = TurnProbe.probe("turn:127.0.0.1:${sock.localPort}?transport=udp", "alice", "s3cr3t", timeoutMs = 2_000)
            assertTrue("Expected ok=true but got $okRes", okRes.ok)
            assertEquals("udp", okRes.transport)
            assertTrue(okRes.rttMs >= 1L)

            val badRes = TurnProbe.probe("turn:127.0.0.1:${sock.localPort}?transport=udp", "alice", "wrongpass", timeoutMs = 2_000)
            assertFalse(badRes.ok)
            assertEquals("auth_failed_401", badRes.detail)
        } finally {
            sock.close()
            server.join(2_000)
        }
    }

    @Test
    fun probeTcp_succeedsWithValidLongTermAuth() {
        val realm = "tone.tcp"
        val nonce = "tcp-nonce-42"
        val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val server = Thread {
            ss.soTimeout = 4_000
            runCatching {
                ss.accept().use { client ->
                    client.soTimeout = 3_000
                    val inp = DataInputStream(client.getInputStream())
                    val out = client.getOutputStream()
                    repeat(3) {
                        val hdr = ByteArray(20)
                        inp.readFully(hdr)
                        val len = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
                        val body = ByteArray(len)
                        if (len > 0) inp.readFully(body)
                        val pkt = hdr + body
                        val parsed = TurnProbe.parseStunMessage(pkt) ?: return@use
                        if (parsed.type == 0x0004) return@use
                        val reply = if (verifyMessageIntegrity(pkt, "bob", realm, "pass99")) {
                            buildAllocateSuccess(parsed.txId)
                        } else {
                            buildError401(parsed.txId, realm, nonce)
                        }
                        out.write(reply)
                        out.flush()
                    }
                }
            }
        }
        server.start()
        try {
            val okRes = TurnProbe.probe("turn:127.0.0.1:${ss.localPort}?transport=tcp", "bob", "pass99", timeoutMs = 2_000)
            assertTrue("Expected TCP ok=true but got $okRes", okRes.ok)
            assertEquals("tcp", okRes.transport)
        } finally {
            ss.close()
            server.join(2_000)
        }
    }
}
