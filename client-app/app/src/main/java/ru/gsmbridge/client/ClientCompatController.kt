package ru.gsmbridge.client

import android.os.Build
import org.json.JSONObject
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ChargeCapabilities
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.ChargeDiagState
import ru.gsmbridge.shared.ClientAudioProfile
import ru.gsmbridge.shared.DeviceAudioCapabilities
import ru.gsmbridge.shared.ServerAudioProfile
import ru.gsmbridge.shared.SharedHelpers

/**
 * Owns Tone Client's Audio & Charge compatibility peer state handling and commands,
 * keeping [ClientService] focused on connection failover, calls, and SMS.
 */
internal class ClientCompatController(
    private val prefsProvider: () -> ClientPrefs,
    private val isServerOnline: () -> Boolean,
    private val send: (type: String, payload: JSONObject) -> Boolean,
    private val snapshotClientRtp: () -> ClientCallRtpSummary,
    private val applyClientWebRtcProfile: (ClientAudioProfile) -> Unit,
    private val notifyEvent: (String) -> Unit
) {
    /** Handles `audio.compat_state` and `charge.compat_state` messages from Tone Server. */
    fun handleServerMessage(type: String, p: JSONObject): Boolean {
        when (type) {
            "audio.compat_state" -> {
                p.optJSONObject("capabilities")?.let {
                    ClientService.serverAudioCapabilities = DeviceAudioCapabilities.fromJson(it)
                }
                p.optJSONObject("server_profile")?.let {
                    ClientService.serverAudioProfile = ServerAudioProfile.fromJson(it)
                }
                p.optJSONObject("last_report")?.let { rawRep ->
                    val base = CallAudioReport.fromJson(rawRep)
                    if (base != null) {
                        val rtp = snapshotClientRtp()
                        val merged = base.copy(
                            clientInboundRtpPackets = if (rtp.inboundPackets >= 0L) rtp.inboundPackets else base.clientInboundRtpPackets,
                            clientOutboundRtpPackets = if (rtp.outboundPackets >= 0L) rtp.outboundPackets else base.clientOutboundRtpPackets,
                            clientInboundAudioLevel = if (rtp.inboundAudioLevel >= 0.0) rtp.inboundAudioLevel else base.clientInboundAudioLevel,
                            clientOutboundAudioLevel = if (rtp.outboundAudioLevel >= 0.0) rtp.outboundAudioLevel else base.clientOutboundAudioLevel,
                            clientIceConnected = rtp.iceConnected || base.clientIceConnected,
                            clientAudioFocusLost = rtp.audioFocusLost || base.clientAudioFocusLost,
                            clientBtScoFailed = rtp.btScoFailed || base.clientBtScoFailed,
                            clientProfileUsed = prefsProvider().clientAudioProfile
                        ).withAnalyzedIssues()
                        ClientService.lastMergedCallReport = merged
                        val reportDismissed = merged.timestampMs > 0L && merged.timestampMs == ClientService.dismissedAudioReportTs
                        ClientService.pendingHardAudioFailure = !reportDismissed &&
                            (merged.hasHardTechnicalFailure() || p.optBoolean("hard_failure_alert", false))
                    }
                }
                if (p.optBoolean("applied", false)) {
                    ClientService.pendingHardAudioFailure = false
                }
                notifyEvent("audio_compat")
                return true
            }
            "charge.compat_state" -> {
                p.optJSONObject("capabilities")?.let {
                    ClientService.serverChargeCapabilities = ChargeCapabilities.fromJson(it)
                }
                p.optJSONObject("charge_profile")?.let {
                    ClientService.serverChargeProfile = ChargeControlProfile.fromJson(it)
                }
                p.optJSONObject("charge_state")?.let {
                    ClientService.serverChargeDiagState = ChargeDiagState.fromJson(it)
                }
                notifyEvent("charge_compat")
                return true
            }
            else -> return false
        }
    }

    fun requestAudioCompatState(): Boolean =
        isServerOnline() && send("audio.compat_get", JSONObject())

    fun requestAudioCompatProbe(): Boolean =
        isServerOnline() && send("audio.compat_probe", JSONObject())

    fun applyAudioCompatProfiles(
        nextServer: ServerAudioProfile?,
        nextClient: ClientAudioProfile?
    ): Boolean {
        if (nextClient != null) {
            prefsProvider().clientAudioProfile = nextClient
            applyClientWebRtcProfile(nextClient)
        }
        var sent = true
        if (nextServer != null) {
            if (isServerOnline()) {
                val norm = nextServer.normalized()
                sent = send("audio.compat_set", JSONObject().put("server_profile", norm.toJson()))
                if (sent) ClientService.serverAudioProfile = norm
            } else {
                sent = false
            }
        }
        if (sent) {
            ClientService.pendingHardAudioFailure = false
            ClientService.lastMergedCallReport?.timestampMs?.takeIf { it > 0L }?.let {
                ClientService.dismissedAudioReportTs = it
            }
        }
        notifyEvent("audio_compat")
        return sent
    }

    fun dismissAudioCompatAlert() {
        ClientService.pendingHardAudioFailure = false
        ClientService.lastMergedCallReport?.timestampMs?.takeIf { it > 0L }?.let {
            ClientService.dismissedAudioReportTs = it
        }
        notifyEvent("audio_compat")
    }

    fun resetAudioCompatProfiles(): Boolean {
        val socMfg = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""
        val socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        val soc = AudioCompatEngine.detectSocFamily(
            Build.HARDWARE.orEmpty(),
            Build.BOARD.orEmpty(),
            socMfg,
            socModel
        )
        val autoClient = AudioCompatEngine.recommendInitialClientProfile(
            romFamily = SharedHelpers.detectRomFamily(),
            socFamily = soc,
            sdkInt = Build.VERSION.SDK_INT
        )
        prefsProvider().clientAudioProfile = autoClient
        applyClientWebRtcProfile(autoClient)
        ClientService.pendingHardAudioFailure = false
        ClientService.dismissedAudioReportTs = 0L
        ClientService.triedAudioPairKeys.clear()
        val sent = if (isServerOnline()) send("audio.compat_reset", JSONObject()) else false
        notifyEvent("audio_compat")
        return sent
    }

    fun requestChargeCompatState(): Boolean =
        isServerOnline() && send("charge.compat_get", JSONObject())

    fun requestChargeCompatProbe(): Boolean =
        isServerOnline() && send("charge.compat_probe", JSONObject())

    fun requestChargeCompatAutoTune(): Boolean =
        isServerOnline() && send("charge.compat_autotune", JSONObject())

    fun applyChargeCompatProfile(profile: ChargeControlProfile): Boolean {
        if (!isServerOnline()) return false
        val norm = profile.normalized()
        val sent = send("charge.compat_set", JSONObject().put("charge_profile", norm.toJson()))
        if (sent) ClientService.serverChargeProfile = norm
        notifyEvent("charge_compat")
        return sent
    }

    fun resetChargeCompatProfile(): Boolean =
        isServerOnline() && send("charge.compat_reset", JSONObject())

    fun forceRestoreServerCharging(): Boolean =
        isServerOnline() && send("charge.compat_restore_now", JSONObject())
}
