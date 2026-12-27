package ru.gsmbridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProfile

class TurnProfileTest {

    @Test
    fun encodeDecode_roundTripsCustomProfilesAndSkipsInvalidOrBuiltIn() {
        val list = listOf(
            TurnProfile(id = "t1", name = "My VPS", url = "turn:1.2.3.4:3478", user = "u1", pass = "p1"),
            TurnProfile.builtInCf(),
            TurnProfile(id = "bad", name = "Bad", url = "http://not-turn.example"),
            TurnProfile(id = "t2", name = "TLS TURN", url = "turns:turn.example.com:5349", user = "u2", pass = "p2")
        )
        val encoded = TurnProfile.encodeList(list)
        val decoded = TurnProfile.decodeList(encoded)
        assertEquals(2, decoded.size)
        assertEquals("t1", decoded[0].id)
        assertEquals("My VPS", decoded[0].name)
        assertEquals("p1", decoded[0].pass)
        assertEquals("t2", decoded[1].id)
        assertEquals("turns:turn.example.com:5349", decoded[1].url)
    }

    @Test
    fun resolveForChannel_sharesLibraryAndBuiltInWithIndependentPerChannelOrderAndToggle() {
        val lib = listOf(
            TurnProfile(id = "t1", name = "Custom 1", url = "turn:1.1.1.1:3478", user = "a", pass = "b"),
            TurnProfile(id = "t2", name = "Custom 2", url = "turns:2.2.2.2:5349", user = "c", pass = "d")
        )
        val cfProf = TransportProfile(
            id = "cf",
            type = "cf",
            turnOrder = listOf("t2", TurnProfile.BUILT_IN_CF_ID, "t1"),
            disabledTurnIds = setOf("t1")
        )
        val mqttProf = TransportProfile(
            id = "mqtt",
            type = "mqtt",
            turnOrder = listOf(TurnProfile.BUILT_IN_CF_ID, "t1"),
            disabledTurnIds = setOf(TurnProfile.BUILT_IN_CF_ID)
        )

        val cfResolved = TurnProfile.resolveForChannel(lib, cfProf, cfBuiltInAvailable = true)
        assertEquals(listOf("t2", TurnProfile.BUILT_IN_CF_ID, "t1"), cfResolved.map { it.profile.id })
        assertEquals(listOf(true, true, false), cfResolved.map { it.enabled })

        // Newly added t2 is not yet in mqttProf.turnOrder -> automatically appended and enabled!
        val mqttResolved = TurnProfile.resolveForChannel(lib, mqttProf, cfBuiltInAvailable = true)
        assertEquals(listOf(TurnProfile.BUILT_IN_CF_ID, "t1", "t2"), mqttResolved.map { it.profile.id })
        assertEquals(listOf(false, true, true), mqttResolved.map { it.enabled })

        // Option B Top-2 parallel batching + #3+ escalation
        val batch0 = TurnProfile.selectEnabledBatch(cfResolved, batchIndex = 0, batchSize = 2)
        assertEquals(listOf("t2", TurnProfile.BUILT_IN_CF_ID), batch0.map { it.id })
        val batch1 = TurnProfile.selectEnabledBatch(cfResolved, batchIndex = 1, batchSize = 2)
        assertTrue(batch1.isEmpty())

        // With 3 enabled profiles: batch 0 = [0,1], batch 1 = [2]
        val allEnabled = TurnProfile.resolveForChannel(lib, emptyList(), emptySet(), cfBuiltInAvailable = true)
        assertEquals(listOf(TurnProfile.BUILT_IN_CF_ID, "t1"), TurnProfile.selectEnabledBatch(allEnabled, 0, 2).map { it.id })
        assertEquals(listOf("t2"), TurnProfile.selectEnabledBatch(allEnabled, 1, 2).map { it.id })
        assertTrue(TurnProfile.selectEnabledBatch(allEnabled, 2, 2).isEmpty())
    }

    @Test
    fun migrateLegacyTurn_avoidsDuplicatesAndSanitizes() {
        val step1 = TurnProfile.migrateLegacyTurn(emptyList(), "turn:relay.example:3478", "alice", "secret", "Legacy")
        assertEquals(1, step1.size)
        assertEquals("Legacy", step1[0].name)

        val step2 = TurnProfile.migrateLegacyTurn(step1, "TURN:relay.example:3478", "alice", "other", "Dup")
        assertEquals(1, step2.size)

        val step3 = TurnProfile.migrateLegacyTurn(step2, "not-a-turn", "a", "b")
        assertEquals(1, step3.size)
    }

    @Test
    fun transportProfile_roundTripsTurnOrderAndDisabledTurnIds() {
        val prof = TransportProfile(
            id = "mqtt",
            type = "mqtt",
            e2eKey = "secret",
            turnOrder = listOf("t2", TurnProfile.BUILT_IN_CF_ID),
            disabledTurnIds = setOf("t1")
        )
        val restored = TransportProfile.fromJson(prof.toJson())!!
        assertEquals(listOf("t2", TurnProfile.BUILT_IN_CF_ID), restored.turnOrder)
        assertEquals(setOf("t1"), restored.disabledTurnIds)
        assertFalse(restored.disabledTurnIds.contains("t2"))
    }
}
