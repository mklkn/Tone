package ru.gsmbridge.app

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class DiagEchoAndChargeTest {

    @Test
    fun echoPcmEngine_playsThreeIntroBeepsThenEchoesClientVoice() {
        val engine = EchoPcmEngine(playIntroBeeps = true, sampleRateHz = 16_000, delayMs = 400)
        assertFalse(engine.isIntroFinished())

        // Drain 1.8s of intro beeps (180 frames of 10ms = 160 samples each)
        val outBuf = ByteBuffer.allocateDirect(160 * 2).order(ByteOrder.nativeOrder())
        var nonZeroIntroSamples = 0
        for (frame in 0 until 180) {
            outBuf.clear()
            engine.fillApmCaptureBuffer(outBuf, numBands = 1, numFrames = 160, numChannels = 1, sampleRateHz = 16_000)
            outBuf.rewind()
            for (i in 0 until 160) {
                if (abs(outBuf.short.toInt()) > 500) nonZeroIntroSamples++
            }
        }
        assertTrue("Expected audible intro beeps", nonZeroIntroSamples > 10_000)
        assertTrue(engine.isIntroFinished())

        // Push 400ms of client voice marker (amplitude 7777) -> should prime and echo back
        val inBuf = ByteBuffer.allocate(160 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 160) inBuf.putShort(7777)
        for (frame in 0 until 40) {
            inBuf.rewind()
            engine.pushRemotePcm(inBuf, bitsPerSample = 16, srcSampleRate = 16_000, channels = 1, frames = 160)
        }

        outBuf.clear()
        engine.fillApmCaptureBuffer(outBuf, numBands = 1, numFrames = 160, numChannels = 1, sampleRateHz = 16_000)
        outBuf.rewind()
        assertEquals(7777.toShort(), outBuf.short)
    }

    @Test
    fun echoPcmEngine_outgoingSkipsIntroAndDownmixesStereo48k() {
        val engine = EchoPcmEngine(playIntroBeeps = false, sampleRateHz = 16_000, delayMs = 20)
        assertTrue(engine.isIntroFinished())

        // Push 20ms of 48kHz stereo PCM (960 frames * 2 ch) with value 5000
        val inBuf = ByteBuffer.allocate(960 * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 960 * 2) inBuf.putShort(5000)
        inBuf.rewind()
        engine.pushRemotePcm(inBuf, bitsPerSample = 16, srcSampleRate = 48_000, channels = 2, frames = 960)

        val outBuf = ByteBuffer.allocateDirect(160 * 2).order(ByteOrder.nativeOrder())
        engine.fillApmCaptureBuffer(outBuf, numBands = 1, numFrames = 160, numChannels = 1, sampleRateHz = 16_000)
        outBuf.rewind()
        assertEquals(5000.toShort(), outBuf.short)
    }

    @Test
    fun echoPcmEngine_apmCaptureWipesServerMicBeforeArmAndPlaysBeepsAfterArm() {
        val engine = EchoPcmEngine(
            playIntroBeeps = true,
            sampleRateHz = 16_000,
            delayMs = 20,
            startArmed = false,
            leadInSilenceMs = 0
        )
        // Simulate noisy server microphone in 16kHz PCM16 APM capture buffer
        val apmBuf = ByteBuffer.allocateDirect(160 * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until 160) apmBuf.putShort(12345)

        // Before ICE connects, server mic must be completely erased and intro cursor must not advance
        engine.fillApmCaptureBuffer(apmBuf, numBands = 1, numFrames = 160, numChannels = 1, sampleRateHz = 16_000)
        apmBuf.rewind()
        for (i in 0 until 160) {
            assertEquals("Expected silence before ICE arm", 0.toShort(), apmBuf.short)
        }
        assertFalse(engine.isIntroFinished())

        // After ICE connects, intro beeps must start from sample 0 and overwrite server mic
        engine.arm()
        var loud = 0
        for (frame in 0 until 180) {
            apmBuf.clear()
            for (i in 0 until 160) apmBuf.putShort(22222)
            engine.fillApmCaptureBuffer(apmBuf, numBands = 1, numFrames = 160, numChannels = 1, sampleRateHz = 16_000)
            apmBuf.rewind()
            for (i in 0 until 160) {
                val s = apmBuf.short.toInt()
                assertTrue("Server mic sample leaked", s != 22222)
                if (abs(s) > 500) loud++
            }
        }
        assertTrue("Expected audible intro beeps via APM capture", loud > 10_000)
        assertTrue(engine.isIntroFinished())
    }

    @Test
    fun echoPcmEngine_apmCaptureSupportsSplitBandPcm16AndFloat32() {
        val engine = EchoPcmEngine(playIntroBeeps = false, sampleRateHz = 16_000, delayMs = 10, startArmed = true)
        val inBuf = ByteBuffer.allocate(160 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 160) inBuf.putShort(4321)
        inBuf.rewind()
        engine.pushRemotePcm(inBuf, bitsPerSample = 16, srcSampleRate = 16_000, channels = 1, frames = 160)

        // Split-band 48kHz PCM16: 3 bands * 160 frames * 2 bytes = 960 bytes
        val splitBuf = ByteBuffer.allocateDirect(3 * 160 * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until 3 * 160) splitBuf.putShort(9999)
        engine.fillApmCaptureBuffer(splitBuf, numBands = 3, numFrames = 160, numChannels = 1, sampleRateHz = 48_000)
        splitBuf.rewind()
        assertEquals(4321.toShort(), splitBuf.short) // Band 0 gets client echo
        splitBuf.position(160 * 2)
        assertEquals(0.toShort(), splitBuf.short) // Band 1 stays zeroed (no server mic bleed)

        // Float32 full-band buffer
        inBuf.rewind()
        engine.pushRemotePcm(inBuf, bitsPerSample = 16, srcSampleRate = 16_000, channels = 1, frames = 160)
        val floatBuf = ByteBuffer.allocateDirect(160 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until 160) floatBuf.putFloat(9999f)
        engine.fillApmCaptureBuffer(floatBuf, numBands = 1, numFrames = 160, numChannels = 1, sampleRateHz = 16_000)
        floatBuf.rewind()
        assertEquals(4321f, floatBuf.float, 0.01f)
    }

    @Test
    fun chargeLimitController_unpluggedAt85PercentDoesNotTriggerPause() = runBlocking {
        var enabled = true
        val calls = mutableListOf<Pair<Boolean, ChargeControlMode>>()
        val ctrl = ChargeLimitController(
            isEnabled = { enabled },
            setEnabledConfig = { enabled = it },
            setCharging = { en, _, _, mode ->
                calls.add(en to mode)
                true to "mock_target"
            },
            isDischargingNow = { true },
            delayFn = {}
        )

        ctrl.check(batteryPct = 85, plugged = false, activelyCharging = false)
        assertTrue("Expected no sysfs writes while unplugged at 85%", calls.isEmpty())
        assertNull(ctrl.paused)
        assertEquals("", ctrl.mode)

        ctrl.check(batteryPct = 70, plugged = false, activelyCharging = false)
        assertTrue("Expected no sysfs writes while unplugged at 70%", calls.isEmpty())
        assertNull(ctrl.paused)
        assertEquals("", ctrl.mode)
    }

    @Test
    fun chargeLimitController_pluggedAt85PausesAndResumesAt60AndSerializesCalls() = runBlocking {
        var enabled = true
        val calls = mutableListOf<Pair<Boolean, ChargeControlMode>>()
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val ctrl = ChargeLimitController(
            isEnabled = { enabled },
            setEnabledConfig = { enabled = it },
            setCharging = { en, _, _, mode ->
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                calls.add(en to mode)
                inFlight.decrementAndGet()
                true to "en_power_path"
            },
            isDischargingNow = { true },
            delayFn = { delay(30L) }
        )

        val job1 = async { ctrl.check(batteryPct = 85, plugged = true, activelyCharging = true) }
        val job2 = async { ctrl.check(batteryPct = 85, plugged = true, activelyCharging = false) }
        job1.await()
        job2.await()

        assertEquals(1, maxConcurrent.get())
        assertEquals(1, calls.size)
        assertEquals(false to ChargeControlMode.DISCHARGE, calls[0])
        assertEquals(true, ctrl.paused)
        assertEquals("discharge", ctrl.mode)

        // Reaching 60% resumes charging even when VBUS suspend makes plugged == false
        ctrl.check(batteryPct = 60, plugged = false, activelyCharging = false)
        assertEquals(2, calls.size)
        assertEquals(true to ChargeControlMode.DISCHARGE, calls[1])
        assertEquals(false, ctrl.paused)
    }

    @Test
    fun chargeCompatEngine_dischargingClassificationHandlesMediaTekAndStandardHal() {
        fun isDischarging(statusDischarging: Boolean, statusCharging: Boolean, rawUa: Int, inverted: Boolean): Boolean {
            val ma = ru.gsmbridge.shared.ChargeCompatEngine.normalizeCurrentToMa(
                rawValue = rawUa,
                detectedUnit = ru.gsmbridge.shared.ChargeCompatConstants.UNIT_UA,
                defaultInverted = inverted
            )
            return ru.gsmbridge.shared.ChargeCompatEngine.classifyCurrentFlow(
                normalizedMa = ma,
                statusDischarging = statusDischarging,
                statusCharging = statusCharging
            ) == ru.gsmbridge.shared.CurrentFlow.DISCHARGING
        }

        // MediaTek inverted HAL: positive current = discharging (+183/+317 mA) even while status=CHARGING.
        assertTrue(isDischarging(statusDischarging = false, statusCharging = false, rawUa = +183_000, inverted = true))
        assertTrue(isDischarging(statusDischarging = false, statusCharging = true, rawUa = +317_300, inverted = true))
        assertFalse(isDischarging(statusDischarging = false, statusCharging = false, rawUa = -183_000, inverted = true))
        assertFalse(isDischarging(statusDischarging = false, statusCharging = true, rawUa = -1_500_000, inverted = true))
        assertFalse(isDischarging(statusDischarging = false, statusCharging = true, rawUa = 0, inverted = true))

        // Standard Qualcomm/Pixel HAL: negative current = discharging.
        assertTrue(isDischarging(statusDischarging = false, statusCharging = false, rawUa = -183_000, inverted = false))
        assertTrue(isDischarging(statusDischarging = false, statusCharging = true, rawUa = -250_000, inverted = false))
        assertFalse(isDischarging(statusDischarging = false, statusCharging = false, rawUa = +183_000, inverted = false))
        assertFalse(isDischarging(statusDischarging = false, statusCharging = true, rawUa = +1_200_000, inverted = false))
    }

    @Test
    fun chargeLimitController_revertsRejectedDischargeNodeAndUpgradesStuckIdleAt79() = runBlocking {
        // 1. Rejected DISCHARGE target must be reverted before falling back to IDLE
        val calls = mutableListOf<Triple<Boolean, String?, ChargeControlMode>>()
        val fallbackCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { en, _, pref, mode ->
                calls.add(Triple(en, pref, mode))
                true to if (mode == ChargeControlMode.DISCHARGE) "en_power_path" else "current_cmd"
            },
            isDischargingNow = { false },
            delayFn = {}
        )
        fallbackCtrl.check(batteryPct = 82, plugged = true, activelyCharging = true)
        assertEquals(
            listOf(
                Triple(false, null, ChargeControlMode.DISCHARGE),
                Triple(true, "en_power_path", ChargeControlMode.DISCHARGE),
                Triple(false, null, ChargeControlMode.IDLE)
            ),
            calls
        )
        assertEquals("idle", fallbackCtrl.mode)

        // 2. Persisted stuck idle at 79% auto-upgrades once into true discharge when verified
        val upCalls = mutableListOf<Pair<Boolean, ChargeControlMode>>()
        val stuckIdleCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "idle",
            initialLastTarget = "current_cmd",
            setCharging = { en, _, _, mode ->
                upCalls.add(en to mode)
                true to "en_power_path"
            },
            isDischargingNow = { true },
            delayFn = {}
        )
        stuckIdleCtrl.check(batteryPct = 79, plugged = true, activelyCharging = false)
        assertEquals("discharge", stuckIdleCtrl.mode)
        assertEquals("en_power_path", stuckIdleCtrl.lastTarget)
        assertTrue(upCalls.contains(false to ChargeControlMode.DISCHARGE))

        // 3. Booting unplugged at 45% with paused == null must NOT call su or mark unsupported
        var suCalled = false
        val unpluggedCtrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { _, _, _, _ ->
                suCalled = true
                false to "unsupported"
            },
            isDischargingNow = { true },
            delayFn = {}
        )
        unpluggedCtrl.check(batteryPct = 45, plugged = false, activelyCharging = false)
        assertFalse(suCalled)
        assertFalse(unpluggedCtrl.unsupported)
    }

    @Test
    fun chargeLimitController_setEnabledReturnsStructuredStatusAndRevertsOnUnsupported() = runBlocking {
        // 1. Enabling below 80% arms the cycle cleanly
        var cfg = false
        val armedCtrl = ChargeLimitController(
            isEnabled = { cfg },
            setEnabledConfig = { cfg = it },
            setCharging = { _, _, _, _ -> true to "en_power_path" },
            isDischargingNow = { true },
            delayFn = {}
        )
        val armedRes = armedCtrl.setEnabled(true, batteryPct = 70, plugged = true, activelyCharging = true)
        assertTrue(armedRes.ok)
        assertTrue(armedRes.enabled)
        assertEquals("armed", armedRes.state)
        assertTrue(cfg)

        // 2. Enabling at >=80% with working discharge reports "discharge", disabling restores charging
        val disRes = armedCtrl.setEnabled(true, batteryPct = 85, plugged = true, activelyCharging = true)
        assertTrue(disRes.ok)
        assertEquals("discharge", disRes.state)
        val offRes = armedCtrl.setEnabled(false, batteryPct = 85, plugged = true, activelyCharging = false)
        assertTrue(offRes.ok)
        assertFalse(offRes.enabled)
        assertEquals("restored", offRes.state)
        assertFalse(cfg)

        // 3. Enabling at >=80% on unsupported kernel fails and reverts config back to false
        var unsupCfg = false
        val unsupCtrl = ChargeLimitController(
            isEnabled = { unsupCfg },
            setEnabledConfig = { unsupCfg = it },
            setCharging = { _, _, _, _ -> false to "no_sysfs_node" },
            isDischargingNow = { false },
            delayFn = {}
        )
        val unsupRes = unsupCtrl.setEnabled(true, batteryPct = 85, plugged = true, activelyCharging = true)
        assertFalse(unsupRes.ok)
        assertFalse(unsupRes.enabled)
        assertEquals("unsupported", unsupRes.state)
        assertEquals("no_sysfs_node", unsupRes.detail)
        assertFalse(unsupCfg)
    }

    @Test
    fun chargeLimitController_idleNodeDrainingBelow78ReportsDischargeAndResumesViaIdleAt60() = runBlocking {
        val calls = mutableListOf<Pair<Boolean, ChargeControlMode>>()
        var discharging = false
        val ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            setCharging = { en, _, _, mode ->
                calls.add(en to mode)
                if (!en && mode == ChargeControlMode.DISCHARGE) {
                    false to "no_vbus_node"
                } else {
                    true to "current_cmd"
                }
            },
            isDischargingNow = { discharging },
            delayFn = {}
        )

        // At 80%: DISCHARGE node unavailable -> falls back to IDLE ("idle")
        ctrl.check(batteryPct = 80, plugged = true, activelyCharging = true)
        assertEquals(true, ctrl.paused)
        assertEquals("idle", ctrl.mode)

        // Battery actually drains to 77% on the IDLE node -> reports honest "discharge" label
        ctrl.check(batteryPct = 77, plugged = true, activelyCharging = false)
        assertEquals("discharge", ctrl.mode)

        // At 60%: MUST resume charging using ChargeControlMode.IDLE (the actual sysfs node that paused it!)
        calls.clear()
        ctrl.check(batteryPct = 60, plugged = true, activelyCharging = false)
        assertEquals(false, ctrl.paused)
        assertEquals(listOf(true to ChargeControlMode.IDLE), calls)
    }

    @Test
    fun cfDeployUrl_pointsToCloudflareApiTokensForDirectAutoDeploy() {
        val url = ru.gsmbridge.shared.TransportProfile.CF_DEPLOY_URL
        assertTrue(url.startsWith("https://dash.cloudflare.com/profile/api-tokens?permissionGroupKeys="))
        assertTrue(url.contains("workers_scripts"))
        assertTrue(url.contains("account_settings"))
        assertTrue(url.contains("realtime_admin"))
        assertTrue(url.contains("accountId=*"))
    }

    @Test
    fun chargeLimitController_emergencyMultiNodeRecoveryBelow58AndRestoreAllScript() = runBlocking {
        // Emergency safeguard: even if paused == false, plugged + <=58% + discharging must call restoreAllCharging
        var restoreAllCalls = 0
        val ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = false,
            setCharging = { _, _, _, _ -> true to "single" },
            isDischargingNow = { true },
            restoreAllCharging = {
                restoreAllCalls++
                true to "en_power_path current_cmd"
            },
            delayFn = {}
        )
        ctrl.check(batteryPct = 58, plugged = true, activelyCharging = true)
        assertEquals(1, restoreAllCalls)
        assertEquals(false, ctrl.paused)

        // Script must reset both en_power_path and current_cmd and input_suspend without early exit
        val script = RootHelper.buildRestoreAllChargingScript()
        assertTrue(script.contains("/proc/mtk_battery_cmd/en_power_path"))
        assertTrue(script.contains("/proc/mtk_battery_cmd/current_cmd"))
        assertTrue(script.contains("/sys/class/power_supply/battery/input_suspend"))
        assertFalse("Restore-all script must not exit after first node", script.contains("exit 0; fi; if"))
    }

    @Test
    fun chargeLimitController_resumeFailureDoesNotMarkUnsupportedAndRetries() = runBlocking {
        var failFirst = true
        var restoreCalls = 0
        val ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            setCharging = { _, _, _, _ -> true to "en_power_path" },
            isDischargingNow = { true },
            restoreAllCharging = {
                restoreCalls++
                if (failFirst) {
                    failFirst = false
                    false to "su_timeout"
                } else {
                    true to "en_power_path"
                }
            },
            delayFn = {}
        )
        // Transient su failure at 60% must NOT markUnsupported and must keep paused=true
        ctrl.check(batteryPct = 60, plugged = false, activelyCharging = false)
        assertFalse(ctrl.unsupported)
        assertEquals(true, ctrl.paused)
        assertEquals(1, restoreCalls)

        // Next 20s tick retries and succeeds
        ctrl.check(batteryPct = 59, plugged = false, activelyCharging = false)
        assertFalse(ctrl.unsupported)
        assertEquals(false, ctrl.paused)
        assertEquals(2, restoreCalls)
    }

    @Test
    fun chargeLimitController_rebootClearsPausedWithoutBlacklistingAndProbingFlagTracks4sWindow() = runBlocking {
        var savedBoot = -1
        var sawProbingDuringDelay = false
        lateinit var ctrl: ChargeLimitController
        ctrl = ChargeLimitController(
            isEnabled = { true },
            setEnabledConfig = {},
            initialPaused = true,
            initialMode = "discharge",
            initialLastTarget = "en_power_path",
            initialBootCount = 5,
            currentBootCount = 6,
            onBootCountChanged = { savedBoot = it },
            setCharging = { _, skip, _, _ ->
                assertFalse("Reboot must not blacklist working en_power_path", "en_power_path" in skip)
                true to "en_power_path"
            },
            isDischargingNow = { true },
            delayFn = {
                sawProbingDuringDelay = ctrl.isPauseOrProbing
            }
        )
        assertEquals(6, savedBoot)
        assertNull("Reboot mid-discharge should clear stale persisted paused state", ctrl.paused)

        ctrl.check(batteryPct = 82, plugged = true, activelyCharging = true)
        assertTrue("isPauseOrProbing must be true during 4s discharge verification window", sawProbingDuringDelay)
        assertEquals(true, ctrl.paused)
    }
}
