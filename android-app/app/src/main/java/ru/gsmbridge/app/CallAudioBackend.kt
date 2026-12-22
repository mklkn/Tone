package ru.gsmbridge.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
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
        val cfg = BridgeConfig(context)
        val restoreVal = if (BridgeInCallService.currentCall != null && cfg.hwDlMuteEnabled && cfg.routingMode != "phone_and_pc") 1 else 0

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

object RootHelper {

    fun exec(cmd: String, timeoutSec: Long = 20): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            sb.append(line).append('\n')
                            line = br.readLine()
                        }
                    }
                }
            }
            reader.start()
            val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                reader.join(1000)
                return -1 to (sb.toString() + "\n[TIMEOUT]")
            }
            reader.join(2000)
            proc.exitValue() to sb.toString().trimEnd()
        } catch (e: Exception) {
            -1 to "EXCEPTION: ${e.message}"
        }
    }

    internal fun buildChargeControlScript(
        enabled: Boolean,
        skipTargets: Set<String> = emptySet(),
        preferredTarget: String? = null
    ): String {
        val accFlag = if (enabled) "-e" else "-d"
        val sysfsCandidates = listOf(
            "/sys/devices/platform/charger/bypass_charger" to (if (enabled) "0" else "1"),
            "/sys/class/power_supply/mtk-master-charger/charging_enabled" to (if (enabled) "1" else "0"),
            "/proc/mtk_battery_cmd/current_cmd" to (if (enabled) "0 0" else "0 1"),
            "/sys/class/power_supply/battery/input_suspend" to (if (enabled) "0" else "1"),
            "/sys/class/power_supply/battery/charging_enabled" to (if (enabled) "1" else "0"),
            "/sys/class/power_supply/battery/battery_charging_enabled" to (if (enabled) "1" else "0"),
            "/sys/class/power_supply/battery/mmi_charging_enable" to (if (enabled) "1" else "0"),
            "/sys/devices/platform/battery/ChargerEnable" to (if (enabled) "1" else "0")
        )
        val steps = mutableListOf<String>()
        val accStep = "ACC=\$(command -v acc || ([ -x /sbin/acc ] && echo /sbin/acc) || ([ -x /dev/.vr25/acc/acca ] && echo /dev/.vr25/acc/acca)); " +
            "if [ -n \"\$ACC\" ] && \"\$ACC\" $accFlag >/dev/null 2>&1; then echo 'OK:acc'; exit 0; fi"
        fun sysfsStep(path: String, value: String): String =
            "if [ -e '$path' ] && echo '$value' > '$path' 2>/dev/null; then echo 'OK:$path'; exit 0; fi"

        val orderedSysfs = if (preferredTarget != null && preferredTarget != "acc") {
            sysfsCandidates.filter { it.first == preferredTarget } + sysfsCandidates.filter { it.first != preferredTarget }
        } else {
            sysfsCandidates
        }
        val tryAccFirst = preferredTarget == null || preferredTarget == "acc"
        if (tryAccFirst && "acc" !in skipTargets) steps.add(accStep)
        for ((path, value) in orderedSysfs) {
            if (path !in skipTargets) steps.add(sysfsStep(path, value))
        }
        if (!tryAccFirst && "acc" !in skipTargets) steps.add(accStep)
        steps.add("echo 'FAIL'; exit 1")
        return steps.joinToString("; ")
    }

    /** Safely toggles charging via ACC or known MediaTek/Xiaomi sysfs/proc nodes in a single su invocation. */
    fun setChargingEnabled(
        enabled: Boolean,
        skipTargets: Set<String> = emptySet(),
        preferredTarget: String? = null
    ): Pair<Boolean, String> {
        val script = buildChargeControlScript(enabled, skipTargets, preferredTarget)
        val (code, out) = exec(script, 10)
        val okLine = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("OK:") }
        if (code == 0 && okLine != null) {
            return true to okLine.removePrefix("OK:")
        }
        return false to "supported charge control node not found"
    }
}
