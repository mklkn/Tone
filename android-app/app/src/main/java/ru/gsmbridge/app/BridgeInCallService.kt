package ru.gsmbridge.app

import android.content.Context
import android.media.AudioManager
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BridgeInCallService : InCallService() {

    companion object {
        @Volatile var instance: BridgeInCallService? = null
        @Volatile var currentCall: Call? = null
        @Volatile var currentCallId: String? = null
        @Volatile var pendingOutgoingCallId: String? = null
        @Volatile var phoneMicMuted: Boolean = false
        var onCallEvent: ((event: String, callId: String, simSlot: Int, number: String, state: String) -> Unit)? = null

        internal fun resetHalMutesWith(setter: (String) -> Unit) {
            setter("Set_SpeechCall_DL_Mute=0")
            setter("Set_SpeechCall_UL_Mute=0")
        }

        fun resetHalMutes(context: Context) {
            runCatching {
                val am = context.getSystemService(AUDIO_SERVICE) as AudioManager
                resetHalMutesWith { param -> am.setParameters(param) }
            }
        }
    }

    private lateinit var dualSim: DualSimManager
    private lateinit var config: BridgeConfig
    private var prevRingerMode: Int? = null
    private var prevVoiceCallVol: Int? = null
    private var prevSpeakerOn: Boolean? = null
    @Volatile private var userOverrodeMicMute = false
    private val callIds = ConcurrentHashMap<Call, String>()
    private val mainHandler by lazy { android.os.Handler(mainLooper) }
    private val reapplySilenceTask = Runnable {
        if (callIds.isNotEmpty() && config.routingMode != "phone_and_pc") {
            enforceSilentBridgeAudio(silenceRinger = false)
        }
    }

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            val cid = callIds.computeIfAbsent(call) { UUID.randomUUID().toString() }
            val slot = dualSim.resolveSlotFromHandle(call.details.accountHandle)
            val num = call.details.handle?.schemeSpecificPart ?: ""
            val stateName = when (state) {
                Call.STATE_RINGING -> "ringing"
                Call.STATE_DIALING, Call.STATE_CONNECTING -> "dialing"
                Call.STATE_ACTIVE -> "active"
                Call.STATE_HOLDING -> "holding"
                Call.STATE_DISCONNECTED -> "ended"
                else -> return
            }
            if (state == Call.STATE_ACTIVE && config.routingMode != "phone_and_pc") {
                enforceSilentBridgeAudio(silenceRinger = false)
                scheduleSilentReapply()
            }
            if (state == Call.STATE_DISCONNECTED) {
                callIds.remove(call)
                val wasPrimary = (currentCall == call)
                onCallEvent?.invoke("call.state", cid, slot, num, "ended")
                if (wasPrimary) {
                    promoteNextCallOrClear()
                }
                if (callIds.isEmpty()) restoreRinger()
            } else {
                onCallEvent?.invoke("call.state", cid, slot, num, stateName)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        dualSim = DualSimManager(this)
        config = BridgeConfig(this)
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        @Suppress("DEPRECATION")
        val isIncoming = call.state == Call.STATE_RINGING
        val hasActivePrimary = currentCall != null && currentCall != call
        val callId = if (!isIncoming && !hasActivePrimary && pendingOutgoingCallId != null) {
            pendingOutgoingCallId!!.also { pendingOutgoingCallId = null }
        } else {
            UUID.randomUUID().toString()
        }
        callIds[call] = callId
        call.registerCallback(callback)

        val slot = dualSim.resolveSlotFromHandle(call.details.accountHandle)
        val num = call.details.handle?.schemeSpecificPart ?: ""

        // Keep existing active call as primary; do not let call-waiting hijack it
        if (!hasActivePrimary) {
            currentCall = call
            currentCallId = callId
            userOverrodeMicMute = false
        }

        if (isIncoming) {
            val mode = config.routingMode
            val pcOnline = BridgeService.pcOnline
            if (mode == "reject_if_pc_offline" && !pcOnline) {
                call.reject(false, null)
                onCallEvent?.invoke("call.state", callId, slot, num, "rejected")
                return
            }
            if (mode != "phone_and_pc" && !hasActivePrimary) {
                enforceSilentBridgeAudio(silenceRinger = mode == "pc_only_silent")
            }
            onCallEvent?.invoke("call.incoming", callId, slot, num, "ringing")
        } else {
            if (config.routingMode != "phone_and_pc" && !hasActivePrimary) {
                enforceSilentBridgeAudio(silenceRinger = false)
            }
            onCallEvent?.invoke("call.state", callId, slot, num, "dialing")
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callback)
        callIds.remove(call)
        if (currentCall == call) {
            promoteNextCallOrClear()
        }
        if (callIds.isEmpty()) restoreRinger()
    }

    fun answerCurrent() {
        if (config.routingMode != "phone_and_pc") {
            enforceSilentBridgeAudio(silenceRinger = false)
            scheduleSilentReapply()
        } else {
            restoreRinger()
        }
        currentCall?.answer(VideoProfile.STATE_AUDIO_ONLY)
    }

    fun rejectCurrent() {
        currentCall?.reject(false, null)
    }

    fun hangupCurrent() {
        currentCall?.disconnect()
    }

    /** Re-asserts earpiece/mic silence after MediaTek DSP or WebRTC audio track setup. */
    fun reapplySilentAudioIfActive() {
        if (callIds.isNotEmpty() && config.routingMode != "phone_and_pc") {
            mainHandler.post(reapplySilenceTask)
        }
    }

    private fun scheduleSilentReapply() {
        mainHandler.removeCallbacks(reapplySilenceTask)
        mainHandler.postDelayed(reapplySilenceTask, 350L)
        mainHandler.postDelayed(reapplySilenceTask, 1200L)
    }

    private fun promoteNextCallOrClear() {
        val next = callIds.entries.firstOrNull()
        currentCall = next?.key
        currentCallId = next?.value
        if (next != null && config.routingMode != "phone_and_pc") {
            enforceSilentBridgeAudio(silenceRinger = false)
            scheduleSilentReapply()
        }
    }

    fun setHold(held: Boolean) {
        if (held) currentCall?.hold() else currentCall?.unhold()
    }

    fun setPhoneMicMuted(muted: Boolean) {
        userOverrodeMicMute = true
        phoneMicMuted = muted
        runCatching {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.isMicrophoneMute = muted
            if (!muted || config.hwDlMuteEnabled) {
                am.setParameters("Set_SpeechCall_UL_Mute=${if (muted) 1 else 0}")
            }
        }
    }

    fun sendDtmf(digit: Char) {
        val c = currentCall ?: return
        c.playDtmfTone(digit)
        android.os.Handler(mainLooper).postDelayed({ runCatching { c.stopDtmfTone() } }, 180)
    }

    /** Silences the server phone speaker/earpiece and physical mic so nobody nearby hears or is heard. */
    private fun enforceSilentBridgeAudio(silenceRinger: Boolean) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (silenceRinger) {
            runCatching {
                (getSystemService(TELECOM_SERVICE) as android.telecom.TelecomManager).silenceRinger()
            }
            runCatching {
                val currentMode = am.ringerMode
                am.ringerMode = AudioManager.RINGER_MODE_SILENT
                if (prevRingerMode == null) prevRingerMode = currentMode
            }
        }
        runCatching {
            if (prevSpeakerOn == null) {
                @Suppress("DEPRECATION")
                prevSpeakerOn = am.isSpeakerphoneOn
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            if (prevVoiceCallVol == null) prevVoiceCallVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            val minVol = runCatching { am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(0)
            runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, minVol, 0) }
            runCatching { am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_MUTE, 0) }
            if (config.hwDlMuteEnabled) {
                runCatching { am.setParameters("Set_SpeechCall_DL_Mute=1") }
            }
            if (!userOverrodeMicMute) {
                am.isMicrophoneMute = true
                phoneMicMuted = true
                if (config.hwDlMuteEnabled) {
                    runCatching { am.setParameters("Set_SpeechCall_UL_Mute=1") }
                }
            }
        }
    }

    private fun restoreRinger() {
        mainHandler.removeCallbacks(reapplySilenceTask)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        resetHalMutes(this)
        runCatching {
            am.isMicrophoneMute = false
            phoneMicMuted = false
            userOverrodeMicMute = false
            runCatching { am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0) }
            prevVoiceCallVol?.let { runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, it, 0) } }
            prevSpeakerOn?.let {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = it
            }
        }
        prevRingerMode?.let { runCatching { am.ringerMode = it } }
        prevRingerMode = null
        prevVoiceCallVol = null
        prevSpeakerOn = null
    }

    override fun onDestroy() {
        restoreRinger()
        instance = null
        super.onDestroy()
    }
}
