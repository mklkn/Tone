package ru.gsmbridge.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.MqttCodec
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MqttAndQrTest {

    @Test
    fun mqttE2eCodec_roundTripsAndRejectsWrongKeyTamperOrWrongDirection() {
        val keyA = MqttE2eCodec.deriveKey("secret-a-123")
        val keyB = MqttE2eCodec.deriveKey("secret-b-456")
        val plain = """{"type":"sms.incoming","id":"1","ts":123,"payload":{"body":"Код 9876"}}"""

        val wire = MqttE2eCodec.encrypt(keyA, "s2c", plain)
        assertEquals(plain, MqttE2eCodec.decrypt(keyA, "s2c", wire))
        assertNull(MqttE2eCodec.decrypt(keyB, "s2c", wire))
        assertNull(MqttE2eCodec.decrypt(keyA, "c2s", wire)) // cross-direction AAD blocked

        val tampered = wire.copyOf()
        tampered[tampered.size / 2] = if (tampered[tampered.size / 2] == 'A'.code.toByte()) 'B'.code.toByte() else 'A'.code.toByte()
        assertNull(MqttE2eCodec.decrypt(keyA, "s2c", tampered))
    }

    @Test
    fun mqttE2eCodec_gzipShrinksLargeContactsPayload() {
        val arr = JSONArray()
        for (i in 0 until 200) {
            arr.put(JSONObject().put("contact_id", "c$i").put("phone_display", "+799912345$i").put("display_name", "Контакт $i"))
        }
        val raw = JSONObject().put("type", "sync.contacts").put("id", "x").put("ts", 1L).put("payload", JSONObject().put("items", arr)).toString()
        val wire = MqttE2eCodec.encrypt(MqttE2eCodec.deriveKey("k"), "s2c", raw)
        assertTrue("Expected gzip+E2E (${wire.size}) << raw (${raw.toByteArray().size})", wire.size < raw.toByteArray().size / 2)
    }

    @Test
    fun replayGuard_blocksDuplicateAndStaleTimestamps() {
        val rg = ReplayGuard(maxSize = 3)
        val now = 1_766_000_000_000L
        assertTrue(rg.accept("id1", now, now))
        assertFalse(rg.accept("id1", now, now))
        assertFalse(rg.accept("old", now - 400_000L, now))
        assertFalse(rg.accept("future", now + 400_000L, now))
        assertTrue(rg.accept("id2", now, now))
        assertTrue(rg.accept("id3", now, now))
        assertTrue(rg.accept("id4", now, now))
        assertTrue(rg.accept("id1", now, now)) // evicted after maxSize=3
    }

    @Test
    fun mqttCodec_encodesAndDecodesConnectSubscribePublish() {
        val pubPayload = "hello".toByteArray()
        val pubFrame = MqttCodec.encodePublish("tone/abc/s2c", pubPayload)
        val decoded = MqttCodec.decodeNext(pubFrame)
        assertNotNull(decoded)
        assertEquals(0x30, decoded!!.header)
        assertEquals(pubFrame.size, decoded.consumed)
        val (topic, data) = MqttCodec.decodePublish(decoded.header, decoded.body)!!
        assertEquals("tone/abc/s2c", topic)
        assertArrayEquals(pubPayload, data)

        // Variable remaining length edge (16384 -> 3 bytes)
        val rem = MqttCodec.encodeRemainingLength(16_384)
        assertEquals(3, rem.size)
        val bigFrame = MqttCodec.encodePublish("t", ByteArray(20_000))
        val bigDecoded = MqttCodec.decodeNext(bigFrame)
        assertEquals(bigFrame.size, bigDecoded?.consumed)
        assertNull(MqttCodec.decodeNext(bigFrame.copyOfRange(0, bigFrame.size - 1)))
    }

    @Test
    fun pairQr_oneTimeStoreBurnsAfterFirstClaimAndNeverEmbedsPermanentToken() {
        val now = 1_766_000_000_000L
        val store = PairQr.OneTimePairStore()
        val exp = store.create("one-time-pk", "mqtt", now)
        assertEquals(now + PairQr.QR_TTL_MS, exp)

        val (mqttJson, _) = PairQr.buildJson("mqtt", "", "", "one-time-pk", "wss://b.example/mqtt", nowMs = now)
        assertFalse(mqttJson.contains("PERM_TOKEN"))
        val parsed = PairQr.parseJson(mqttJson, now + 600_000L).getOrThrow() // client clock skew tolerated
        assertEquals("one-time-pk", parsed.pairKey)

        // Wrong mode or wrong key fails without burning
        assertFalse(store.redeem("wrong", "mqtt", now + 1000L))
        assertFalse(store.redeem("one-time-pk", "p2p", now + 1000L))
        // First valid claim succeeds, second is rejected
        assertTrue(store.redeem("one-time-pk", "mqtt", now + 1000L))
        assertFalse(store.redeem("one-time-pk", "mqtt", now + 2000L))

        // Expired session fails
        store.create("exp-pk", "p2p", now)
        assertFalse(store.redeem("exp-pk", "p2p", now + PairQr.QR_TTL_MS + 1))

        val (vpsJson, _) = PairQr.buildJson("vps", "", "https://vps.example/", "vps-pk-1", "", nowMs = now)
        assertFalse(vpsJson.contains("PERM_TOKEN"))
        val vpsParsed = PairQr.parseJson(vpsJson, now).getOrThrow()
        assertEquals("vps", vpsParsed.mode)
        assertEquals("https://vps.example", vpsParsed.addr)
        assertEquals("vps-pk-1", vpsParsed.pairKey)
        assertTrue(PairQr.parseJson("""{"v":2,"m":"vps","a":"https://vps.example","exp":${now + 60_000}}""", now).isFailure)

        val (cfJson, _) = PairQr.buildJson("cf", "", "", "cf-pk-1", "", "https://relay.example.workers.dev/", now)
        assertFalse(cfJson.contains("PERM_TOKEN"))
        val cfParsed = PairQr.parseJson(cfJson, now).getOrThrow()
        assertEquals("cf", cfParsed.mode)
        assertEquals("https://relay.example.workers.dev", cfParsed.addr)
        assertEquals("cf-pk-1", cfParsed.pairKey)

        val key = MqttE2eCodec.deriveKey("cf-pk-1")
        val sealed = MqttE2eCodec.sealEnvelope(key, "c2s", "pair.claim", JSONObject().put("hello", 1))
        val replay = ReplayGuard()
        val opened = MqttE2eCodec.openEnvelope(key, "c2s", replay, sealed)
        assertNotNull(opened)
        assertEquals("pair.claim", opened!!.first)
        assertNull(MqttE2eCodec.openEnvelope(key, "c2s", replay, sealed)) // replay blocked
    }

    @Test
    fun p2pWsServer_oneTimePairGrantsOnceNeverAuthedAndRejectsSecondUse() {
        val port = ServerSocket(0).use { it.localPort }
        val store = PairQr.OneTimePairStore()
        store.create("temp-pk-1", "p2p")
        val srv = P2pWsServer(
            port = port,
            expectedToken = "perm-secret-token",
            onClientMessage = { _, _ -> },
            onClientCountChange = {},
            onLog = {},
            onPairRedeem = { cand ->
                if (store.redeem(cand, "p2p")) JSONObject().put("token", "perm-secret-token") else null
            }
        )
        val started = CountDownLatch(1)
        Thread {
            srv.start()
            Thread.sleep(250)
            started.countDown()
        }.start()
        assertTrue(started.await(5, TimeUnit.SECONDS))

        val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).build()
        try {
            val req = Request.Builder()
                .url("ws://127.0.0.1:$port/")
                .header("Authorization", "Bearer temp-pk-1")
                .build()
            val grantLatch = CountDownLatch(1)
            val gotToken = AtomicReference<String?>()
            http.newWebSocket(req, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = JSONObject(text)
                    if (env.optString("type") == "pair.grant") {
                        gotToken.set(env.getJSONObject("payload").optString("token"))
                        grantLatch.countDown()
                    }
                }
            })
            assertTrue(grantLatch.await(5, TimeUnit.SECONDS))
            assertEquals("perm-secret-token", gotToken.get())
            assertFalse(srv.hasClients()) // pairing socket must never enter authedClients

            val rejectCode = AtomicInteger(0)
            val rejectLatch = CountDownLatch(1)
            http.newWebSocket(req, object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    rejectCode.set(code)
                    webSocket.close(code, reason)
                    rejectLatch.countDown()
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    rejectCode.set(code)
                    rejectLatch.countDown()
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    rejectCode.set(response?.code ?: -1)
                    rejectLatch.countDown()
                }
            })
            assertTrue(rejectLatch.await(5, TimeUnit.SECONDS))
            assertEquals(4401, rejectCode.get())
        } finally {
            runCatching { srv.stop(200) }
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun sharedHelpers_urlNormalizationAndTailscaleInterfaceCheck() {
        assertEquals(
            "wss://relay.example.com/ws/bridge/phone",
            SharedHelpers.buildRelayWsUrl("HTTPS://relay.example.com/ws/bridge/web/", "/ws/bridge/phone")
        )
        assertEquals(
            "ws://127.0.0.1:8080/ws/bridge/pair?room=r&role=server",
            SharedHelpers.buildRelayWsUrl("HTTP://127.0.0.1:8080/ws/pair", "/ws/bridge/pair?room=r&role=server")
        )
        assertEquals(
            "wss://relay.example.com/ws/bridge/phone",
            SharedHelpers.buildRelayWsUrl("relay.example.com/ws/bridge/phone", "/ws/bridge/phone")
        )
        assertEquals("wss://broker.example.com:8084/mqtt", SharedHelpers.normalizeMqttBrokerUrl("broker.example.com:8084/mqtt"))
        assertEquals("wss://broker.example.com/mqtt", SharedHelpers.normalizeMqttBrokerUrl("HTTPS://broker.example.com/mqtt"))
        assertEquals("ws://127.0.0.1:8083/mqtt", SharedHelpers.normalizeMqttBrokerUrl("http://127.0.0.1:8083/mqtt"))

        assertTrue(SharedHelpers.isTailscaleInterfaceName("tun0"))
        assertTrue(SharedHelpers.isTailscaleInterfaceName("tailscale0"))
        assertFalse(SharedHelpers.isTailscaleInterfaceName("rmnet_data0"))
        assertFalse(SharedHelpers.isTailscaleInterfaceName("ccmni0"))
        assertFalse(SharedHelpers.isTailscaleInterfaceName("wlan0"))
        assertFalse(SharedHelpers.isTailscaleInterfaceName(null))
    }

    @Test
    fun bridgeUpdateServer_loopbackRejectsUnauthorizedAndBadPath() {
        val port = ServerSocket(0).use { it.localPort }
        val srv = BridgeUpdateServer(
            context = null,
            port = port,
            expectedToken = "secret-ota-token",
            onLog = {}
        )
        srv.start()
        try {
            // Wait briefly for server socket bind
            Thread.sleep(150)

            fun sendRaw(req: String): String {
                Socket("127.0.0.1", port).use { s ->
                    s.soTimeout = 3_000
                    s.getOutputStream().apply {
                        write(req.toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    return reader.readLine().orEmpty()
                }
            }

            val badPathLine = sendRaw("GET /wrong HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            assertTrue("Expected 404, got: $badPathLine", badPathLine.contains("404"))

            val unauthLine = sendRaw("POST /update HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer wrong\r\nContent-Length: 0\r\n\r\n")
            assertTrue("Expected 401, got: $unauthLine", unauthLine.contains("401"))
        } finally {
            srv.stop()
        }
    }

    @Test
    fun mqttE2eClient_enforcesRxOverflowAndIgnoresConnectAfterDisconnect() {
        val okChunk = MqttCodec.encodePingReq()
        val exact = ru.gsmbridge.shared.MqttE2eClient.appendRxChunk(ByteArray(0), ByteArray(100), maxBytes = 100)
        assertNotNull(exact)
        assertNull(ru.gsmbridge.shared.MqttE2eClient.appendRxChunk(ByteArray(50), ByteArray(51), maxBytes = 100))
        val parsed = ru.gsmbridge.shared.MqttE2eClient.appendRxChunk(ByteArray(0), okChunk, maxBytes = 100)!!
        assertEquals(1, parsed.first.size)
        assertEquals(0, parsed.second.size)

        val c = ru.gsmbridge.shared.MqttE2eClient("client", "sec", "wss://invalid.local/mqtt", { _, _ -> }, { _, _ -> }, {})
        c.disconnect()
        c.connect()
        assertFalse(c.hasActiveSocket())
    }
}
