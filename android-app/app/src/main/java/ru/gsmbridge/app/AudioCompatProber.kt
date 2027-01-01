package ru.gsmbridge.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.DeviceAudioCapabilities
import ru.gsmbridge.shared.FlingerTxTrackState
import ru.gsmbridge.shared.SharedHelpers

/**
 * Read-only hardware, audio_policy, and live TX diagnostics prober for Tone Server.
 * Never writes system files, never captures audio recordings, and never emits PII.
 */
object AudioCompatProber {
    private val POLICY_PATHS = listOf(
        "/vendor/etc/audio_policy_configuration.xml",
        "/vendor/etc/audio/audio_policy_configuration.xml",
        "/odm/etc/audio_policy_configuration.xml",
        "/system/etc/audio_policy_configuration.xml",
        "/system/vendor/etc/audio_policy_configuration.xml"
    )

    internal fun buildPolicyProbeScript(paths: List<String> = POLICY_PATHS): String = buildString {
        append("echo __ROOT_OK__; ")
        append("FOUND=0; ")
        append("for p in ")
        append(paths.joinToString(" ") { "'$it'" })
        append("; do if [ -r \"\$p\" ]; then echo __POLICY_XML__; cat \"\$p\" 2>/dev/null; FOUND=1; break; fi; done; ")
        append("if [ \"\$FOUND\" -eq 0 ]; then echo __POLICY_DUMP__; dumpsys -t 2 media.audio_policy 2>/dev/null; fi")
    }

    fun probeCapabilities(
        context: Context,
        safeToOpenAudioRecord: Boolean = false
    ): DeviceAudioCapabilities {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val hasTelephonyTx = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        }.getOrDefault(false)

        val privAudioReady = ContextCompat.checkSelfPermission(
            context,
            "android.permission.CAPTURE_AUDIO_OUTPUT"
        ) == PackageManager.PERMISSION_GRANTED

        val socManufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""
        val socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        val socFamily = AudioCompatEngine.detectSocFamily(
            hardware = Build.HARDWARE.orEmpty(),
            board = Build.BOARD.orEmpty(),
            socManufacturer = socManufacturer,
            socModel = socModel
        )
        val romFamily = SharedHelpers.detectRomFamily()

        // Read-only root probe of audio_policy_configuration.xml with dumpsys media.audio_policy fallback.
        val policyScript = buildPolicyProbeScript()
        val (code, rawOut) = RootHelper.exec(policyScript, timeoutSec = 5)
        val rootOk = code == 0 && rawOut.contains("__ROOT_OK__")
        var policySource = "fallback"
        var policySummary = AudioCompatEngine.parseAudioPolicyCapabilities("")
        if (rootOk) {
            policySource = when {
                rawOut.contains("__POLICY_XML__") -> "xml"
                rawOut.contains("__POLICY_DUMP__") -> "dumpsys"
                else -> "fallback"
            }
            policySummary = AudioCompatEngine.parseAudioPolicyCapabilities(rawOut)
            // Some OEMs keep incall_music in included XMLs; fall back to dumpsys if XML lacked incall_music/TELEPHONY_TX.
            if (policySource == "xml" && !policySummary.hasIncallMusicProfile && !policySummary.hasTelephonyTxPort) {
                val (dCode, dumpOut) = RootHelper.exec("dumpsys -t 2 media.audio_policy 2>/dev/null", timeoutSec = 4)
                if (dCode == 0 && dumpOut.isNotBlank()) {
                    val dumpSummary = AudioCompatEngine.parseAudioPolicyCapabilities(dumpOut)
                    if (dumpSummary.hasIncallMusicProfile || dumpSummary.hasTelephonyTxPort || dumpSummary.rates.isNotEmpty()) {
                        policySource = "dumpsys"
                        policySummary = dumpSummary
                    }
                }
            }
        }

        var voiceDownlinkOk: Boolean? = null
        var voiceCallOk: Boolean? = null
        if (safeToOpenAudioRecord &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            voiceDownlinkOk = probeAudioRecordInit(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            voiceCallOk = probeAudioRecordInit(MediaRecorder.AudioSource.VOICE_CALL)
        }

        return DeviceAudioCapabilities(
            deviceModel = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            socFamily = socFamily,
            romFamily = romFamily,
            sdkInt = Build.VERSION.SDK_INT,
            hasTelephonyTxDevice = hasTelephonyTx || policySummary.hasTelephonyTxPort,
            telephonyTxRates = policySummary.rates,
            telephonyTxStereo = policySummary.supportsStereo,
            telephonyTxMono = policySummary.supportsMono,
            hasIncallMusicProfile = policySummary.hasIncallMusicProfile,
            voiceDownlinkOk = voiceDownlinkOk,
            voiceCallOk = voiceCallOk,
            privAudioReady = privAudioReady,
            rootAvailable = rootOk,
            policySource = policySource,
            probedAtMs = System.currentTimeMillis()
        )
    }

    /**
     * Tests AudioRecord initialization without starting recording (never captures audio).
     * Returns true when initialized, false only on explicit permission/security failure,
     * and null when uninitialized while idle (some modems only allow opening VOICE_DOWNLINK in-call).
     */
    @SuppressLint("MissingPermission")
    private fun probeAudioRecordInit(source: Int): Boolean? {
        val sr = 16_000
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        var rec: AudioRecord? = null
        return try {
            rec = AudioRecord(source, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            if (rec.state == AudioRecord.STATE_INITIALIZED) true else null
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { rec?.release() }
        }
    }

    /**
     * One-shot read-only root diagnostic during/after a TX anomaly.
     * Parses `dumpsys audio` (scoped to currently started players) and `dumpsys media.audio_flinger`
     * (ground-truth mixer gain) into two booleans only — raw dumps are discarded immediately so zero PII is ever stored.
     */
    fun captureLiveTxDiagnostics(context: Context, activeSessionId: Int = -1): Pair<Boolean, Boolean> {
        val uid = context.applicationInfo.uid
        val pid = Process.myPid()
        val (aCode, audioDump) = RootHelper.exec("dumpsys -t 2 audio 2>/dev/null", timeoutSec = 4)
        val rawCallMuted = if (aCode == 0 && audioDump.isNotBlank()) {
            AudioCompatEngine.parseAudioCallMuted(audioDump, uid = uid, pid = pid, activeSessionId = activeSessionId)
        } else false

        val (fCode, flingerDump) = RootHelper.exec("dumpsys -t 2 media.audio_flinger 2>/dev/null", timeoutSec = 4)
        val flingerState = if (fCode == 0 && flingerDump.isNotBlank()) {
            AudioCompatEngine.parseFlingerTxState(flingerDump, uid = uid, activeSessionId = activeSessionId)
        } else FlingerTxTrackState.UNKNOWN

        val gainInf = flingerState == FlingerTxTrackState.MUTED_INF
        // If AudioFlinger proves the live TELEPHONY_TX track is playing at finite non-zero gain,
        // do not false-flag a benign PlaybackActivityMonitor log entry as a hard TX mute.
        val callMuted = rawCallMuted && flingerState != FlingerTxTrackState.ACTIVE_UNMUTED
        return callMuted to gainInf
    }
}
