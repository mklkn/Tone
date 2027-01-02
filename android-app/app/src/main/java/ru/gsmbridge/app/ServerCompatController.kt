package ru.gsmbridge.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeCompatEngine
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.ChargeDiagState
import ru.gsmbridge.shared.ServerAudioProfile

/**
 * Owns Tone Server's Audio & Charge compatibility probing, telemetry payloads, and peer commands,
 * keeping [BridgeService] focused on signaling and call/SMS routing.
 */
internal class ServerCompatController(
    private val context: Context,
    private val config: BridgeConfig,
    private val scope: CoroutineScope,
    private val isPeerOnline: () -> Boolean,
    private val sendPeer: (type: String, payload: JSONObject) -> Unit,
    private val emitLog: (String) -> Unit,
    private val readBatterySnapshot: () -> BatterySnapshotData,
    private val buildTelemetry: (BatterySnapshotData?) -> JSONObject,
    private val chargeLimitProvider: () -> ChargeLimitController,
    private val applyWebRtcProfile: (profile: ServerAudioProfile, probeLiveDiagOnNextCall: Boolean) -> Unit,
    private val notifyAudioCompatChanged: () -> Unit
) {
    data class BatterySnapshotData(
        val pct: Int,
        val plugged: Boolean,
        val activelyCharging: Boolean,
        val rawSnapshot: Any? = null
    )

    @Volatile private var chargeAutoTuneRunning: Boolean = false
    @Volatile private var chargeAutoTuneStatus: String = ""

    val isChargeAutoTuneRunning: Boolean get() = chargeAutoTuneRunning

    fun maybeStartFirstEnableBackgroundAutoTune(plugged: Boolean, inCall: Boolean) {
        if (!config.chargeLimitEnabled || config.chargeAutoTuned || chargeAutoTuneRunning) return
        val prof = config.chargeControlProfile
        if (!prof.autoAdapted && prof.preferredNodeId.isNotBlank()) {
            config.chargeAutoTuned = true
            return
        }
        if (!plugged || inCall) return
        runChargeAutoTuneAsync(silentBackground = true)
    }

    fun runChargeAutoTuneAsync(silentBackground: Boolean = false) {
        if (chargeAutoTuneRunning) return
        chargeAutoTuneRunning = true
        chargeAutoTuneStatus = "scanning"
        sendChargeCompatState()
        if (isPeerOnline()) sendPeer("phone.telemetry", buildTelemetry(null))
        scope.launch {
            try {
                val preBat = readBatterySnapshot()
                val curLimits = config.chargeControlProfile.normalized()
                val shouldKeepWinner = config.chargeLimitEnabled && preBat.pct >= curLimits.upperLimitPct
                val tuneRes = chargeLimitProvider().withExclusiveControl {
                    RootHelper.autoTuneChargeNodes(
                        context = context,
                        profile = config.chargeControlProfile,
                        keepWinnerApplied = shouldKeepWinner,
                        onProgress = { tested, total, label ->
                            chargeAutoTuneStatus = "$tested/$total: $label"
                            sendChargeCompatState()
                        }
                    )
                }
                val caps = tuneRes.capabilities
                val bestProfile = tuneRes.bestProfile
                config.chargeCapabilities = caps
                config.chargeControlProfile = bestProfile
                config.chargeAutoTuned = true
                val bestNode = caps.availableNodes.firstOrNull { it.id == bestProfile.preferredNodeId }
                val resultTag = if (bestNode != null) {
                    val maStr = bestNode.measuredMa?.let { m -> if (m > 0) "+$m" else "$m" } ?: ""
                    "done|${bestNode.verifiedOutcome}|${bestNode.shortLabel()}|$maStr"
                } else {
                    "done|none||"
                }
                val b = readBatterySnapshot()
                if (tuneRes.winnerKeptEngaged && bestProfile.preferredNodeId.isNotBlank()) {
                    chargeLimitProvider().adoptVerifiedTarget(bestProfile.preferredNodeId, tuneRes.winnerOutcome)
                } else {
                    chargeLimitProvider().onProfileChanged(
                        batteryPct = b.pct,
                        plugged = b.plugged || preBat.plugged,
                        activelyCharging = b.activelyCharging,
                        alreadyRestored = true
                    )
                }
                emitLog("Charge compat auto-tune (${if (silentBackground) "auto" else "manual"}) selected: ${bestProfile.shortSummary()} ($resultTag)")
                chargeAutoTuneRunning = false
                chargeAutoTuneStatus = resultTag
                sendChargeCompatState(applied = !silentBackground)
                if (isPeerOnline()) sendPeer("phone.telemetry", buildTelemetry(b))
            } catch (t: Throwable) {
                emitLog("Charge compat auto-tune failed: ${t.message ?: t.javaClass.simpleName}")
                chargeAutoTuneRunning = false
                chargeAutoTuneStatus = "done|error||"
                sendChargeCompatState()
                if (isPeerOnline()) sendPeer("phone.telemetry", buildTelemetry(null))
            }
        }
    }

    fun persistBatteryCalibrationIfLearned(reading: BatteryCurrentReading) {
        if (reading.detectedUnit != ChargeCompatConstants.UNIT_UNKNOWN &&
            reading.detectedUnit != config.detectedBatteryUnit
        ) {
            config.detectedBatteryUnit = reading.detectedUnit
        }
        if (reading.learnedPolarity != ChargeCompatConstants.POLARITY_UNKNOWN &&
            reading.learnedPolarity != config.detectedBatteryPolarity
        ) {
            config.detectedBatteryPolarity = reading.learnedPolarity
        }
    }

    fun buildChargeCompatStatePayload(applied: Boolean = false): JSONObject {
        val bat = readBatterySnapshot()
        val prof = config.chargeControlProfile.normalized()
        val chargeLimit = chargeLimitProvider()
        val reading = RootHelper.readBatteryCurrentSnapshot(
            context,
            profile = prof,
            chargeLimitPaused = chargeLimit.isPauseOrProbing
        )
        persistBatteryCalibrationIfLearned(reading)
        val caps = config.chargeCapabilities
        val issues = ChargeCompatEngine.analyzeChargeState(
            caps = caps,
            profile = prof,
            enabled = config.chargeLimitEnabled,
            paused = chargeLimit.paused == true,
            mode = chargeLimit.mode,
            batteryPct = bat.pct,
            plugged = bat.plugged,
            normalizedMa = reading.normalizedMa,
            flow = reading.flow,
            unsupported = chargeLimit.unsupported
        )
        val diagState = ChargeDiagState(
            enabled = config.chargeLimitEnabled,
            paused = chargeLimit.paused == true,
            mode = chargeLimit.mode,
            activeNodeId = chargeLimit.lastTarget.orEmpty(),
            batteryPct = bat.pct,
            plugged = bat.plugged,
            rawCurrentValue = reading.rawValue,
            normalizedCurrentMa = reading.normalizedMa,
            currentFlow = reading.flow.name,
            detectedUnit = reading.detectedUnit,
            detectedPolarity = reading.detectedPolarity,
            stallRecoveriesCount = chargeLimit.stallRecoveriesCount,
            lastError = chargeLimit.lastError,
            detectedIssues = issues,
            autoTuneRunning = chargeAutoTuneRunning,
            autoTuneStatus = chargeAutoTuneStatus
        )
        return JSONObject().apply {
            caps?.let { put("capabilities", it.toJson()) }
            put("charge_profile", prof.toJson())
            put("charge_state", diagState.toJson())
            if (applied) put("applied", true)
        }
    }

    fun sendChargeCompatState(applied: Boolean = false) {
        if (!isPeerOnline()) return
        sendPeer("charge.compat_state", buildChargeCompatStatePayload(applied))
    }

    fun probeChargeCompatAsync(applyIfNotExplicit: Boolean = false, forceApplyRecommended: Boolean = false) {
        scope.launch {
            val caps = runCatching {
                RootHelper.probeChargeCapabilities(
                    context,
                    config.chargeControlProfile,
                    chargeLimitPaused = chargeLimitProvider().isPauseOrProbing
                )
            }.getOrNull() ?: return@launch
            config.chargeCapabilities = caps
            if (forceApplyRecommended || (applyIfNotExplicit && !config.hasExplicitChargeProfile)) {
                val rec = ChargeCompatEngine.recommendInitialProfile(caps)
                config.chargeControlProfile = rec
                emitLog("Charge compat profile auto-selected (${caps.socFamily}): ${rec.shortSummary()} (${caps.writableNodes().size} writable nodes)")
            } else {
                emitLog("Charge compat probe: ${caps.writableNodes().size} writable nodes, unit=${caps.detectedCurrentUnit}, pol=${caps.detectedPolarity}")
            }
            sendChargeCompatState()
        }
    }

    fun buildAudioCompatPayload(hardFailureAlert: Boolean = false, applied: Boolean = false): JSONObject =
        JSONObject().apply {
            config.serverAudioCapabilities?.let { put("capabilities", it.toJson()) }
            put("server_profile", config.serverAudioProfile.toJson())
            config.lastCallAudioReport?.let { put("last_report", it.toJson()) }
            put("hard_failure_alert", hardFailureAlert)
            if (applied) put("applied", true)
        }

    fun sendAudioCompatState(hardFailureAlert: Boolean = false, applied: Boolean = false) {
        if (!isPeerOnline()) return
        sendPeer("audio.compat_state", buildAudioCompatPayload(hardFailureAlert, applied))
    }

    fun onAudioCallReport(report: CallAudioReport) {
        config.lastCallAudioReport = report
        if (report.detectedIssues.isNotEmpty()) {
            emitLog("Audio compat report (${report.direction}, ${report.durationSec}s): issues=${report.detectedIssues.joinToString(",")}")
        }
        sendAudioCompatState(hardFailureAlert = report.hasHardTechnicalFailure())
        notifyAudioCompatChanged()
    }

    fun probeAudioCompatAsync(applyIfNotExplicit: Boolean = false, forceApplyRecommended: Boolean = false) {
        scope.launch {
            val safeRec = BridgeInCallService.currentCall == null
            val caps = runCatching { AudioCompatProber.probeCapabilities(context, safeToOpenAudioRecord = safeRec) }
                .getOrNull() ?: return@launch
            config.serverAudioCapabilities = caps
            if (forceApplyRecommended || (applyIfNotExplicit && !config.hasExplicitServerAudioProfile)) {
                val recommended = AudioCompatEngine.recommendInitialServerProfile(caps)
                config.serverAudioProfile = recommended
                applyWebRtcProfile(recommended, false)
                emitLog("Audio compat profile auto-selected (${caps.socFamily}/${caps.romFamily}): ${recommended.shortSummary()}")
            } else {
                emitLog("Audio compat probe: ${caps.socFamily}/${caps.romFamily} telTx=${caps.hasTelephonyTxDevice} rates=${caps.telephonyTxRates} policy=${caps.policySource}")
            }
            sendAudioCompatState()
            notifyAudioCompatChanged()
        }
    }

    fun resetAudioCompatToAutoAsync() {
        scope.launch {
            val caps = config.serverAudioCapabilities
                ?: runCatching { AudioCompatProber.probeCapabilities(context, safeToOpenAudioRecord = BridgeInCallService.currentCall == null) }
                    .getOrNull()
                    ?.also { config.serverAudioCapabilities = it }
            val recommended = if (caps != null) {
                AudioCompatEngine.recommendInitialServerProfile(caps)
            } else {
                ServerAudioProfile()
            }
            config.serverAudioProfile = recommended
            applyWebRtcProfile(recommended, true)
            emitLog("Audio compat reset to auto: ${recommended.shortSummary()}")
            sendAudioCompatState(applied = true)
            notifyAudioCompatChanged()
        }
    }

    /** Handles `audio.compat_*` and `charge.compat_*` peer commands; returns true if handled. */
    fun handleCommand(type: String, p: JSONObject): Boolean {
        when (type) {
            "audio.compat_get" -> {
                if (config.serverAudioCapabilities == null) {
                    probeAudioCompatAsync(applyIfNotExplicit = !config.hasExplicitServerAudioProfile)
                } else {
                    sendAudioCompatState()
                }
            }
            "audio.compat_probe" -> {
                probeAudioCompatAsync(applyIfNotExplicit = false, forceApplyRecommended = false)
            }
            "audio.compat_set" -> {
                val profileObj = p.optJSONObject("server_profile")
                if (profileObj != null) {
                    val nextProfile = ServerAudioProfile.fromJson(profileObj).copy(autoAdapted = false)
                    config.serverAudioProfile = nextProfile
                    applyWebRtcProfile(nextProfile, true)
                    if (BridgeInCallService.currentCall != null && config.routingMode != "phone_and_pc") {
                        BridgeInCallService.instance?.reapplySilentAudioIfActive()
                    }
                    emitLog("Audio compat profile updated by client: ${nextProfile.shortSummary()}")
                    sendAudioCompatState(applied = true)
                    notifyAudioCompatChanged()
                }
            }
            "audio.compat_reset" -> {
                resetAudioCompatToAutoAsync()
            }
            "charge.compat_get" -> {
                if (config.chargeCapabilities == null) {
                    probeChargeCompatAsync(applyIfNotExplicit = !config.hasExplicitChargeProfile)
                } else {
                    sendChargeCompatState()
                }
            }
            "charge.compat_probe" -> {
                probeChargeCompatAsync(applyIfNotExplicit = false, forceApplyRecommended = false)
            }
            "charge.compat_autotune" -> {
                runChargeAutoTuneAsync(silentBackground = false)
            }
            "charge.compat_set" -> {
                val profileObj = p.optJSONObject("charge_profile")
                if (profileObj != null) {
                    val nextProf = ChargeControlProfile.fromJson(profileObj).copy(autoAdapted = false)
                    config.chargeControlProfile = nextProf
                    config.chargeAutoTuned = true
                    if (nextProf.currentPolarity == ChargeCompatConstants.POLARITY_INVERTED ||
                        nextProf.currentPolarity == ChargeCompatConstants.POLARITY_NORMAL
                    ) {
                        config.detectedBatteryPolarity = nextProf.currentPolarity
                        RootHelper.seedLearnedBatteryCalibration(config.detectedBatteryUnit, nextProf.currentPolarity)
                    }
                    scope.launch {
                        val b = readBatterySnapshot()
                        chargeLimitProvider().onProfileChanged(b.pct, b.plugged, b.activelyCharging)
                        emitLog("Charge compat profile updated by client: ${nextProf.shortSummary()}")
                        sendChargeCompatState(applied = true)
                        sendPeer("phone.telemetry", buildTelemetry(b))
                    }
                }
            }
            "charge.compat_reset" -> {
                scope.launch {
                    config.chargeAutoTuned = false
                    config.detectedBatteryUnit = ChargeCompatConstants.UNIT_UNKNOWN
                    config.detectedBatteryPolarity = ChargeCompatConstants.POLARITY_UNKNOWN
                    RootHelper.resetLearnedBatteryCalibration()
                    val caps = runCatching {
                        RootHelper.probeChargeCapabilities(
                            context,
                            ChargeControlProfile(),
                            chargeLimitPaused = chargeLimitProvider().isPauseOrProbing
                        )
                    }.getOrNull()?.also { config.chargeCapabilities = it }
                        ?: config.chargeCapabilities
                    val rec = if (caps != null) ChargeCompatEngine.recommendInitialProfile(caps) else ChargeControlProfile()
                    config.chargeControlProfile = rec
                    val b = readBatterySnapshot()
                    chargeLimitProvider().onProfileChanged(b.pct, b.plugged, b.activelyCharging)
                    emitLog("Charge compat reset to auto: ${rec.shortSummary()}")
                    sendChargeCompatState(applied = true)
                    sendPeer("phone.telemetry", buildTelemetry(b))
                }
            }
            "charge.compat_restore_now" -> {
                scope.launch {
                    chargeLimitProvider().forceRestoreNow()
                    val b = readBatterySnapshot()
                    sendChargeCompatState(applied = true)
                    sendPeer("phone.telemetry", buildTelemetry(b))
                }
            }
            else -> return false
        }
        return true
    }
}
