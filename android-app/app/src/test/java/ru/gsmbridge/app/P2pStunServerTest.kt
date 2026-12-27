package ru.gsmbridge.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class P2pStunServerTest {

    private fun makeBindingRequest(txId: ByteArray): ByteArray {
        val req = ByteArray(20)
        req[0] = 0x00
        req[1] = 0x01 // Binding Request
        req[2] = 0x00
        req[3] = 0x00
        req[4] = 0x21
        req[5] = 0x12
        req[6] = 0xA4.toByte()
        req[7] = 0x42
        System.arraycopy(txId, 0, req, 8, 12)
        return req
    }

    @Test
    fun buildBindingResponse_encodesIpv4XorMappedAddress() {
        val txId = ByteArray(12) { (it + 1).toByte() }
        val req = makeBindingRequest(txId)
        val addr = InetAddress.getByName("100.103.214.60")
        val resp = P2pStunServer.buildBindingResponse(req, req.size, addr, 51820)
        assertNotNull(resp)
        resp!!
        assertEquals(32, resp.size)
        // Binding Success Response 0x0101, body len 12
        assertEquals(0x01, resp[0].toInt() and 0xFF)
        assertEquals(0x01, resp[1].toInt() and 0xFF)
        assertEquals(12, ((resp[2].toInt() and 0xFF) shl 8) or (resp[3].toInt() and 0xFF))
        // Transaction ID preserved
        assertArrayEquals(txId, resp.copyOfRange(8, 20))
        // XOR-MAPPED-ADDRESS (0x0020), len 8, IPv4 family 0x01
        assertEquals(0x00, resp[20].toInt() and 0xFF)
        assertEquals(0x20, resp[21].toInt() and 0xFF)
        assertEquals(8, ((resp[22].toInt() and 0xFF) shl 8) or (resp[23].toInt() and 0xFF))
        assertEquals(0x01, resp[25].toInt() and 0xFF)
        val xPort = ((resp[26].toInt() and 0xFF) shl 8) or (resp[27].toInt() and 0xFF)
        assertEquals(51820, xPort xor 0x2112)
        val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
        val decodedIp = ByteArray(4) { i -> (resp[28 + i].toInt() xor cookie[i].toInt()).toByte() }
        assertArrayEquals(addr.address, decodedIp)
    }

    @Test
    fun buildBindingResponse_encodesIpv6XorMappedAddress() {
        val txId = ByteArray(12) { (0xA0 + it).toByte() }
        val req = makeBindingRequest(txId)
        val addr = InetAddress.getByName("fd7a:115c:a1e0::1")
        val resp = P2pStunServer.buildBindingResponse(req, req.size, addr, 40001)
        assertNotNull(resp)
        resp!!
        assertEquals(44, resp.size)
        assertEquals(0x02, resp[25].toInt() and 0xFF)
        val xPort = ((resp[26].toInt() and 0xFF) shl 8) or (resp[27].toInt() and 0xFF)
        assertEquals(40001, xPort xor 0x2112)
        val mask = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42) + txId
        val decoded = ByteArray(16) { i -> (resp[28 + i].toInt() xor mask[i].toInt()).toByte() }
        assertArrayEquals(addr.address, decoded)
    }

    @Test
    fun buildBindingResponse_rejectsInvalidPackets() {
        val txId = ByteArray(12)
        val valid = makeBindingRequest(txId)
        val addr = InetAddress.getByName("100.81.85.11")
        assertNull(P2pStunServer.buildBindingResponse(valid, 10, addr, 1234))
        val badCookie = valid.copyOf().also { it[4] = 0x00 }
        assertNull(P2pStunServer.buildBindingResponse(badCookie, badCookie.size, addr, 1234))
        val badType = valid.copyOf().also { it[1] = 0x02 }
        assertNull(P2pStunServer.buildBindingResponse(badType, badType.size, addr, 1234))
    }

    @Test
    fun loopbackUdpRoundTrip_respondsWithMappedPort() {
        val logs = mutableListOf<String>()
        val srv = P2pStunServer(0) { logs.add(it) }
        srv.start()
        try {
            val port = srv.awaitBoundPort(2000)
            assert(port > 0) { "STUN server failed to bind: $logs" }
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { client ->
                client.soTimeout = 2000
                val txId = ByteArray(12) { (it + 7).toByte() }
                val req = makeBindingRequest(txId)
                val target = InetAddress.getByName("127.0.0.1")
                client.send(DatagramPacket(req, req.size, target, port))
                val buf = ByteArray(128)
                val reply = DatagramPacket(buf, buf.size)
                client.receive(reply)
                assertEquals(32, reply.length)
                val xPort = ((buf[26].toInt() and 0xFF) shl 8) or (buf[27].toInt() and 0xFF)
                assertEquals(client.localPort, xPort xor 0x2112)
            }
        } finally {
            srv.stop()
        }
    }
}
