package ru.gsmbridge.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.BatteryManager
import ru.gsmbridge.shared.SharedHelpers
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Manual RX/TX and silence self-tests for verified privileged audio routing.
 * Live WebRTC audio runs in WebRtcBridge.kt via JavaAudioDeviceModule.
 */
object CallAudioSelfTest {
    const val TX_RATE = 48000

    @SuppressLint("MissingPermission")
    fun runRxSelfTest(log: (String) -> Unit) {
        val sr = 16000
        val durSec = 3
        val minIn = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        for ((label, src) in listOf(
            "VOICE_DOWNLINK" to MediaRecorder.AudioSource.VOICE_DOWNLINK,
            "VOICE_CALL" to MediaRecorder.AudioSource.VOICE_CALL
        )) {
            var r: AudioRecord? = null
            try {
                r = AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minIn * 4)
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    log("RX $label: FAIL state=${r.state} (check Magisk module)")
                    continue
                }
                r.startRecording()
                val target = sr * durSec
                val chunk = ShortArray(minIn / 2)
                var total = 0
                var nonZero = 0
                var peak = 0
                var sumSq = 0.0
                val deadline = System.currentTimeMillis() + (durSec + 2) * 1000L
                while (total < target && System.currentTimeMillis() < deadline) {
                    val n = r.read(chunk, 0, minOf(chunk.size, target - total))
                    if (n <= 0) break
                    for (i in 0 until n) {
                        val s = chunk[i].toInt()
                        val a = abs(s)
                        if (a > 0) nonZero++
                        if (a > peak) peak = a
                        sumSq += s.toDouble() * s.toDouble()
                    }
                    total += n
                }
                r.stop()
                val rms = if (total > 0) sqrt(sumSq / total) else 0.0
                val rmsDb = if (rms > 0) 20.0 * log10(rms / 32768.0) else -120.0
                val peakDb = if (peak > 0) 20.0 * log10(peak / 32768.0) else -120.0
                log("RX $label: OK samples=$total nonZero=$nonZero rms=${"%.1f".format(rmsDb)}dB peak=${"%.1f".format(peakDb)}dB")
            } catch (e: Exception) {
                log("RX $label: ERR ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { r?.release() }
            }
        }
    }

    fun runTxSelfTest(context: Context, log: (String) -> Unit) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val telephonyOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        if (telephonyOut == null) {
            log("TX: TYPE_TELEPHONY (id=12/18) not found")
            return
        }
        val tests = listOf(
            Triple(2, "SIGNALLING 48k stereo", AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING),
            Triple(3, "MEDIA 48k stereo", AudioAttributes.USAGE_MEDIA)
        )
        for ((beeps, label, usage) in tests) {
            val pcmStereo = buildStereoBeep(TX_RATE, if (beeps == 2) 988.0 else 1046.0, beeps)
            var track: AudioTrack? = null
            try {
                val minBuf = AudioTrack.getMinBufferSize(TX_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(TX_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(pcmStereo.size * 2, minBuf * 2))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                val setOk = track.setPreferredDevice(telephonyOut)
                track.write(pcmStereo, 0, pcmStereo.size)
                track.play()
                Thread.sleep((pcmStereo.size / 2) * 1000L / TX_RATE + 300L)
                log("TX $beeps beeps ($label): setPref=$setOk routedType=${track.routedDevice?.type}")
            } catch (e: Exception) {
                log("TX $label: ERR ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { track?.stop(); track?.release() }
            }
            Thread.sleep(600)
        }
        log("Ask the other party: which beeps (2 or 3) were heard clearly?")
    }

    @SuppressLint("MissingPermission")
    fun runSilentRxCheck(context: Context, log: (String) -> Unit) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        fun measureDownlinkDb(): Double? {
            val sr = 16000
            val minIn = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            var r: AudioRecord? = null
            return try {
                r = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_DOWNLINK,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minIn * 4
                )
                if (r.state != AudioRecord.STATE_INITIALIZED) return null
                r.startRecording()
                val target = sr // 1 second
                val buf = ShortArray(minIn / 2)
                var total = 0
                var sumSq = 0.0
                val deadline = System.currentTimeMillis() + 2500L
                while (total < target && System.currentTimeMillis() < deadline) {
                    val n = r.read(buf, 0, minOf(buf.size, target - total))
                    if (n <= 0) break
                    for (i in 0 until n) {
                        val s = buf[i].toDouble()
                        sumSq += s * s
                    }
                    total += n
                }
                r.stop()
                val rms = if (total > 0) sqrt(sumSq / total) else 0.0
                if (rms > 0) 20.0 * log10(rms / 32768.0) else -120.0
            } catch (_: Exception) {
                null
            } finally {
                runCatching { r?.release() }
            }
        }

        try {
            runCatching { am.setParameters("Set_SpeechCall_DL_Mute=0") }
            Thread.sleep(150)
            val dbOpen = measureDownlinkDb()
            runCatching { am.setParameters("Set_SpeechCall_DL_Mute=1") }
            Thread.sleep(150)
            val dbMuted = measureDownlinkDb()
            if (dbOpen == null || dbMuted == null) {
                log("Silence test: failed to open VOICE_DOWNLINK (requires active call and Magisk priv-app)")
                return
            }
            val diff = dbMuted - dbOpen
            log("DL_Mute=0: ${"%.1f".format(dbOpen)} dB | DL_Mute=1: ${"%.1f".format(dbMuted)} dB (Δ=${"%.1f".format(diff)} dB)")
            val hint = when {
                dbOpen < -80.0 -> "Remote side was silent — repeat the test while the other party speaks."
                diff > -6.0 -> "OK: remote voice still reaches client (VOICE_DOWNLINK alive) while server speaker is muted."
                else -> "WARNING: DL_Mute attenuated VOICE_DOWNLINK! If client loses voice, turn off the HAL mute switch."
            }
            log(hint)
        } finally {
            val cfg = BridgeConfig(context)
            val restoreVal = if (BridgeInCallService.currentCall != null && cfg.hwDlMuteEnabled && cfg.routingMode != "phone_and_pc") 1 else 0
            runCatching { am.setParameters("Set_SpeechCall_DL_Mute=$restoreVal") }
        }
    }

    private fun buildStereoBeep(sr: Int, freqHz: Double, count: Int): ShortArray {
        val tone = (sr * 0.28).toInt()
        val gap = (sr * 0.22).toInt()
        val frames = count * (tone + gap)
        val out = ShortArray(frames * 2)
        var fi = 0
        for (c in 0 until count) {
            for (i in 0 until tone) {
                val env = when {
                    i < 400 -> i / 400.0
                    i > tone - 400 -> (tone - i) / 400.0
                    else -> 1.0
                }
                val v = (sin(2.0 * Math.PI * freqHz * i / sr) * 22000.0 * env).toInt().toShort()
                out[fi * 2] = v
                out[fi * 2 + 1] = v
                fi++
            }
            fi += gap
        }
        return out
    }
}

enum class ChargeControlMode { DISCHARGE, IDLE }

object RootHelper {

    private const val MAX_EXEC_OUTPUT_CHARS = 256 * 1024

    @Volatile
    private var observedChargingSign: Int = 0

    private data class ChargeTarget(
        val key: String,
        val path: String?,
        val enableValue: String,
        val disableValue: String
    )

    private val dischargeTargets = listOf(
        ChargeTarget("/proc/mtk_battery_cmd/en_power_path", "/proc/mtk_battery_cmd/en_power_path", "1", "0"),
        ChargeTarget("/proc/mtk_battery_cmd/current_cmd#discharge", "/proc/mtk_battery_cmd/current_cmd", "0 0", "1 1"),
        ChargeTarget("/sys/class/power_supply/battery/input_suspend", "/sys/class/power_supply/battery/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/usb/input_suspend", "/sys/class/power_supply/usb/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/mtk-master-charger/input_suspend", "/sys/class/power_supply/mtk-master-charger/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/main/input_suspend", "/sys/class/power_supply/main/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/batt_slate_mode", "/sys/class/power_supply/battery/batt_slate_mode", "0", "1"),
        ChargeTarget("acc#discharge", path = null, enableValue = "-e", disableValue = "-d")
    )

    private val idleTargets = listOf(
        ChargeTarget("acc", path = null, enableValue = "-e", disableValue = "-d"),
        ChargeTarget("/sys/devices/platform/charger/bypass_charger", "/sys/devices/platform/charger/bypass_charger", "0", "1"),
        ChargeTarget("/sys/class/power_supply/mtk-master-charger/charging_enabled", "/sys/class/power_supply/mtk-master-charger/charging_enabled", "1", "0"),
        ChargeTarget("/proc/mtk_battery_cmd/current_cmd", "/proc/mtk_battery_cmd/current_cmd", "0 0", "0 1"),
        ChargeTarget("/sys/class/power_supply/battery/input_suspend", "/sys/class/power_supply/battery/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/charging_enabled", "/sys/class/power_supply/battery/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/battery_charging_enabled", "/sys/class/power_supply/battery/battery_charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/mmi_charging_enable", "/sys/class/power_supply/battery/mmi_charging_enable", "1", "0"),
        ChargeTarget("/sys/devices/platform/battery/ChargerEnable", "/sys/devices/platform/battery/ChargerEnable", "1", "0")
    )

    private fun buildTargetStep(target: ChargeTarget, enabled: Boolean): String {
        val path = target.path
        if (path != null) {
            val value = if (enabled) target.enableValue else target.disableValue
            return "if [ -e '$path' ] && echo '$value' > '$path' 2>/dev/null; then echo 'OK:${target.key}'; exit 0; fi"
        }
        val findAcc = "ACC=\$(command -v acc || ([ -x /sbin/acc ] && echo /sbin/acc) || ([ -x /dev/.vr25/acc/acca ] && echo /dev/.vr25/acc/acca))"
        return if (target.key == "acc#discharge" && !enabled) {
            "$findAcc; if [ -n \"\$ACC\" ]; then \"\$ACC\" -s prioritize_batt_idle_mode=false >/dev/null 2>&1; if \"\$ACC\" -d >/dev/null 2>&1; then echo 'OK:${target.key}'; exit 0; fi; fi"
        } else {
            val flag = if (enabled) target.enableValue else target.disableValue
            "$findAcc; if [ -n \"\$ACC\" ] && \"\$ACC\" $flag >/dev/null 2>&1; then echo 'OK:${target.key}'; exit 0; fi"
        }
    }

    fun exec(cmd: String, timeoutSec: Long = 20): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            runCatching { proc.outputStream.close() }
            val sb = StringBuilder()
            val sbLock = Any()
            val reader = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            synchronized(sbLock) {
                                val remaining = MAX_EXEC_OUTPUT_CHARS - sb.length
                                if (remaining > 0) {
                                    if (line.length + 1 <= remaining) {
                                        sb.append(line).append('\n')
                                    } else {
                                        sb.append(line, 0, remaining)
                                    }
                                }
                            }
                            line = br.readLine()
                        }
                    }
                }
            }
            reader.start()
            val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(1000)
                val out = synchronized(sbLock) { sb.toString() }
                return -1 to (out + "\n[TIMEOUT]")
            }
            reader.join(2000)
            if (reader.isAlive) {
                runCatching { proc.inputStream.close() }
                reader.join(500)
            }
            val out = synchronized(sbLock) { sb.toString().trimEnd() }
            proc.exitValue() to out
        } catch (e: Exception) {
            -1 to "EXCEPTION: ${e.message}"
        }
    }

    internal fun buildChargeControlScript(
        enabled: Boolean,
        skipTargets: Set<String> = emptySet(),
        preferredTarget: String? = null,
        mode: ChargeControlMode = ChargeControlMode.IDLE
    ): String {
        val baseTargets = when (mode) {
            ChargeControlMode.DISCHARGE -> dischargeTargets
            ChargeControlMode.IDLE -> idleTargets
        }
        val otherTargets = when (mode) {
            ChargeControlMode.DISCHARGE -> idleTargets
            ChargeControlMode.IDLE -> dischargeTargets
        }
        val ordered = if (preferredTarget != null) {
            val preferred = baseTargets.firstOrNull { it.key == preferredTarget }
                ?: if (enabled) otherTargets.firstOrNull { it.key == preferredTarget } else null
            if (preferred != null) {
                listOf(preferred) + baseTargets.filter { it.key != preferred.key }
            } else {
                baseTargets
            }
        } else {
            baseTargets
        }
        val steps = ordered
            .filter { it.key !in skipTargets }
            .map { buildTargetStep(it, enabled) } +
            "echo 'FAIL'; exit 1"
        return steps.joinToString("; ")
    }

    /** Safely toggles charging via ACC or known MediaTek/Xiaomi sysfs/proc nodes in a single su invocation. */
    fun setChargingEnabled(
        enabled: Boolean,
        skipTargets: Set<String> = emptySet(),
        preferredTarget: String? = null,
        mode: ChargeControlMode = ChargeControlMode.IDLE
    ): Pair<Boolean, String> {
        val script = buildChargeControlScript(enabled, skipTargets, preferredTarget, mode)
        val (code, out) = exec(script, 10)
        val okLine = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("OK:") }
        if (code == 0 && okLine != null) {
            return true to okLine.removePrefix("OK:")
        }
        return false to "supported charge control node not found"
    }

    internal fun buildRestoreAllChargingScript(): String {
        val seenPaths = LinkedHashSet<String>()
        val steps = mutableListOf("RESTORED=\"\"")
        val allTargets = dischargeTargets + idleTargets
        for (t in allTargets) {
            val path = t.path
            if (path != null) {
                if (!seenPaths.add(path)) continue
                steps.add("if [ -e '$path' ] && echo '${t.enableValue}' > '$path' 2>/dev/null; then RESTORED=\"\$RESTORED ${t.key}\"; fi")
            }
        }
        val findAcc = "ACC=\$(command -v acc || ([ -x /sbin/acc ] && echo /sbin/acc) || ([ -x /dev/.vr25/acc/acca ] && echo /dev/.vr25/acc/acca))"
        steps.add("$findAcc; if [ -n \"\$ACC\" ] && \"\$ACC\" -e >/dev/null 2>&1; then RESTORED=\"\$RESTORED acc\"; fi")
        steps.add("if [ -n \"\$RESTORED\" ]; then echo \"OK:\$RESTORED\"; exit 0; else echo 'FAIL'; exit 1; fi")
        return steps.joinToString("; ")
    }

    /**
     * Resets EVERY known charging-gate sysfs/proc node in a single su call so a latched node
     * (e.g. MediaTek en_power_path=0 alongside current_cmd) can never leave the phone discharging.
     */
    fun restoreAllChargingNodes(): Pair<Boolean, String> {
        val (code, out) = exec(buildRestoreAllChargingScript(), 10)
        val okLine = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("OK:") }
        if (code == 0 && okLine != null) {
            return true to okLine.removePrefix("OK:").trim()
        }
        return false to "supported charge control node not found"
    }

    fun chargingCurrentSign(): Int = when {
        observedChargingSign != 0 -> observedChargingSign
        SharedHelpers.isMediaTekHal() -> -1
        else -> 1
    }

    /**
     * Determines whether the battery is genuinely discharging.
     * Prioritizes real current_now magnitude/polarity over BATTERY_STATUS_CHARGING because MediaTek
     * kernels (e.g. begonia/mt6785) keep reporting status=Charging even when en_power_path=0 is
     * actively discharging the battery at +300 mA.
     */
    internal fun isCurrentDischarging(status: Int, currentNowUa: Int, chargingCurrentSign: Int): Boolean {
        if (currentNowUa != Int.MIN_VALUE && abs(currentNowUa) > 50_000) {
            return if (chargingCurrentSign < 0) currentNowUa > 50_000 else currentNowUa < -50_000
        }
        return status == BatteryManager.BATTERY_STATUS_DISCHARGING
    }

    internal fun observeChargingSign(status: Int, currentNowUa: Int, chargeLimitPaused: Boolean = false) {
        if (currentNowUa == Int.MIN_VALUE) return
        if (status == BatteryManager.BATTERY_STATUS_DISCHARGING && abs(currentNowUa) >= 50_000) {
            // Unplugged discharge gives unambiguous polarity: charging sign is the opposite of discharge sign.
            observedChargingSign = if (currentNowUa > 0) -1 else 1
        } else if (!chargeLimitPaused && status == BatteryManager.BATTERY_STATUS_CHARGING && abs(currentNowUa) >= 500_000) {
            // Only learn from high-current active charging (>= 500 mA) while charge limit is NOT paused.
            observedChargingSign = if (currentNowUa < 0) -1 else 1
        }
    }

    fun readBatteryCurrentMa(context: Context, chargeLimitPaused: Boolean = false): Int? {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        observeChargingSign(status, raw, chargeLimitPaused)
        return if (raw != Int.MIN_VALUE && raw != 0) raw / 1000 else null
    }

    fun isDischargingNow(context: Context, chargeLimitPaused: Boolean = false): Boolean {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val currentNow = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        observeChargingSign(status, currentNow, chargeLimitPaused)
        return isCurrentDischarging(status, currentNow, chargingCurrentSign())
    }
}
