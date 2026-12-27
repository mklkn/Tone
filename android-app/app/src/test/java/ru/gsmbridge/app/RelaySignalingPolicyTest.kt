package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.ChannelProbes
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.SharedHelpers

class RelaySignalingPolicyTest {

    @Test
    fun shouldRotateSocket_respectsThresholdIntervalAndFailureBackoff() {
        val t0 = 100_000L
        assertFalse(CfE2eWsClient.shouldRotateSocket(0L, 10_000L, 4_500L, 0L, 0L, t0))
        assertFalse(CfE2eWsClient.shouldRotateSocket(4_500L, 4_499L, 4_500L, 0L, 0L, t0))
        assertTrue(CfE2eWsClient.shouldRotateSocket(4_500L, 4_500L, 4_500L, 0L, 0L, t0))
        assertFalse(CfE2eWsClient.shouldRotateSocket(4_500L, 8_000L, 4_500L, t0 - 300L, 0L, t0))
        assertTrue(CfE2eWsClient.shouldRotateSocket(4_500L, 8_000L, 4_500L, t0 - 700L, 0L, t0))
        assertFalse(CfE2eWsClient.shouldRotateSocket(4_500L, 8_000L, 4_500L, 0L, t0 - 3_000L, t0))
        assertTrue(CfE2eWsClient.shouldRotateSocket(4_500L, 8_000L, 4_500L, 0L, t0 - 6_000L, t0))
        // Age-based rotation triggers at 45s even when idle (0 bytes)
        assertFalse(CfE2eWsClient.shouldRotateSocket(4_000L, 100L, 4_000L, 0L, 0L, t0, socketOpenedMonoMs = t0 - 30_000L))
        assertTrue(CfE2eWsClient.shouldRotateSocket(4_000L, 100L, 4_000L, 0L, 0L, t0, socketOpenedMonoMs = t0 - 45_000L))
    }

    @Test
    fun isReplacedByActiveRotation_suppressesFalseDisconnectOnlyDuringOwnHandoff() {
        assertTrue(CfE2eWsClient.isReplacedByActiveRotation(4000, "replaced", hasRotatingSocket = true, stopping = false))
        assertFalse(CfE2eWsClient.isReplacedByActiveRotation(4000, "replaced", hasRotatingSocket = false, stopping = false))
        assertFalse(CfE2eWsClient.isReplacedByActiveRotation(4000, "replaced", hasRotatingSocket = true, stopping = true))
        assertFalse(CfE2eWsClient.isReplacedByActiveRotation(1000, "normal", hasRotatingSocket = true, stopping = false))
    }

    @Test
    fun mqttRotation_respectsThresholdAndBackoff() {
        val t0 = 150_000L
        assertFalse(MqttE2eClient.shouldRotateSocket(4_499L, 4_500L, 0L, 0L, t0))
        assertTrue(MqttE2eClient.shouldRotateSocket(4_500L, 4_500L, 0L, 0L, t0))
        assertFalse(MqttE2eClient.shouldRotateSocket(6_000L, 4_500L, t0 - 200L, 0L, t0))
        assertFalse(MqttE2eClient.shouldRotateSocket(6_000L, 4_500L, 0L, t0 - 2_000L, t0))
        assertTrue(MqttE2eClient.shouldRotateSocket(6_000L, 4_500L, t0 - 800L, t0 - 6_000L, t0))
        // Age-based rotation triggers at 45s even on idle MQTT socket
        assertFalse(MqttE2eClient.shouldRotateSocket(100L, 4_000L, 0L, 0L, t0, socketOpenedMonoMs = t0 - 30_000L))
        assertTrue(MqttE2eClient.shouldRotateSocket(100L, 4_000L, 0L, 0L, t0, socketOpenedMonoMs = t0 - 45_000L))
    }

    @Test
    fun tailscaleProbe_treatsPeerResetAsReachableWireGuardTunnel() {
        val ok = ChannelProbes.classifyTailscaleConnectException("failed to connect: ECONNREFUSED (Connection refused)", 28L)
        assertTrue(ok.ok)
        assertEquals(28L, ok.rttMs)

        val fail = ChannelProbes.classifyTailscaleConnectException("ENETUNREACH (Network is unreachable)", 2500L)
        assertFalse(fail.ok)
        assertEquals(-1L, fail.rttMs)
    }

    @Test
    fun shouldForwardLogToPeer_keepsMilestonesAndDropsCandidateSpamOnRelays() {
        assertTrue(BridgeService.shouldForwardLogToPeer("p2p", "WebRTC ICE cand: host udp lan"))
        assertFalse(BridgeService.shouldForwardLogToPeer("cf", "WebRTC ICE cand: relay udp pub"))
        assertFalse(BridgeService.shouldForwardLogToPeer("mqtt", "WebRTC AudioTrack setPreferredDevice=true"))
        assertTrue(BridgeService.shouldForwardLogToPeer("cf", "WebRTC offer received (call=abc, intent=dial)"))
        assertTrue(BridgeService.shouldForwardLogToPeer("cf", "WebRTC ICE: CONNECTED"))
        assertTrue(BridgeService.shouldForwardLogToPeer("cf", "Pre-connect ICE timeout (15s)"))
        assertTrue(BridgeService.shouldForwardLogToPeer("cf", "Cloudflare WebRTC/E2E decrypt or replay drop (420B)"))
    }

    @Test
    fun shouldSendPeriodicTelemetry_throttlesUnchangedStateOnRelays() {
        val t0 = 50_000L
        assertTrue(BridgeService.shouldSendPeriodicTelemetry("p2p", t0, t0 + 20_000L, "sig1", "sig1"))
        assertTrue(BridgeService.shouldSendPeriodicTelemetry("vps", t0, t0 + 20_000L, "sig1", "sig1"))
        assertFalse(BridgeService.shouldSendPeriodicTelemetry("cf", t0, t0 + 20_000L, "sig1", "sig1"))
        assertTrue(BridgeService.shouldSendPeriodicTelemetry("cf", t0, t0 + 20_000L, "sig1", "sig2"))
        assertTrue(BridgeService.shouldSendPeriodicTelemetry("cf", t0, t0 + 60_000L, "sig1", "sig1"))
        assertFalse(BridgeService.shouldSendPeriodicTelemetry("mqtt", t0, t0 + 40_000L, "sig1", "sig1"))
    }

    @Test
    fun shouldSkipIceCandidateForRelay_skipsOnlyHostTcpOnWanRelays() {
        val hostTcp = "candidate:1 1 tcp 1518280447 192.168.1.5 9 typ host tcptype active"
        val hostUdp = "candidate:2 1 udp 2122260223 192.168.1.5 51234 typ host"
        val relayUdp = "candidate:3 1 udp 41885439 162.159.193.1 44321 typ relay raddr 0.0.0.0 rport 0"
        val srflxUdp = "candidate:4 1 udp 1686052607 91.1.2.3 51234 typ srflx raddr 192.168.1.5 rport 51234"

        assertTrue(SharedHelpers.shouldSkipIceCandidateForRelay("cf", hostTcp))
        assertTrue(SharedHelpers.shouldSkipIceCandidateForRelay("mqtt", hostTcp))
        assertFalse(SharedHelpers.shouldSkipIceCandidateForRelay("p2p", hostTcp))
        assertFalse(SharedHelpers.shouldSkipIceCandidateForRelay("cf", hostUdp))
        assertFalse(SharedHelpers.shouldSkipIceCandidateForRelay("cf", relayUdp))
        assertFalse(SharedHelpers.shouldSkipIceCandidateForRelay("cf", srflxUdp))
    }
}
