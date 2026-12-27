package ru.gsmbridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProfile
import ru.gsmbridge.shared.TurnRole
import java.util.Calendar
import java.util.TimeZone

class TurnProfileTest {

    private fun utcMs(year: Int, month1Based: Int, day: Int, hour: Int = 12): Long =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month1Based - 1, day, hour, 0, 0)
        }.timeInMillis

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

    @Test
    fun monthlyLimitAndResetDay_roundTripAndClamp() {
        val custom = TurnProfile(
            id = "t_lim",
            name = "Metered VPS",
            url = "turns:turn.myvps.example:5349",
            user = "u",
            pass = "p",
            monthlyLimitGb = 0.5,
            resetDayOfMonth = 15
        )
        val restored = TurnProfile.fromJson(custom.toJson())!!
        assertEquals(0.5, restored.monthlyLimitGb, 1e-9)
        assertEquals(15, restored.resetDayOfMonth)
        assertEquals(0.5, TurnProfile.parseLimitGb("0,5")!!, 1e-9)
        assertEquals(0.5, TurnProfile.parseLimitGb("0.5")!!, 1e-9)
        assertEquals(0.0, TurnProfile.parseLimitGb("")!!, 1e-9)
        assertEquals(null, TurnProfile.parseLimitGb("abc"))
        assertEquals("0.5", TurnProfile.formatLimitGb(0.5))
        assertEquals("50", TurnProfile.formatLimitGb(50.0))

        // Built-in Cloudflare profile strips custom limit/reset fields
        val cfJson = TurnProfile.builtInCf().toJson().put("monthly_limit_gb", 500).put("reset_day_of_month", 10)
        val cfRestored = TurnProfile.fromJson(cfJson)!!
        assertEquals(0.0, cfRestored.monthlyLimitGb, 1e-9)
        assertEquals(0, cfRestored.resetDayOfMonth)
    }

    @Test
    fun currentCycleKey_andNextResetDateMs_handleMonthBoundariesFebAndDay31() {
        val utc = TimeZone.getTimeZone("UTC")

        // Reset day 15: before 15th -> previous month's 15th; on/after 15th -> this month's 15th
        assertEquals("2026-02-15", TurnProfile.currentCycleKey(utcMs(2026, 3, 14), 15, utc))
        assertEquals("2026-03-15", TurnProfile.currentCycleKey(utcMs(2026, 3, 15), 15, utc))
        assertEquals(utcMs(2026, 3, 15, 0), TurnProfile.nextResetDateMs(utcMs(2026, 3, 14), 15, utc))
        assertEquals(utcMs(2026, 4, 15, 0), TurnProfile.nextResetDateMs(utcMs(2026, 3, 15), 15, utc))

        // Reset day 31 across non-leap Feb 2026 (28 days) and Apr (30 days)
        assertEquals("2026-01-31", TurnProfile.currentCycleKey(utcMs(2026, 2, 27), 31, utc))
        assertEquals("2026-02-28", TurnProfile.currentCycleKey(utcMs(2026, 2, 28), 31, utc))
        assertEquals("2026-02-28", TurnProfile.currentCycleKey(utcMs(2026, 3, 30), 31, utc))
        assertEquals("2026-03-31", TurnProfile.currentCycleKey(utcMs(2026, 3, 31), 31, utc))
        assertEquals("2026-04-30", TurnProfile.currentCycleKey(utcMs(2026, 4, 30), 31, utc))
        assertEquals(utcMs(2026, 2, 28, 0), TurnProfile.nextResetDateMs(utcMs(2026, 2, 10), 31, utc))
        assertEquals(utcMs(2026, 3, 31, 0), TurnProfile.nextResetDateMs(utcMs(2026, 2, 28), 31, utc))
        assertEquals(utcMs(2026, 4, 30, 0), TurnProfile.nextResetDateMs(utcMs(2026, 3, 31), 31, utc))

        // Leap year Feb 2028 (29 days)
        assertEquals("2028-01-31", TurnProfile.currentCycleKey(utcMs(2028, 2, 28), 31, utc))
        assertEquals("2028-02-29", TurnProfile.currentCycleKey(utcMs(2028, 2, 29), 31, utc))
        assertEquals(utcMs(2028, 2, 29, 0), TurnProfile.nextResetDateMs(utcMs(2028, 2, 28), 31, utc))
    }

    @Test
    fun roleForResolved_assignsActiveStandbyBackupDisabled() {
        val lib = listOf(
            TurnProfile(id = "t1", name = "T1", url = "turn:1.1.1.1:3478"),
            TurnProfile(id = "t2", name = "T2", url = "turn:2.2.2.2:3478"),
            TurnProfile(id = "t3", name = "T3", url = "turn:3.3.3.3:3478")
        )
        val resolved = TurnProfile.resolveForChannel(
            customLibrary = lib,
            turnOrder = listOf(TurnProfile.BUILT_IN_CF_ID, "t1", "t2", "t3"),
            disabledTurnIds = setOf("t1"),
            cfBuiltInAvailable = true
        )
        assertEquals(TurnRole.ACTIVE, TurnProfile.roleForResolved(resolved, TurnProfile.BUILT_IN_CF_ID))
        assertEquals(TurnRole.DISABLED, TurnProfile.roleForResolved(resolved, "t1"))
        assertEquals(TurnRole.STANDBY, TurnProfile.roleForResolved(resolved, "t2"))
        assertEquals(TurnRole.BACKUP, TurnProfile.roleForResolved(resolved, "t3"))
    }

    @Test
    fun matchRelayUrl_matchesBuiltInCfExactPortAndHostFallback() {
        val cf = TurnProfile.builtInCf("Cloudflare Realtime")
        val vpsUdp = TurnProfile(id = "v1", name = "VPS UDP", url = "turn:turn.example.org:3478")
        val vpsTls = TurnProfile(id = "v2", name = "VPS TLS", url = "turns:turn.example.org:5349?transport=tcp")
        val candidates = listOf(cf, vpsUdp, vpsTls)

        assertEquals(cf.id, TurnProfile.matchRelayUrl("turns:turn.cloudflare.com:443?transport=tcp", candidates)?.id)
        assertEquals("v2", TurnProfile.matchRelayUrl("turns:turn.example.org:5349?transport=tcp", candidates)?.id)
        assertEquals("v1", TurnProfile.matchRelayUrl("turn:turn.example.org:3478?transport=udp", candidates)?.id)
        // Host-only fallback when WebRTC reports a different port on same host
        assertEquals("v1", TurnProfile.matchRelayUrl("turn:turn.example.org:443", candidates)?.id)
        assertNull(TurnProfile.matchRelayUrl("turn:unknown.example.net:3478", candidates))
        assertNull(TurnProfile.matchRelayUrl(null, candidates))
    }
}
