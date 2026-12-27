package ru.gsmbridge.client

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.MqttCodec
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.SharedHelpers

class MqttAndQrTest {

    @Test
    fun mqttE2eCodec_roundTripsAndBlocksCrossDirectionOrTamper() {
        val key = MqttE2eCodec.deriveKey("shared-secret-xyz")
        val plain = """{"type":"call.dial","id":"42","ts":123,"payload":{"remote_number":"+79991234567"}}"""
        val wire = MqttE2eCodec.encrypt(key, "c2s", plain)
        assertEquals(plain, MqttE2eCodec.decrypt(key, "c2s", wire))
        assertNull(MqttE2eCodec.decrypt(key, "s2c", wire))
        assertNull(MqttE2eCodec.decrypt(MqttE2eCodec.deriveKey("other"), "c2s", wire))
    }

    @Test
    fun mqttCodec_roundTripsPublishAndRejectsTruncatedFrame() {
        val frame = MqttCodec.encodePublish("tone/123/c2s", byteArrayOf(1, 2, 3, 4))
        val pkt = (MqttCodec.decodeNextChecked(frame) as MqttCodec.DecodeResult.Ok).packet
        assertEquals(frame.size, pkt.consumed)
        val (topic, data) = MqttCodec.decodePublish(pkt.header, pkt.body)!!
        assertEquals("tone/123/c2s", topic)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), data)
        assertEquals(MqttCodec.DecodeResult.Incomplete, MqttCodec.decodeNextChecked(frame.copyOfRange(0, 3)))
    }

    @Test
    fun replayGuard_rejectsDuplicatesOldFloorAndClockSkew() {
        val now = 1_766_000_000_000L
        val guard = ru.gsmbridge.shared.ReplayGuard(maxSize = 2)
        assertTrue(guard.accept("id-1", now, now))
        assertFalse(guard.accept("id-1", now, now))
        assertFalse(guard.accept("id-skew", now + 400_000L, now))
        assertTrue(guard.accept("id-2", now + 100L, now + 100L))
        assertTrue(guard.accept("id-3", now + 200L, now + 200L))
        // id-1 was evicted, pushing minAcceptedTsMs above `now`
        assertFalse(guard.accept("id-old", now, now + 200L))
    }

    @Test
    fun pairQr_parsesV2OneTimeAndGrantAndRejectsOldV1() {
        val now = 1_766_000_000_000L
        val valid = """{"v":2,"m":"mqtt","pk":"temp-pk","b":"wss://b.example/mqtt","exp":${now + 60_000L}}"""
        val p = PairQr.parseJson(valid, now + 600_000L).getOrThrow() // server enforces TTL
        assertEquals("mqtt", p.mode)
        assertEquals("temp-pk", p.pairKey)
        assertEquals("wss://b.example/mqtt", p.mqttBroker)

        val grant = PairQr.parseGrant(
            org.json.JSONObject("""{"mode":"mqtt","token":"perm-tok","turn_url":"turn:t:3478","turn_user":"u","turn_pass":"p"}"""),
            "mqtt",
            ""
        ).getOrThrow()
        assertEquals("perm-tok", grant.token)
        assertEquals("turn:t:3478", grant.turnUrl)

        val oldV1 = """{"v":1,"m":"mqtt","t":"abc","exp":${now + 60_000L}}"""
        assertTrue(PairQr.parseJson(oldV1, now).isFailure)
        val vpsNoPk = """{"v":2,"m":"vps","a":"https://vps.example","exp":${now + 60_000L}}"""
        assertTrue(PairQr.parseJson(vpsNoPk, now).isFailure)
        val vpsWithPk = """{"v":2,"m":"vps","a":"https://vps.example","pk":"vps-pk","exp":${now + 60_000L}}"""
        val vpsParsed = PairQr.parseJson(vpsWithPk, now).getOrThrow()
        assertEquals("vps", vpsParsed.mode)
        assertEquals("https://vps.example", vpsParsed.addr)
        assertEquals("vps-pk", vpsParsed.pairKey)
        val vpsGrant = PairQr.parseGrant(
            JSONObject("""{"mode":"vps","addr":"https://vps.example","token":"vps-e2e","vps_client_token":"vps-cli-tok"}"""),
            "vps",
            ""
        ).getOrThrow()
        assertEquals("vps-e2e", vpsGrant.token)
        assertEquals("vps-cli-tok", vpsGrant.vpsClientToken)
        val vpsGrantCompat = PairQr.parseGrant(
            JSONObject("""{"mode":"vps","token":"vps-e2e","cf_client_token":"compat-tok"}"""),
            "vps",
            "https://vps.example"
        ).getOrThrow()
        assertEquals("compat-tok", vpsGrantCompat.vpsClientToken)
        assertTrue(PairQr.parseGrant(JSONObject("""{"mode":"vps","token":"vps-e2e"}"""), "vps", "").isFailure)

        val cfQr = """{"v":2,"m":"cf","a":"https://relay.example.workers.dev","pk":"cf-pk","exp":${now + 60_000L}}"""
        val cfParsed = PairQr.parseJson(cfQr, now).getOrThrow()
        assertEquals("cf", cfParsed.mode)
        assertEquals("https://relay.example.workers.dev", cfParsed.addr)
        assertEquals("cf-pk", cfParsed.pairKey)
        val cfGrant = PairQr.parseGrant(
            org.json.JSONObject("""{"mode":"cf","addr":"https://relay.example.workers.dev","token":"e2e-tok","cf_client_token":"cf-cli-tok"}"""),
            "cf",
            ""
        ).getOrThrow()
        assertEquals("e2e-tok", cfGrant.token)
        assertEquals("cf-cli-tok", cfGrant.cfClientToken)
        assertTrue(PairQr.parseGrant(org.json.JSONObject("""{"mode":"cf","token":"e2e-tok"}"""), "cf", "").isFailure)
        assertTrue(PairQr.parseGrant(org.json.JSONObject("""{"token":"e2e-tok","cf_client_token":"   "}"""), "cf", "").isFailure)
    }

    @Test
    fun parseRelayControl_parsesRelayFramesAndIgnoresCiphertextOrOtherJson() {
        val (type, payload) = SharedHelpers.parseRelayControl("""{"type":"relay.welcome","payload":{"phone_online":true}}""")!!
        assertEquals("relay.welcome", type)
        assertTrue(payload.optBoolean("phone_online"))
        val (emptyType, emptyPayload) = SharedHelpers.parseRelayControl("""{"type":"relay.ice"}""")!!
        assertEquals("relay.ice", emptyType)
        assertEquals(0, emptyPayload.length())
        assertNull(SharedHelpers.parseRelayControl("""{"type":"phone.telemetry","payload":{}}"""))
        assertNull(SharedHelpers.parseRelayControl("""{"type":"relay.welcome",""""))
        assertNull(SharedHelpers.parseRelayControl("dGhpcy1pcy1lMmUtY2lwaGVydGV4dA=="))
    }

    @Test
    fun sharedHelpers_parseIceServers_handlesStringAndArrayUrlsWithCredentials() {
        val arr = JSONArray()
            .put(JSONObject().put("urls", "stun:stun.cloudflare.com:3478"))
            .put(
                JSONObject()
                    .put("urls", JSONArray().put("turn:turn.example.com:3478").put("turns:turn.example.com:5349"))
                    .put("username", "user1")
                    .put("credential", "pass1")
            )
            .put(JSONObject().put("urls", ""))
            .put(JSONObject())
        val parsed = SharedHelpers.parseIceServers(arr)
        assertEquals(2, parsed.size)
        assertEquals(listOf("stun:stun.cloudflare.com:3478"), parsed[0].urls)
        assertEquals("", parsed[0].username)
        assertEquals(listOf("turn:turn.example.com:3478", "turns:turn.example.com:5349"), parsed[1].urls)
        assertEquals("user1", parsed[1].username)
        assertEquals("pass1", parsed[1].password)
    }

    @Test
    fun sharedHelpers_preferOpusFec_appendsDtxAndBitrateCap() {
        val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=fmtp:111 minptime=10;useinbandfec=1\r\na=fmtp:103 apt=111\r\n"
        val patched = SharedHelpers.preferOpusFec(sdp)
        assertTrue(patched.contains("a=fmtp:111 minptime=10;useinbandfec=1;usedtx=1;maxaveragebitrate=32000"))
        assertTrue(patched.contains("a=fmtp:103 apt=111"))
        assertFalse(patched.contains("a=fmtp:103 apt=111;usedtx"))
    }

    @Test
    fun sharedHelpers_buildRelayWsUrl_upgradesSchemeAndNormalizesPaths() {
        assertEquals(
            "wss://relay.example.com/ws/bridge/web",
            SharedHelpers.buildRelayWsUrl("https://relay.example.com/", "/ws/bridge/web")
        )
        assertEquals(
            "wss://relay.example.com/ws/bridge/pair?room=abc&role=client",
            SharedHelpers.buildRelayWsUrl("http://relay.example.com/ws/bridge/phone", "/ws/bridge/pair?room=abc&role=client")
        )
        assertEquals(
            "ws://127.0.0.1:8080/ws/bridge/web",
            SharedHelpers.buildRelayWsUrl("http://127.0.0.1:8080", "/ws/bridge/web")
        )
        assertEquals(
            "wss://relay.example.com/ws/custom",
            SharedHelpers.buildRelayWsUrl("wss://relay.example.com/ws/custom", "/ws/bridge/web")
        )
    }
}
