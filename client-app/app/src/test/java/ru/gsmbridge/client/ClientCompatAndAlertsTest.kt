package ru.gsmbridge.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.ClientAudioProfile

class ClientCompatAndAlertsTest {

    @Test
    fun isChannelWithoutTurn_matchesEachTransportPolicy() {
        // P2P (Tailscale) does not need TURN -> always false
        assertFalse(ClientLogic.isChannelWithoutTurn("p2p", hasEnabledTurn = false, dynamicTurnKnown = false))
        assertFalse(ClientLogic.isChannelWithoutTurn("p2p", hasEnabledTurn = false, dynamicTurnKnown = null))

        // MQTT (Tone Relay) requires TURN
        assertTrue(ClientLogic.isChannelWithoutTurn("mqtt", hasEnabledTurn = false, dynamicTurnKnown = null))
        assertFalse(ClientLogic.isChannelWithoutTurn("mqtt", hasEnabledTurn = true, dynamicTurnKnown = null))

        // CF & VPS: false while dynamic TURN is unknown (null), true only when confirmed false without custom TURN
        assertFalse(ClientLogic.isChannelWithoutTurn("cf", hasEnabledTurn = false, dynamicTurnKnown = null))
        assertFalse(ClientLogic.isChannelWithoutTurn("cf", hasEnabledTurn = true, dynamicTurnKnown = false))
        assertTrue(ClientLogic.isChannelWithoutTurn("cf", hasEnabledTurn = false, dynamicTurnKnown = false))
        assertFalse(ClientLogic.isChannelWithoutTurn("vps", hasEnabledTurn = false, dynamicTurnKnown = null))
        assertTrue(ClientLogic.isChannelWithoutTurn("vps", hasEnabledTurn = false, dynamicTurnKnown = false))
    }

    @Test
    fun shouldShowNoTurnSwitchAlert_firesOnlyOnSwitchToChannelWithoutTurnOnce() {
        // Normal switch to P2P or CF with TURN -> silent
        assertFalse(
            ClientLogic.shouldShowNoTurnSwitchAlert(
                switched = true,
                newChannelType = "p2p",
                newChannelId = "p2p",
                hasEnabledTurn = false,
                dynamicTurnKnown = null,
                alreadyNotifiedChannelId = null
            )
        )
        assertFalse(
            ClientLogic.shouldShowNoTurnSwitchAlert(
                switched = true,
                newChannelType = "cf",
                newChannelId = "cf",
                hasEnabledTurn = true,
                dynamicTurnKnown = true,
                alreadyNotifiedChannelId = null
            )
        )

        // Initial boot on mqtt without TURN (not a switch) -> silent
        assertFalse(
            ClientLogic.shouldShowNoTurnSwitchAlert(
                switched = false,
                newChannelType = "mqtt",
                newChannelId = "mqtt",
                hasEnabledTurn = false,
                dynamicTurnKnown = null,
                alreadyNotifiedChannelId = null
            )
        )

        // Switch onto mqtt without TURN -> alert fires once, then suppressed on same channel stay
        assertTrue(
            ClientLogic.shouldShowNoTurnSwitchAlert(
                switched = true,
                newChannelType = "mqtt",
                newChannelId = "mqtt",
                hasEnabledTurn = false,
                dynamicTurnKnown = null,
                alreadyNotifiedChannelId = null
            )
        )
        assertFalse(
            ClientLogic.shouldShowNoTurnSwitchAlert(
                switched = true,
                newChannelType = "mqtt",
                newChannelId = "mqtt",
                hasEnabledTurn = false,
                dynamicTurnKnown = null,
                alreadyNotifiedChannelId = "mqtt"
            )
        )
    }

    @Test
    fun clientProfileCodec_preservesClientAudioProfileAndRemainsBackwardsCompatible() {
        val snap = ClientProfileSnapshot(
            connectionMode = "cf",
            clientAudioProfile = ClientAudioProfile(
                hwAec = false,
                hwNs = false,
                legacyBtScoFallback = true,
                micSource = ru.gsmbridge.shared.AudioCompatConstants.CLIENT_MIC_RAW,
                autoAdapted = false
            )
        )
        val encoded = ClientProfileCodec.exportToJson(
            name = "Test",
            snapshot = snap,
            appVersion = "1.1.3",
            appVersionCode = 28,
            includeSecrets = false,
            password = null
        )
        val res = ClientProfileCodec.decodeBytes(encoded.toByteArray(Charsets.UTF_8))
        assertTrue(res is ClientProfileCodec.ImportResult.Ok)
        val ok = res as ClientProfileCodec.ImportResult.Ok
        assertEquals(0, ok.sanitizedCount)
        assertFalse(ok.snapshot.clientAudioProfile.hwAec)
        assertFalse(ok.snapshot.clientAudioProfile.hwNs)
        assertTrue(ok.snapshot.clientAudioProfile.legacyBtScoFallback)
        assertEquals(ru.gsmbridge.shared.AudioCompatConstants.CLIENT_MIC_RAW, ok.snapshot.clientAudioProfile.micSource)

        // Backward compatibility: older .tone.json without client_audio_profile decodes cleanly with defaults
        val legacyRoot = JSONObject(encoded)
        legacyRoot.getJSONObject("profile").remove("client_audio_profile")
        val legacyRes = ClientProfileCodec.decodeBytes(legacyRoot.toString().toByteArray(Charsets.UTF_8))
        assertTrue(legacyRes is ClientProfileCodec.ImportResult.Ok)
        val legacyOk = legacyRes as ClientProfileCodec.ImportResult.Ok
        assertEquals(0, legacyOk.sanitizedCount)
        assertTrue(legacyOk.snapshot.clientAudioProfile.hwAec)
        assertTrue(legacyOk.snapshot.clientAudioProfile.hwNs)
        assertFalse(legacyOk.snapshot.clientAudioProfile.legacyBtScoFallback)
        assertEquals(ru.gsmbridge.shared.AudioCompatConstants.CLIENT_MIC_VOICE_COMM, legacyOk.snapshot.clientAudioProfile.micSource)
    }

    @Test
    fun callMetricsSnapshot_classifiesQualityTiersAndFormatsCompactPill() {
        val connecting = ClientLogic.CallMetricsSnapshot("Cloudflare", null, null, null, null)
        assertEquals(ClientLogic.CallQualityTier.CONNECTING, connecting.qualityTier())
        assertEquals("Cloudflare", connecting.compactPillSummary("Connecting…"))

        val empty = ClientLogic.CallMetricsSnapshot("", null, null, null, null)
        assertEquals("Connecting…", empty.compactPillSummary("Connecting…"))

        val good = ClientLogic.CallMetricsSnapshot("Cloudflare", "P2P", 48, 0.2, 24)
        assertEquals(ClientLogic.CallQualityTier.GOOD, good.qualityTier())
        assertEquals("Cloudflare · P2P", good.routeSummary())
        assertEquals("Cloudflare · P2P · 48 ms", good.compactPillSummary("Connecting…"))

        // Identical channel and path deduplicated case-insensitively
        val dedup = ClientLogic.CallMetricsSnapshot("P2P", "p2p", 35, 0.0, 28)
        assertEquals("P2P", dedup.routeSummary())
        assertEquals("P2P · 35 ms", dedup.compactPillSummary("Connecting…"))

        // FAIR thresholds: RTT 150..350 or loss 2.0..5.0
        assertEquals(
            ClientLogic.CallQualityTier.FAIR,
            ClientLogic.CallMetricsSnapshot("Cloudflare", "TURN", 150, 0.0, 20).qualityTier()
        )
        assertEquals(
            ClientLogic.CallQualityTier.FAIR,
            ClientLogic.CallMetricsSnapshot("Cloudflare", "TURN", 80, 2.0, 20).qualityTier()
        )

        // POOR thresholds: RTT > 350 or loss > 5.0
        assertEquals(
            ClientLogic.CallQualityTier.POOR,
            ClientLogic.CallMetricsSnapshot("Cloudflare", "TURN", 351, 0.0, 18).qualityTier()
        )
        assertEquals(
            ClientLogic.CallQualityTier.POOR,
            ClientLogic.CallMetricsSnapshot("Cloudflare", "TURN", 60, 5.1, 18).qualityTier()
        )
    }

    @Test
    fun clientCompatController_updatesChargeLimitsAndHandlesServerMessages() {
        val sent = mutableListOf<Pair<String, JSONObject>>()
        val events = mutableListOf<String>()
        val ctrl = ClientCompatController(
            prefsProvider = { throw AssertionError("prefs unused in charge test") },
            isServerOnline = { true },
            send = { t, p -> sent.add(t to p); true },
            snapshotClientRtp = { ClientCallRtpSummary() },
            applyClientWebRtcProfile = {},
            notifyEvent = { events.add(it) }
        )

        val custom = ru.gsmbridge.shared.ChargeControlProfile(lowerLimitPct = 55, upperLimitPct = 75)
        assertTrue(ctrl.applyChargeCompatProfile(custom))
        assertEquals("charge.compat_set", sent.single().first)
        assertEquals(55, ClientService.serverChargeProfile.lowerLimitPct)
        assertEquals(75, ClientService.serverChargeProfile.upperLimitPct)
        assertEquals(listOf("charge_compat"), events)

        val stateMsg = JSONObject().put(
            "charge_profile",
            ru.gsmbridge.shared.ChargeControlProfile(lowerLimitPct = 50, upperLimitPct = 85).toJson()
        )
        assertTrue(ctrl.handleServerMessage("charge.compat_state", stateMsg))
        assertEquals(50, ClientService.serverChargeProfile.lowerLimitPct)
        assertEquals(85, ClientService.serverChargeProfile.upperLimitPct)
        assertFalse(ctrl.handleServerMessage("unknown.msg", JSONObject()))
    }
}
