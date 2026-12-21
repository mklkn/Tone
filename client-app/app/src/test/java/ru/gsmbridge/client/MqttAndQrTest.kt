package ru.gsmbridge.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        val pkt = MqttCodec.decodeNext(frame)!!
        assertEquals(frame.size, pkt.consumed)
        val (topic, data) = MqttCodec.decodePublish(pkt.header, pkt.body)!!
        assertEquals("tone/123/c2s", topic)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), data)
        assertNull(MqttCodec.decodeNext(frame.copyOfRange(0, 3)))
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
        val expiredVps = """{"v":2,"m":"vps","a":"https://vps.example","exp":${now - 1}}"""
        assertTrue(PairQr.parseJson(expiredVps, now).isFailure)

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
}
