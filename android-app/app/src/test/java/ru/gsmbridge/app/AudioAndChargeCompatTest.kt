package ru.gsmbridge.app

import android.media.AudioAttributes
import android.media.MediaRecorder
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.AudioCompatConstants
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ChargeCapabilities
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeCompatEngine
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.ChargeNodeInfo
import ru.gsmbridge.shared.ClientAudioProfile
import ru.gsmbridge.shared.CurrentFlow
import ru.gsmbridge.shared.DeviceAudioCapabilities
import ru.gsmbridge.shared.FlingerTxTrackState
import ru.gsmbridge.shared.ServerAudioProfile
import ru.gsmbridge.shared.SharedHelpers

class AudioAndChargeCompatTest {

    @Test
    fun detectSocFamily_identifiesMajorAndroidVendors() {
        assertEquals(AudioCompatConstants.SOC_MTK, AudioCompatEngine.detectSocFamily("mt6785", "begonia"))
        assertEquals(AudioCompatConstants.SOC_QCOM, AudioCompatEngine.detectSocFamily("qcom", "kalama", "Qualcomm"))
        assertEquals(AudioCompatConstants.SOC_EXYNOS, AudioCompatEngine.detectSocFamily("exynos2100", "universal2100"))
        assertEquals(AudioCompatConstants.SOC_TENSOR, AudioCompatEngine.detectSocFamily("zuma", "shiba", "Google"))
        assertEquals(AudioCompatConstants.SOC_KIRIN, AudioCompatEngine.detectSocFamily("kirin990", "hi3690"))
        assertEquals(AudioCompatConstants.SOC_OTHER, AudioCompatEngine.detectSocFamily("generic", "emu"))
    }

    @Test
    fun parseAudioPolicyCapabilities_extractsIncallMusicRatesAndMonoOnly() {
        val xml = """
            <mixPort name="incall_music_uplink" role="source">
                <profile name="" format="AUDIO_FORMAT_PCM_16_BIT"
                         samplingRates="8000,16000"
                         channelMasks="AUDIO_CHANNEL_OUT_MONO"/>
            </mixPort>
            <devicePort tagName="Telephony Tx" type="AUDIO_DEVICE_OUT_TELEPHONY_TX" role="sink">
            </devicePort>
        """.trimIndent()

        val summary = AudioCompatEngine.parseAudioPolicyCapabilities(xml)
        assertTrue(summary.hasIncallMusicProfile)
        assertTrue(summary.hasTelephonyTxPort)
        assertEquals(listOf(8000, 16000), summary.rates)
        assertTrue(summary.supportsMono)
        assertFalse(summary.supportsStereo)
    }

    @Test
    fun parseFlingerAndAudioDumps_detectCallMutingAndGainInf() {
        val audioDump = """
            01-01 12:00:01:000 new player piid:101 uid/pid:10234/5678
            01-01 12:00:02:000 call: muting player piid:101 u/pid:10234/5678
        """.trimIndent()
        assertTrue(AudioCompatEngine.parseAudioCallMuted(audioDump, uid = 10234, pid = 5678))
        assertFalse(AudioCompatEngine.parseAudioCallMuted(audioDump, uid = 99999, pid = 1111))
        // Prefix collision regression: uid=1023 or pid=567 must NOT match u/pid:10234/5678!
        assertFalse(AudioCompatEngine.parseAudioCallMuted(audioDump, uid = 1023, pid = 567))

        val flingerDump = """
            Output thread 0xb400007a, name AudioOut_25, tid 4100, type 0 (MIXER)
            AudioStreamOut flags: AUDIO_OUTPUT_FLAG_INCALL_MUSIC
            Track 42 uid 10234 gainDb=-inf
        """.trimIndent()
        assertTrue(AudioCompatEngine.parseFlingerTxGainInf(flingerDump, uid = 10234))
        assertFalse(AudioCompatEngine.parseFlingerTxGainInf(flingerDump, uid = 10999))
    }

    @Test
    fun recommendInitialServerProfile_adaptsToMtkVsSamsungMonoVsVoiceCallFallback() {
        val redmiCaps = DeviceAudioCapabilities(
            socFamily = AudioCompatConstants.SOC_MTK,
            romFamily = "MIUI/HyperOS",
            hasTelephonyTxDevice = true,
            telephonyTxRates = listOf(16000, 48000),
            telephonyTxStereo = true,
            telephonyTxMono = true,
            voiceDownlinkOk = true
        )
        val redmiProf = AudioCompatEngine.recommendInitialServerProfile(redmiCaps)
        assertEquals(AudioCompatConstants.RX_VOICE_DOWNLINK, redmiProf.rxSource)
        assertEquals(48_000, redmiProf.txSampleRate)
        assertTrue(redmiProf.txStereo)
        assertTrue(redmiProf.afterAnswerFreshTrack)
        assertEquals(AudioCompatConstants.SILENCE_MTK_HAL, redmiProf.silenceMode)

        val samsungMonoCaps = DeviceAudioCapabilities(
            socFamily = AudioCompatConstants.SOC_EXYNOS,
            romFamily = "OneUI",
            hasTelephonyTxDevice = true,
            telephonyTxRates = listOf(8000, 16000),
            telephonyTxStereo = false,
            telephonyTxMono = true,
            voiceDownlinkOk = false,
            voiceCallOk = true
        )
        val samsungProf = AudioCompatEngine.recommendInitialServerProfile(samsungMonoCaps)
        assertEquals(AudioCompatConstants.RX_VOICE_CALL, samsungProf.rxSource)
        assertEquals(16_000, samsungProf.txSampleRate)
        assertFalse(samsungProf.txStereo)
        assertEquals(AudioCompatConstants.SILENCE_AOSP_ONLY, samsungProf.silenceMode)
    }

    @Test
    fun buildCandidateQueue_prioritizesHardFailureFixesAndSkipsTriedProfiles() {
        val srv = ServerAudioProfile(afterAnswerFreshTrack = false)
        val cli = ClientAudioProfile()
        val hardReport = CallAudioReport(
            durationSec = 10,
            txCallMuted = true,
            rxInitError = "AudioRecord init failed",
            serverProfileUsed = srv
        ).withAnalyzedIssues()

        assertTrue(hardReport.hasHardTechnicalFailure())
        assertTrue(AudioCompatConstants.ISSUE_TX_CALL_MUTED in hardReport.detectedIssues)
        assertTrue(AudioCompatConstants.ISSUE_RX_INIT_FAILED in hardReport.detectedIssues)

        val autoQueue = AudioCompatEngine.buildCandidateQueue(
            caps = null,
            currentServer = srv,
            currentClient = cli,
            symptom = AudioCompatConstants.SYMPTOM_AUTO_HARD_FAIL,
            report = hardReport
        )
        assertTrue(autoQueue.isNotEmpty())
        assertTrue(autoQueue.any { it.reasonCode == AudioCompatConstants.REASON_RX_VOICE_CALL })
        assertTrue(autoQueue.any { it.reasonCode == AudioCompatConstants.REASON_ENABLE_AFTER_ANSWER })

        // Passing already-tried key excludes it from next suggestions.
        val firstKey = autoQueue.first().pairKey(srv, cli)
        val nextQueue = AudioCompatEngine.buildCandidateQueue(
            caps = null,
            currentServer = srv,
            currentClient = cli,
            symptom = AudioCompatConstants.SYMPTOM_AUTO_HARD_FAIL,
            report = hardReport,
            triedKeys = setOf(firstKey)
        )
        assertTrue(nextQueue.none { it.pairKey(srv, cli) == firstKey })
    }

    @Test
    fun anonymizedAudioReportJson_isValidAndContainsNoPiiKeys() {
        val json = AudioCompatEngine.buildAnonymizedReportJson(
            caps = DeviceAudioCapabilities(deviceModel = "SM-S911B", socFamily = AudioCompatConstants.SOC_QCOM),
            serverProfile = ServerAudioProfile(),
            clientProfile = ClientAudioProfile(),
            lastReport = CallAudioReport(callIdShort = "abcdef12", direction = "incoming", durationSec = 15),
            clientModel = "Pixel 8",
            clientManufacturer = "Google",
            clientRom = "AOSP",
            clientSoc = AudioCompatConstants.SOC_TENSOR,
            clientSdk = 34,
            clientVersion = "1.1.3",
            serverVersion = "1.1.3"
        )
        val obj = JSONObject(json)
        assertEquals("tone_audio_compat_v1", obj.getString("schema"))
        assertFalse(json.contains("remote_number"))
        assertFalse(json.contains("contact_name"))
    }

    @Test
    fun webRtcBridgeHelpers_mapAudioProfilesAndDeferPolicyCorrectly() {
        assertEquals(MediaRecorder.AudioSource.VOICE_DOWNLINK, WebRtcBridge.resolveAudioSource(AudioCompatConstants.RX_VOICE_DOWNLINK))
        assertEquals(MediaRecorder.AudioSource.VOICE_CALL, WebRtcBridge.resolveAudioSource(AudioCompatConstants.RX_VOICE_CALL))
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, WebRtcBridge.resolveAudioSource(AudioCompatConstants.RX_VOICE_COMMUNICATION))

        assertEquals(AudioAttributes.USAGE_MEDIA, WebRtcBridge.resolveTxUsage(AudioCompatConstants.TX_USAGE_MEDIA))
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING, WebRtcBridge.resolveTxUsage(AudioCompatConstants.TX_USAGE_SIGNALLING))
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, WebRtcBridge.resolveTxUsage(AudioCompatConstants.TX_USAGE_VOICE_COMM))

        assertTrue(WebRtcBridge.shouldDeferPlayout(preConnect = true, afterAnswerFreshTrack = true, callAlreadyActive = false))
        assertFalse(WebRtcBridge.shouldDeferPlayout(preConnect = true, afterAnswerFreshTrack = false, callAlreadyActive = false))
        assertFalse(WebRtcBridge.shouldDeferPlayout(preConnect = true, afterAnswerFreshTrack = true, callAlreadyActive = true))
        assertFalse(WebRtcBridge.shouldDeferPlayout(preConnect = false, afterAnswerFreshTrack = true, callAlreadyActive = false))

        val p1 = ServerAudioProfile(txStereo = true).profileKey()
        val p2 = ServerAudioProfile(txStereo = false).profileKey()
        assertTrue(WebRtcBridge.shouldRecycleFactory(hasFactory = true, activeProfileKey = p1, desiredProfileKey = p2))
        assertFalse(WebRtcBridge.shouldRecycleFactory(hasFactory = true, activeProfileKey = p1, desiredProfileKey = p1))
        assertFalse(WebRtcBridge.shouldRecycleFactory(hasFactory = false, activeProfileKey = p1, desiredProfileKey = p2))
    }

    @Test
    fun bridgeInCallService_resolveUseMtkHalMuteHonorsSilenceMode() {
        assertTrue(BridgeInCallService.resolveUseMtkHalMute(AudioCompatConstants.SILENCE_MTK_HAL, hwDlMuteEnabled = false, isMtkHal = false))
        assertFalse(BridgeInCallService.resolveUseMtkHalMute(AudioCompatConstants.SILENCE_AOSP_ONLY, hwDlMuteEnabled = true, isMtkHal = true))
        assertFalse(BridgeInCallService.resolveUseMtkHalMute(AudioCompatConstants.SILENCE_NONE, hwDlMuteEnabled = true, isMtkHal = true))
        assertTrue(BridgeInCallService.resolveUseMtkHalMute(AudioCompatConstants.SILENCE_AUTO, hwDlMuteEnabled = false, isMtkHal = true))
    }

    @Test
    fun sharedHelpers_isAllowedGithubUrlEnforcesHttpsAndAllowedHosts() {
        assertTrue(SharedHelpers.isAllowedGithubUrl("https://github.com/mklkn/tone/releases/download/v1.1.3/tone-server.zip".toHttpUrl()))
        assertTrue(SharedHelpers.isAllowedGithubUrl("https://objects.githubusercontent.com/some/asset".toHttpUrl()))
        assertFalse(SharedHelpers.isAllowedGithubUrl("http://github.com/mklkn/tone/releases/latest".toHttpUrl()))
        assertFalse(SharedHelpers.isAllowedGithubUrl("https://evil.example.com/mklkn/tone".toHttpUrl()))
        assertFalse(SharedHelpers.isAllowedGithubUrl("https://user:pass@github.com/mklkn/tone".toHttpUrl()))
        assertFalse(SharedHelpers.isAllowedGithubUrl("https://github.com:8443/mklkn/tone".toHttpUrl()))
        assertFalse(SharedHelpers.isAllowedGithubUrl("https://github.com/mklkn/tone/a%5cb".toHttpUrl()))
    }

    @Test
    fun chargeCompatEngine_preservesZeroMaScalesUaVsMaAndClassifiesBypass() {
        // Zero current must stay 0 mA (never null!) so bypass never loses its mA readout.
        assertEquals(0, ChargeCompatEngine.normalizeCurrentToMa(0))
        assertNull(ChargeCompatEngine.normalizeCurrentToMa(Int.MIN_VALUE))

        // µA kernel with inverted MediaTek polarity: -850000 µA while charging -> +850 mA; +320000 µA discharging -> -320 mA.
        assertEquals(
            850,
            ChargeCompatEngine.normalizeCurrentToMa(
                rawValue = -850_000,
                detectedUnit = ChargeCompatConstants.UNIT_UA,
                detectedPolarity = ChargeCompatConstants.POLARITY_INVERTED
            )
        )
        assertEquals(
            -320,
            ChargeCompatEngine.normalizeCurrentToMa(
                rawValue = 320_000,
                detectedUnit = ChargeCompatConstants.UNIT_UA,
                detectedPolarity = ChargeCompatConstants.POLARITY_INVERTED
            )
        )

        // Samsung Exynos mA-unit kernel: 420 stays 420 mA (must NOT truncate to 0 via / 1000!).
        val inferredExynos = ChargeCompatEngine.inferCurrentUnit(420, ChargeCompatConstants.UNIT_UNKNOWN, activelyCharging = true, activelyDischarging = false)
        assertEquals(ChargeCompatConstants.UNIT_MA, inferredExynos)
        assertEquals(
            420,
            ChargeCompatEngine.normalizeCurrentToMa(
                rawValue = 420,
                detectedUnit = inferredExynos,
                detectedPolarity = ChargeCompatConstants.POLARITY_NORMAL
            )
        )

        // Near-zero bypass readings (-1 mA, 0 mA, +3 mA) must classify as IDLE_BYPASS even if status says CHARGING.
        assertEquals(CurrentFlow.IDLE_BYPASS, ChargeCompatEngine.classifyCurrentFlow(-1, statusDischarging = false, statusCharging = true))
        assertEquals(CurrentFlow.IDLE_BYPASS, ChargeCompatEngine.classifyCurrentFlow(3, statusDischarging = false, statusCharging = true))
        assertEquals(CurrentFlow.IDLE_BYPASS, ChargeCompatEngine.classifyCurrentFlow(0, statusDischarging = false, statusCharging = true))
        assertEquals(CurrentFlow.DISCHARGING, ChargeCompatEngine.classifyCurrentFlow(-280, statusDischarging = false, statusCharging = true))
        assertEquals(CurrentFlow.CHARGING, ChargeCompatEngine.classifyCurrentFlow(650, statusDischarging = false, statusCharging = true))
    }

    @Test
    fun chargeLimitController_selfHealsStalled79PercentAndDowngradesFakeDischargeToIdle() = runBlocking {
        // Scenario 1: Phone stuck at 79% after update/restart in latched USB bypass (0 mA) while paused=false.
        var restored = 0
        var flow = CurrentFlow.IDLE_BYPASS
        var ma: Int? = 0
        val ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = false,
            initialMode = "",
            setCharging = { _, _, _, _ -> true to "en_power_path" },
            isDischargingNow = { flow == CurrentFlow.DISCHARGING },
            restoreAllCharging = {
                restored++
                true to "en_power_path current_cmd"
            },
            currentReadingProvider = { ma to flow },
            delayFn = {}
        )

        // Tick 1 at 79% with 0 mA: builds stall counter (1), doesn't fire prematurely on transient tick.
        ctrl.check(batteryPct = 79, plugged = true, activelyCharging = false)
        assertEquals(0, restored)

        // Tick 2 at 79% with 0 mA: self-heals by calling restoreAllCharging!
        ctrl.check(batteryPct = 79, plugged = true, activelyCharging = false)
        assertEquals(1, restored)
        assertEquals(1, ctrl.stallRecoveriesCount)

        // Scenario 2: Slow MTK fuel gauge takes 2 samples (4.5s) to drop to DISCHARGING -> en_power_path succeeds!
        var sampleChecks = 0
        val slowMtkCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { _, _, _, mode -> true to if (mode == ChargeControlMode.DISCHARGE) "en_power_path" else "current_cmd" },
            isDischargingNow = {
                sampleChecks++
                sampleChecks >= 2 // 1st check at 2.5s still settling, 2nd check at 4.5s confirms discharge!
            },
            delayFn = {}
        )
        slowMtkCtrl.check(batteryPct = 80, plugged = true, activelyCharging = true)
        assertEquals(true, slowMtkCtrl.paused)
        assertEquals("discharge", slowMtkCtrl.mode)
        assertEquals("en_power_path", slowMtkCtrl.lastTarget)

        // Scenario 3: Paused in "discharge" mode, but current hovers at 0..3 mA (IDLE_BYPASS) for 3 ticks -> honestly switches mode to "idle".
        var bypassMa: Int? = 2
        var bypassFlow = CurrentFlow.IDLE_BYPASS
        val honestCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            initialLastTarget = "current_cmd",
            setCharging = { _, _, _, _ -> true to "current_cmd" },
            isDischargingNow = { false },
            currentReadingProvider = { bypassMa to bypassFlow },
            delayFn = {}
        )
        honestCtrl.check(batteryPct = 79, plugged = true, activelyCharging = false)
        honestCtrl.check(batteryPct = 79, plugged = true, activelyCharging = false)
        assertEquals("discharge", honestCtrl.mode)
        honestCtrl.check(batteryPct = 79, plugged = true, activelyCharging = false)
        assertEquals("idle", honestCtrl.mode)
    }

    @Test
    fun chargeCompatEngine_buildsCandidatesForAllSymptoms() {
        val caps = ChargeCapabilities(
            socFamily = AudioCompatConstants.SOC_QCOM,
            rootAvailable = true,
            availableNodes = listOf(
                ChargeNodeInfo("/sys/class/power_supply/battery/input_suspend", ChargeCompatConstants.KIND_DISCHARGE, writable = true),
                ChargeNodeInfo("/sys/class/power_supply/battery/charging_enabled", ChargeCompatConstants.KIND_BYPASS, writable = true)
            )
        )
        val cur = ChargeCompatEngine.recommendInitialProfile(caps)
        assertEquals("/sys/class/power_supply/battery/input_suspend", cur.preferredNodeId)

        val stuckQ = ChargeCompatEngine.buildCandidateQueue(caps, cur, ChargeCompatConstants.SYMPTOM_STUCK_NO_CHARGE)
        assertEquals("restore_now", stuckQ.first().action)

        val maQ = ChargeCompatEngine.buildCandidateQueue(caps, cur, ChargeCompatConstants.SYMPTOM_WRONG_CURRENT)
        assertTrue(maQ.any { it.reasonCode == ChargeCompatConstants.REASON_UNIT_MA })
        assertTrue(maQ.any { it.reasonCode == ChargeCompatConstants.REASON_POLARITY_INVERTED })
    }

    @Test
    fun auditRegressions_silenceNoneMediaVolZeroAndChargeResumeClearModeAndTarget() = runBlocking {
        // 1. SILENCE_NONE and phone_and_pc must NOT flag SERVER_MIC_UNMUTED / SERVER_VOICE_UNMUTED.
        val silenceNoneReport = CallAudioReport(
            durationSec = 10,
            serverMicMuted = false,
            serverTelecomMuted = false,
            serverVoiceMuted = false,
            halMuteApplied = false,
            serverProfileUsed = ServerAudioProfile(silenceMode = AudioCompatConstants.SILENCE_NONE)
        ).withAnalyzedIssues()
        assertFalse(AudioCompatConstants.ISSUE_SERVER_MIC_UNMUTED in silenceNoneReport.detectedIssues)
        assertFalse(AudioCompatConstants.ISSUE_SERVER_VOICE_UNMUTED in silenceNoneReport.detectedIssues)

        val bothPhonesReport = CallAudioReport(
            durationSec = 10,
            routingMode = "phone_and_pc",
            serverMicMuted = false,
            serverTelecomMuted = false,
            serverVoiceMuted = false,
            halMuteApplied = false,
            serverProfileUsed = ServerAudioProfile(silenceMode = AudioCompatConstants.SILENCE_AOSP_ONLY)
        ).withAnalyzedIssues()
        assertFalse(AudioCompatConstants.ISSUE_SERVER_MIC_UNMUTED in bothPhonesReport.detectedIssues)
        assertFalse(AudioCompatConstants.ISSUE_SERVER_VOICE_UNMUTED in bothPhonesReport.detectedIssues)

        // 2. txMediaVolumeZero triggers hard failure and API 33+ proposes CALL_ASSISTANT + raw MIC / noAGC methods.
        val zeroMediaReport = CallAudioReport(
            durationSec = 8,
            txMediaVolumeZero = true,
            serverProfileUsed = ServerAudioProfile()
        ).withAnalyzedIssues()
        assertTrue(zeroMediaReport.hasHardTechnicalFailure())
        assertTrue(AudioCompatConstants.ISSUE_TX_MEDIA_VOLUME_ZERO in zeroMediaReport.detectedIssues)

        val api34Caps = DeviceAudioCapabilities(sdkInt = 34, socFamily = AudioCompatConstants.SOC_TENSOR)
        val noTxQueue = AudioCompatEngine.buildCandidateQueue(
            caps = api34Caps,
            currentServer = ServerAudioProfile(),
            currentClient = ClientAudioProfile(),
            symptom = AudioCompatConstants.SYMPTOM_NO_TX,
            report = zeroMediaReport
        )
        assertTrue(noTxQueue.any { it.reasonCode == AudioCompatConstants.REASON_TX_USAGE_CALL_ASSISTANT })
        assertTrue(noTxQueue.any { it.reasonCode == AudioCompatConstants.REASON_CLIENT_MIC_RAW })

        val distQueue = AudioCompatEngine.buildCandidateQueue(
            caps = api34Caps,
            currentServer = ServerAudioProfile(),
            currentClient = ClientAudioProfile(),
            symptom = AudioCompatConstants.SYMPTOM_DISTORTED
        )
        assertTrue(distQueue.any { it.reasonCode == AudioCompatConstants.REASON_SERVER_DISABLE_AGC })

        // 3. ChargeLimitController resume at <=60% must clear mode="" and lastTarget=null (never store multi-node string).
        val resumeCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            initialLastTarget = "/proc/mtk_battery_cmd/en_power_path",
            setCharging = { _, _, _, _ -> true to "unused" },
            isDischargingNow = { false },
            restoreAllCharging = { true to "/proc/mtk_battery_cmd/en_power_path /sys/class/power_supply/battery/siop_level" },
            delayFn = {}
        )
        resumeCtrl.check(batteryPct = 60, plugged = true, activelyCharging = false)
        assertEquals(false, resumeCtrl.paused)
        assertEquals("", resumeCtrl.mode)
        assertNull(resumeCtrl.lastTarget)

        // 4. Expanded OEM charge nodes exist in RootHelper scripts (Pixel, Samsung siop_level, QCOM GKI, OPlus).
        val disScript = RootHelper.buildChargeControlScript(enabled = false, mode = ChargeControlMode.DISCHARGE)
        assertTrue(disScript.contains("/sys/class/qcom-battery/input_suspend"))
        assertTrue(disScript.contains("/sys/kernel/debug/google_charger/input_suspend"))
        val idleScript = RootHelper.buildChargeControlScript(enabled = false, mode = ChargeControlMode.IDLE)
        assertTrue(idleScript.contains("/sys/devices/platform/google,charger/charge_disable"))
        assertTrue(idleScript.contains("/sys/class/oplus_chg/battery/mmi_charging_enable"))
        assertTrue(idleScript.contains("/sys/class/power_supply/battery/siop_level"))
    }

    @Test
    fun customChargeRange_normalizesBoundsAndDrivesChargeLimitCycle() = runBlocking {
        // Custom 55%..75% preserved exactly.
        val p5575 = ChargeControlProfile(lowerLimitPct = 55, upperLimitPct = 75).normalized()
        assertEquals(55, p5575.lowerLimitPct)
        assertEquals(75, p5575.upperLimitPct)

        // Out-of-bounds values clamp safely while guaranteeing >= 5% hysteresis gap.
        val clampedLow = ChargeControlProfile(lowerLimitPct = 5, upperLimitPct = 10).normalized()
        assertEquals(ChargeCompatConstants.MIN_LOWER_PCT, clampedLow.lowerLimitPct)
        assertEquals(ChargeCompatConstants.MIN_LOWER_PCT + ChargeCompatConstants.MIN_GAP_PCT, clampedLow.upperLimitPct)

        val clampedHigh = ChargeControlProfile(lowerLimitPct = 98, upperLimitPct = 100).normalized()
        assertEquals(ChargeCompatConstants.MAX_UPPER_PCT, clampedHigh.upperLimitPct)
        assertEquals(ChargeCompatConstants.MAX_UPPER_PCT - ChargeCompatConstants.MIN_GAP_PCT, clampedHigh.lowerLimitPct)

        // Controller honors custom 55%..75% window (pauses at 75%, resumes at 55%).
        var discharging = false
        val ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { enabled, _, _, _ ->
                discharging = !enabled
                true to "/proc/mtk_battery_cmd/en_power_path"
            },
            isDischargingNow = { discharging },
            restoreAllCharging = {
                discharging = false
                true to "/proc/mtk_battery_cmd/en_power_path"
            },
            profileProvider = { p5575 },
            currentReadingProvider = { if (discharging) (-180 to CurrentFlow.DISCHARGING) else (650 to CurrentFlow.CHARGING) },
            delayFn = {}
        )
        ctrl.check(batteryPct = 74, plugged = true, activelyCharging = true)
        assertNull(ctrl.paused)

        ctrl.check(batteryPct = 75, plugged = true, activelyCharging = true)
        assertEquals(true, ctrl.paused)
        assertEquals("discharge", ctrl.mode)

        ctrl.check(batteryPct = 56, plugged = true, activelyCharging = false)
        assertEquals(true, ctrl.paused)

        ctrl.check(batteryPct = 55, plugged = true, activelyCharging = false)
        assertEquals(false, ctrl.paused)
        assertEquals("", ctrl.mode)
        assertNull(ctrl.lastTarget)
    }

    @Test
    fun reviewFixes_policyProbeUsesShellLoopSilenceSnapshotConsumedOnceAndLimitsFromTelemetry() {
        // 1. AudioCompatProber policy probe uses a real POSIX for-loop so break works in Android mksh.
        val script = AudioCompatProber.buildPolicyProbeScript(listOf("/vendor/etc/a.xml", "/system/etc/b.xml"))
        assertTrue(script.contains("for p in '/vendor/etc/a.xml' '/system/etc/b.xml'; do"))
        assertTrue(script.contains("break; fi; done;"))
        assertTrue(script.contains("dumpsys -t 2 media.audio_policy"))

        // 2. Pre-teardown silence snapshot survives until WebRtcBridge consumes it (even after restoreRinger).
        val recorded = BridgeInCallService.SilenceSnapshot(
            audioMode = 2,
            micMuted = true,
            telecomMuted = true,
            voiceMuted = true,
            halMuteApplied = true
        )
        BridgeInCallService.recordSilenceSnapshot("call-snap-1", recorded)
        val consumed = BridgeInCallService.consumeCachedSilenceSnapshot("call-snap-1")
        assertEquals(recorded, consumed)
        assertNull(BridgeInCallService.consumeCachedSilenceSnapshot("call-snap-1"))

        // 3. ChargeControlProfile.limitsFromTelemetry validates range, enforces gap, and falls back safely.
        val fallback = ChargeControlProfile(lowerLimitPct = 60, upperLimitPct = 80)
        assertEquals(55 to 75, fallback.limitsFromTelemetry(JSONObject().put("charge_lower_limit", 55).put("charge_upper_limit", 75)))
        assertEquals(60 to 80, fallback.limitsFromTelemetry(null))
        // Invalid lower (within MIN_GAP_PCT of upper) falls back safely to profile lower, clamped to upper - MIN_GAP_PCT.
        assertEquals(60 to 75, fallback.limitsFromTelemetry(JSONObject().put("charge_lower_limit", 74).put("charge_upper_limit", 75)))
        val tightFallback = ChargeControlProfile(lowerLimitPct = 72, upperLimitPct = 80)
        assertEquals(70 to 75, tightFallback.limitsFromTelemetry(JSONObject().put("charge_lower_limit", 74).put("charge_upper_limit", 75)))
        // Out-of-range upper falls back to profile upper (80).
        assertEquals(50 to 80, fallback.limitsFromTelemetry(JSONObject().put("charge_lower_limit", 50).put("charge_upper_limit", 99)))
    }

    @Test
    fun parseAudioCallMuted_ignoresStaleReleasedHistoryAndScopesToLivePlayer() {
        // Real Redmi/AOSP pattern: old pre-call piid:95 was call-muted & released, fresh piid:101 is playing cleanly.
        val healthyDump = """
            PlaybackActivityMonitor dump time: 05:00:00 PM
              players:
              AudioPlaybackConfiguration piid:101 type:android.media.AudioTrack u/pid:10234/5678 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_SPEECH
              AudioPlaybackConfiguration piid:95 type:android.media.AudioTrack u/pid:10234/5678 state:released attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_SPEECH
              muted player piids due to call/ring:
              events:
              01-01 12:00:01:000 new player piid:95 uid/pid:10234/5678 type:android.media.AudioTrack
              01-01 12:00:02:000 call: muting player piid:95 u/pid:10234/5678
              01-01 12:00:03:000 releasing player piid:95
              01-01 12:00:04:000 new player piid:101 uid/pid:10234/5678 type:android.media.AudioTrack
        """.trimIndent()
        assertFalse(AudioCompatEngine.parseAudioCallMuted(healthyDump, uid = 10234, pid = 5678))

        // Same dump without the "muted player piids" header: still ignores stale piid:95!
        val healthyNoHeader = healthyDump.replace("muted player piids due to call/ring:", "")
        assertFalse(AudioCompatEngine.parseAudioCallMuted(healthyNoHeader, uid = 10234, pid = 5678))

        // Real live call-mute on currently started piid:101 MUST still be detected!
        val liveMutedDump = """
              players:
              AudioPlaybackConfiguration piid:101 type:android.media.AudioTrack u/pid:10234/5678 state:started attr:AudioAttributes: usage=USAGE_MEDIA
              muted player piids due to call/ring: 101
              events:
              01-01 12:00:04:000 call: muting player piid:101 u/pid:10234/5678
        """.trimIndent()
        assertTrue(AudioCompatEngine.parseAudioCallMuted(liveMutedDump, uid = 10234, pid = 5678))

        // Android 12+ sessionId scoping & mutedState:mutedByCall
        val multiSessionDump = """
              players:
              AudioPlaybackConfiguration piid:201 type:android.media.AudioTrack u/pid:10234/5678 state:started sessionId:42 mutedState:none
              AudioPlaybackConfiguration piid:202 type:android.media.AudioTrack u/pid:10234/5678 state:started sessionId:99 mutedState:mutedByCall
        """.trimIndent()
        assertFalse(AudioCompatEngine.parseAudioCallMuted(multiSessionDump, uid = 10234, pid = 5678, activeSessionId = 42))
        assertTrue(AudioCompatEngine.parseAudioCallMuted(multiSessionDump, uid = 10234, pid = 5678, activeSessionId = 99))

        // Minimal event-only dump: releasing or unmuting clears the mute.
        val releasedOnly = """
            01-01 12:00:02:000 call: muting player piid:101 u/pid:10234/5678
            01-01 12:00:05:000 releasing player piid:101
        """.trimIndent()
        assertFalse(AudioCompatEngine.parseAudioCallMuted(releasedOnly, uid = 10234, pid = 5678))
    }

    @Test
    fun parseFlingerTxState_distinguishesActiveUnmutedFromMutedInfAndInactiveTracks() {
        val activeUnmutedDump = """
            Output thread 0xb400007a, name AudioOut_25, tid 4100, type 0 (MIXER):
              AudioStreamOut flags: AUDIO_OUTPUT_FLAG_INCALL_MUSIC
              Active tracks (1):
                no  10234     77     100 S  0x000 00000001 00000003  48000  3   1  1  -inf  -inf  -inf   0.0
                yes 10234     78     101 A  0x000 00000001 00000003  48000  3   1  1   0.0   0.0   0.0   0.0
        """.trimIndent()
        assertEquals(
            FlingerTxTrackState.ACTIVE_UNMUTED,
            AudioCompatEngine.parseFlingerTxState(activeUnmutedDump, uid = 10234, activeSessionId = 78)
        )
        assertFalse(AudioCompatEngine.parseFlingerTxGainInf(activeUnmutedDump, uid = 10234, activeSessionId = 78))

        val mutedInfDump = """
            Output thread 0xb400007a, name AudioOut_25, tid 4100, type 0 (MIXER):
              AudioStreamOut flags: AUDIO_OUTPUT_FLAG_INCALL_MUSIC
                yes 10234     78     101 A  0x000 00000001 00000003  48000  3   1  1  -inf  -inf  -inf   0.0
        """.trimIndent()
        assertEquals(
            FlingerTxTrackState.MUTED_INF,
            AudioCompatEngine.parseFlingerTxState(mutedInfDump, uid = 10234, activeSessionId = 78)
        )
        assertTrue(AudioCompatEngine.parseFlingerTxGainInf(mutedInfDump, uid = 10234, activeSessionId = 78))

        // Only an inactive ("no") track with -inf must NOT trigger MUTED_INF.
        val inactiveOnlyDump = """
            Output thread 0xb400007a, name AudioOut_25, tid 4100, type 0 (MIXER):
              AudioStreamOut flags: AUDIO_OUTPUT_FLAG_INCALL_MUSIC
                no  10234     77     100 S  0x000 00000001 00000003  48000  3   1  1  -inf  -inf  -inf   0.0
        """.trimIndent()
        assertEquals(
            FlingerTxTrackState.UNKNOWN,
            AudioCompatEngine.parseFlingerTxState(inactiveOnlyDump, uid = 10234, activeSessionId = 77)
        )
    }

    @Test
    fun batteryPolarity_resistsMtkChargingSpikeSelfHealsOnPctDeltaAndPrioritizesSignFix() {
        RootHelper.resetLearnedBatteryCalibration()
        try {
            // 1. On MediaTek, a single plugged-in CHARGING spike (+600 mA) must NOT corrupt polarity to NORMAL.
            RootHelper.observeChargingSign(
                status = android.os.BatteryManager.BATTERY_STATUS_CHARGING,
                currentNowUa = 600_000,
                chargeLimitPaused = false,
                plugged = true,
                batteryPct = 79,
                isMediaTekDefault = true
            )
            assertEquals(ChargeCompatConstants.POLARITY_UNKNOWN, RootHelper.learnedPolarity())

            // 2. Even if previously corrupted to NORMAL, a real 1% battery drop (79% -> 78%) with +116 mA self-heals to INVERTED!
            RootHelper.seedLearnedBatteryCalibration(ChargeCompatConstants.UNIT_UA, ChargeCompatConstants.POLARITY_NORMAL)
            assertEquals(ChargeCompatConstants.POLARITY_NORMAL, RootHelper.learnedPolarity())
            RootHelper.observeChargingSign(
                status = android.os.BatteryManager.BATTERY_STATUS_CHARGING,
                currentNowUa = 116_000,
                chargeLimitPaused = true,
                plugged = true,
                batteryPct = 79,
                isMediaTekDefault = true
            )
            RootHelper.observeChargingSign(
                status = android.os.BatteryManager.BATTERY_STATUS_CHARGING,
                currentNowUa = 120_800,
                chargeLimitPaused = true,
                plugged = true,
                batteryPct = 78,
                isMediaTekDefault = true
            )
            assertEquals(ChargeCompatConstants.POLARITY_INVERTED, RootHelper.learnedPolarity())

            // 2b. During an active discharge pause, MIUI/MTK often reports BATTERY_STATUS_NOT_CHARGING with +116 mA;
            //     polarity must immediately self-heal from corrupted NORMAL -> INVERTED even if battery% rebounds +1%.
            RootHelper.seedLearnedBatteryCalibration(ChargeCompatConstants.UNIT_UA, ChargeCompatConstants.POLARITY_NORMAL)
            RootHelper.observeChargingSign(
                status = android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                currentNowUa = 116_000,
                chargeLimitPaused = true,
                plugged = true,
                batteryPct = 78,
                isMediaTekDefault = true
            )
            assertEquals(ChargeCompatConstants.POLARITY_INVERTED, RootHelper.learnedPolarity())
            RootHelper.observeChargingSign(
                status = android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                currentNowUa = 116_000,
                chargeLimitPaused = true,
                plugged = true,
                batteryPct = 79,
                isMediaTekDefault = true
            )
            assertEquals(ChargeCompatConstants.POLARITY_INVERTED, RootHelper.learnedPolarity())

            // 3. Unplugged phone with -220 mA (Qualcomm/Pixel) immediately proves NORMAL.
            RootHelper.observeChargingSign(
                status = android.os.BatteryManager.BATTERY_STATUS_DISCHARGING,
                currentNowUa = -220_000,
                chargeLimitPaused = false,
                plugged = false,
                batteryPct = 77,
                isMediaTekDefault = false
            )
            assertEquals(ChargeCompatConstants.POLARITY_NORMAL, RootHelper.learnedPolarity())

            // 4. ChargeCompatEngine flags ISSUE_CURRENT_POLARITY_MISMATCH on positive mA during discharge
            //    and puts polarity inversion FIRST in SYMPTOM_WRONG_CURRENT (before unit swap).
            val prof = ChargeControlProfile(lowerLimitPct = 60, upperLimitPct = 80)
            val issues = ChargeCompatEngine.analyzeChargeState(
                caps = null,
                profile = prof,
                enabled = true,
                paused = true,
                mode = "discharge",
                batteryPct = 78,
                plugged = true,
                normalizedMa = 116,
                flow = CurrentFlow.CHARGING,
                unsupported = false
            )
            assertTrue(ChargeCompatConstants.ISSUE_CURRENT_POLARITY_MISMATCH in issues)

            val st = ru.gsmbridge.shared.ChargeDiagState(
                enabled = true,
                paused = true,
                mode = "discharge",
                batteryPct = 78,
                plugged = true,
                rawCurrentValue = 116_000,
                normalizedCurrentMa = 116,
                currentFlow = CurrentFlow.CHARGING.name,
                detectedUnit = ChargeCompatConstants.UNIT_UA,
                detectedPolarity = ChargeCompatConstants.POLARITY_NORMAL,
                detectedIssues = issues
            )
            val queue = ChargeCompatEngine.buildCandidateQueue(
                caps = null,
                current = prof,
                symptom = ChargeCompatConstants.SYMPTOM_WRONG_CURRENT,
                state = st
            )
            assertTrue(queue.isNotEmpty())
            assertEquals(ChargeCompatConstants.REASON_POLARITY_INVERTED, queue.first().reasonCode)
        } finally {
            RootHelper.resetLearnedBatteryCalibration()
        }
    }

    @Test
    fun chargeAutoHeal_cleanSwitchKeepAliveAndTwoStrikeNodeRotation() = runBlocking {
        // 1. onProfileChanged() cleanly restores latched bypass node before applying the new discharge node.
        var restoreCalls = 0
        var activeNode: String? = "current_cmd"
        val switchCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "idle",
            initialLastTarget = "current_cmd",
            setCharging = { enabled, _, pref, _ ->
                if (!enabled) activeNode = pref ?: "en_power_path"
                true to (pref ?: "en_power_path")
            },
            isDischargingNow = { activeNode == "en_power_path" },
            restoreAllCharging = {
                restoreCalls++
                activeNode = null
                true to "restored"
            },
            profileProvider = { ChargeControlProfile(strategy = ChargeCompatConstants.STRATEGY_DISCHARGE, preferredNodeId = "en_power_path") },
            currentReadingProvider = {
                if (activeNode == "en_power_path") (-190 to CurrentFlow.DISCHARGING) else (-2 to CurrentFlow.IDLE_BYPASS)
            },
            delayFn = {}
        )
        switchCtrl.onProfileChanged(batteryPct = 80, plugged = true, activelyCharging = false)
        assertEquals(1, restoreCalls)
        assertEquals("discharge", switchCtrl.mode)
        assertEquals("en_power_path", switchCtrl.lastTarget)

        // 2. Keep-alive strike 1 re-applies active node mid-cycle (76%) without blacklisting;
        //    strike 2 blacklists & auto-rotates to the next writable node!
        val skippedSeen = mutableListOf<Set<String>>()
        val appliedTargets = mutableListOf<String?>()
        var rotRestoreCalls = 0
        val driftCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            initialLastTarget = "en_power_path",
            setCharging = { enabled, skip, pref, _ ->
                if (!enabled) {
                    skippedSeen.add(skip.toSet())
                    val chosen = when {
                        pref != null && pref !in skip -> pref
                        "en_power_path" !in skip -> "en_power_path"
                        "input_suspend" !in skip -> "input_suspend"
                        else -> "current_cmd"
                    }
                    appliedTargets.add(chosen)
                    true to chosen
                } else {
                    true to (pref ?: "en_power_path")
                }
            },
            isDischargingNow = { true },
            restoreAllCharging = {
                rotRestoreCalls++
                true to "restored"
            },
            currentReadingProvider = { 520 to CurrentFlow.CHARGING },
            delayFn = {}
        )
        // Strike 1 at 76%: keep-alive re-applies en_power_path without blacklisting or restoreAll.
        driftCtrl.check(batteryPct = 76, plugged = true, activelyCharging = true)
        assertEquals(0, rotRestoreCalls)
        assertEquals("en_power_path", driftCtrl.lastTarget)
        assertEquals(listOf("en_power_path"), appliedTargets)

        // Strike 2 at 76%: blacklists en_power_path, restores all, and auto-rotates to input_suspend!
        driftCtrl.check(batteryPct = 76, plugged = true, activelyCharging = true)
        assertEquals(1, rotRestoreCalls)
        assertEquals("input_suspend", driftCtrl.lastTarget)
        assertTrue("en_power_path" in skippedSeen.last())

        // 3. Auto-tune ranking picks strongest verified discharge node, or cleanest bypass if none discharge.
        val customBase = ChargeControlProfile(lowerLimitPct = 55, upperLimitPct = 75, currentPolarity = ChargeCompatConstants.POLARITY_INVERTED)
        val rankedNodes = listOf(
            ChargeNodeInfo("current_cmd", ChargeCompatConstants.KIND_BYPASS, writable = true, verifiedOutcome = "bypass", measuredMa = -2),
            ChargeNodeInfo("en_power_path", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "discharge", measuredMa = -210),
            ChargeNodeInfo("input_suspend", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "discharge", measuredMa = -140)
        )
        val bestDis = ChargeCompatEngine.pickBestAutoTuneProfile(rankedNodes, customBase)
        assertEquals("en_power_path", bestDis.preferredNodeId)
        assertEquals(ChargeCompatConstants.STRATEGY_DISCHARGE, bestDis.strategy)
        assertEquals(55, bestDis.lowerLimitPct)
        assertEquals(75, bestDis.upperLimitPct)
        assertEquals(ChargeCompatConstants.POLARITY_INVERTED, bestDis.currentPolarity)

        val bypassOnly = listOf(
            ChargeNodeInfo("en_power_path", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "ineffective", measuredMa = 420),
            ChargeNodeInfo("current_cmd", ChargeCompatConstants.KIND_BYPASS, writable = true, verifiedOutcome = "bypass", measuredMa = -2),
            ChargeNodeInfo("siop_level", ChargeCompatConstants.KIND_BYPASS, writable = true, verifiedOutcome = "bypass", measuredMa = -18)
        )
        val bestByp = ChargeCompatEngine.pickBestAutoTuneProfile(bypassOnly, customBase)
        assertEquals("current_cmd", bestByp.preferredNodeId)
        assertEquals(ChargeCompatConstants.STRATEGY_BYPASS, bestByp.strategy)

        // 4. Verify en_power_path and real input_suspend precede current_cmd#discharge in discharge script.
        val disScript = RootHelper.buildChargeControlScript(enabled = false, mode = ChargeControlMode.DISCHARGE)
        val idxPowerPath = disScript.indexOf("/proc/mtk_battery_cmd/en_power_path")
        val idxInputSuspend = disScript.indexOf("/sys/class/power_supply/battery/input_suspend")
        val idxCurrentCmdDis = disScript.indexOf("current_cmd#discharge")
        assertTrue(idxPowerPath in 0 until idxInputSuspend)
        assertTrue(idxInputSuspend in 0 until idxCurrentCmdDis)

        // 5. Phone stuck at 100% in idle bypass (-1 mA) cleanly restores & upgrades idle->discharge!
        var restoreAt100 = 0
        val stuck100Ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "idle",
            initialLastTarget = "current_cmd",
            setCharging = { enabled, skip, pref, mode ->
                if (!enabled && mode == ChargeControlMode.DISCHARGE) {
                    val chosen = if (pref != null && pref !in skip) pref else "en_power_path"
                    true to chosen
                } else {
                    true to (pref ?: "current_cmd")
                }
            },
            isDischargingNow = { true },
            restoreAllCharging = {
                restoreAt100++
                true to "restored"
            },
            currentReadingProvider = { -1 to CurrentFlow.IDLE_BYPASS },
            delayFn = {}
        )
        stuck100Ctrl.check(batteryPct = 100, plugged = true, activelyCharging = false)
        assertEquals(1, restoreAt100)
        assertEquals("discharge", stuck100Ctrl.mode)
        assertEquals("en_power_path", stuck100Ctrl.lastTarget)

        // 6. Stale preferredNodeId that only holds bypass falls through to next discharge node (en_power_path) before IDLE.
        var activeStaleNode: String? = null
        val stalePrefCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { enabled, skip, pref, mode ->
                if (!enabled && mode == ChargeControlMode.DISCHARGE) {
                    val chosen = when {
                        pref != null && pref !in skip -> pref
                        "en_power_path" !in skip -> "en_power_path"
                        else -> return@ChargeLimitController false to "none"
                    }
                    activeStaleNode = chosen
                    true to chosen
                } else {
                    true to (pref ?: "current_cmd")
                }
            },
            isDischargingNow = { activeStaleNode == "en_power_path" },
            profileProvider = { ChargeControlProfile(strategy = ChargeCompatConstants.STRATEGY_AUTO, preferredNodeId = "current_cmd#discharge") },
            delayFn = {}
        )
        stalePrefCtrl.check(batteryPct = 100, plugged = true, activelyCharging = true)
        assertEquals("discharge", stalePrefCtrl.mode)
        assertEquals("en_power_path", stalePrefCtrl.lastTarget)

        // 7. Physical VBUS disconnect during autotune classifies as "discharge" even before fuel gauge settles.
        assertEquals(
            "discharge",
            ChargeCompatEngine.classifyAutoTuneOutcome(CurrentFlow.IDLE_BYPASS, 0, vbusDisconnected = true)
        )

        // 8. Auto-tune strictly prioritizes true VBUS-disconnect node (en_power_path) over transient current_cmd spike.
        val vbusVsSpike = listOf(
            ChargeNodeInfo("/proc/mtk_battery_cmd/current_cmd#discharge", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "discharge", measuredMa = -350, vbusCut = false),
            ChargeNodeInfo("/proc/mtk_battery_cmd/en_power_path", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "discharge", measuredMa = -210, vbusCut = true)
        )
        val pickedVbus = ChargeCompatEngine.pickBestAutoTuneProfile(vbusVsSpike, customBase)
        assertEquals("/proc/mtk_battery_cmd/en_power_path", pickedVbus.preferredNodeId)
        assertEquals(ChargeCompatConstants.STRATEGY_DISCHARGE, pickedVbus.strategy)
        assertEquals(55, pickedVbus.lowerLimitPct)
        assertEquals(75, pickedVbus.upperLimitPct)

        // 9. withExclusiveControl() blocks concurrent 20s check() ticks so auto-tune never races with ChargeLimitController.
        var setChargingCalls = 0
        val exclusiveCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { _, _, _, _ ->
                setChargingCalls++
                true to "en_power_path"
            },
            isDischargingNow = { true },
            delayFn = {}
        )
        assertFalse(exclusiveCtrl.exclusiveBusy)
        exclusiveCtrl.withExclusiveControl {
            assertTrue(exclusiveCtrl.exclusiveBusy)
            exclusiveCtrl.check(batteryPct = 85, plugged = true, activelyCharging = true)
        }
        assertFalse(exclusiveCtrl.exclusiveBusy)
        assertEquals(0, setChargingCalls)
    }

    @Test
    fun redmi100PercentFloatAndVbusCutRegressions() = runBlocking {
        // 1. Screen-off standby discharge (-25 mA) with VBUS disconnected (plugged=false or statusDischarging=true)
        //    must classify as DISCHARGING, never IDLE_BYPASS.
        assertEquals(
            CurrentFlow.DISCHARGING,
            ChargeCompatEngine.classifyCurrentFlow(
                normalizedMa = -25,
                statusDischarging = true,
                statusCharging = false
            )
        )

        // 2. At 100% full battery, when mtk_charger resets en_power_path -> 1, Li-ion CV float current is +1..+4 mA
        //    (not >= +40 mA). Controller must re-apply the discharge node via keep-alive instead of surrendering to "idle"!
        var powerPathDisabled = false // kernel reset it back to 1!
        var reapplyCount = 0
        val float100Ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            initialLastTarget = "/proc/mtk_battery_cmd/en_power_path",
            setCharging = { enabled, _, pref, mode ->
                if (!enabled && mode == ChargeControlMode.DISCHARGE) {
                    reapplyCount++
                    powerPathDisabled = true
                } else if (enabled) {
                    powerPathDisabled = false
                }
                true to (pref ?: "/proc/mtk_battery_cmd/en_power_path")
            },
            isDischargingNow = { powerPathDisabled },
            currentReadingProvider = {
                if (powerPathDisabled) (-210 to CurrentFlow.DISCHARGING)
                else (+4 to CurrentFlow.IDLE_BYPASS) // +4 mA float at 100% battery!
            },
            delayFn = {}
        )
        // Tick after kernel reset (+4 mA, plugged=true at 100%): must re-apply discharge node, NOT surrender to idle!
        float100Ctrl.check(batteryPct = 100, plugged = !powerPathDisabled, activelyCharging = true)
        assertTrue("Expected keep-alive re-apply at 100% +4 mA float, got reapplyCount=$reapplyCount", reapplyCount >= 1)
        assertTrue("Expected power path to be re-disabled", powerPathDisabled)
        assertEquals("discharge", float100Ctrl.mode)

        // 3. Compound MTK switch (current_cmd 0 1 + en_power_path 0) beats single en_power_path even if single
        //    measured a slightly larger transient wake spike (-566 mA vs -490 mA), so charger_routine_thread stays locked.
        val compoundVsSingle = listOf(
            ChargeNodeInfo("/proc/mtk_battery_cmd/en_power_path", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "discharge", measuredMa = -566, vbusCut = true),
            ChargeNodeInfo("/proc/mtk_battery_cmd/mtk_power_path", ChargeCompatConstants.KIND_DISCHARGE, writable = true, verifiedOutcome = "discharge", measuredMa = -490, vbusCut = true)
        )
        val pickedCompound = ChargeCompatEngine.pickBestAutoTuneProfile(compoundVsSingle, ChargeControlProfile())
        assertEquals("/proc/mtk_battery_cmd/mtk_power_path", pickedCompound.preferredNodeId)
        assertEquals(ChargeCompatConstants.STRATEGY_DISCHARGE, pickedCompound.strategy)

        // 4. onProfileChanged refreshes plugged=true via batteryStateProvider AFTER restoreAllCharging settles,
        //    so a stale pre-restore plugged=false from VBUS cut never leaves 100% battery un-paused!
        var livePlugged = false
        var activeDisNode: String? = null
        val postAutoTuneCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            initialLastTarget = "/proc/mtk_battery_cmd/en_power_path",
            setCharging = { enabled, _, pref, mode ->
                if (!enabled && mode == ChargeControlMode.DISCHARGE) {
                    activeDisNode = pref ?: "/proc/mtk_battery_cmd/mtk_power_path"
                    livePlugged = false
                }
                true to (activeDisNode ?: "/proc/mtk_battery_cmd/mtk_power_path")
            },
            isDischargingNow = { activeDisNode != null },
            restoreAllCharging = {
                activeDisNode = null
                livePlugged = true
                true to "restored"
            },
            profileProvider = { pickedCompound },
            batteryStateProvider = { Triple(100, livePlugged, false) },
            delayFn = {}
        )
        postAutoTuneCtrl.onProfileChanged(batteryPct = 100, plugged = false, activelyCharging = false)
        assertEquals(true, postAutoTuneCtrl.paused)
        assertEquals("discharge", postAutoTuneCtrl.mode)
        assertEquals("/proc/mtk_battery_cmd/mtk_power_path", postAutoTuneCtrl.lastTarget)

        // 5. adoptVerifiedTarget keeps auto-tune's live discharging node engaged without toggling VBUS back on.
        var extraWrites = 0
        val adoptCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { _, _, _, _ ->
                extraWrites++
                true to "/proc/mtk_battery_cmd/mtk_power_path"
            },
            isDischargingNow = { true },
            delayFn = {}
        )
        adoptCtrl.adoptVerifiedTarget("/proc/mtk_battery_cmd/mtk_power_path", "discharge")
        assertEquals(0, extraWrites)
        assertEquals(true, adoptCtrl.paused)
        assertEquals("discharge", adoptCtrl.mode)
        assertEquals("/proc/mtk_battery_cmd/mtk_power_path", adoptCtrl.lastTarget)
    }
}
