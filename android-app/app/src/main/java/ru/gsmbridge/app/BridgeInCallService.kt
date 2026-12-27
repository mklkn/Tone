package ru.gsmbridge.app

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class BridgeInCallService : InCallService() {

    private data class PendingOutgoing(val callId: String, val simSlot: Int, val createdAtMs: Long)

    companion object {
        private const val PENDING_OUTGOING_TTL_MS = 15_000L

        @Volatile var instance: BridgeInCallService? = null
        @Volatile var currentCall: Call? = null
        @Volatile var currentCallId: String? = null
        private val pendingOutgoing = AtomicReference<PendingOutgoing?>(null)
        @Volatile var phoneMicMuted: Boolean = false
        var onCallEvent: ((event: String, callId: String, simSlot: Int, number: String, state: String) -> Unit)? = null

        fun setPendingOutgoingCall(callId: String, simSlot: Int) {
            pendingOutgoing.set(PendingOutgoing(callId, simSlot, SystemClock.elapsedRealtime()))
        }

        fun clearPendingOutgoingCallId() {
            pendingOutgoing.set(null)
        }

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
    private var prevRingVol: Int? = null
    private var prevSpeakerOn: Boolean? = null
    @Volatile private var userOverrodeMicMute = false
    private val callIds = ConcurrentHashMap<Call, String>()
    private val pendingSlotsByCall = ConcurrentHashMap<Call, Int>()
    private val mainHandler by lazy { Handler(mainLooper) }
    private var stopDtmfRunnable: Runnable? = null
    private val reapplySilenceTask = Runnable {
        if (callIds.isNotEmpty() && config.routingMode != "phone_and_pc") {
            @Suppress("DEPRECATION")
            val hasRinging = callIds.keys.any { it.state == Call.STATE_RINGING }
            val silenceRinger = hasRinging && config.routingMode == "pc_only_silent"
            enforceSilentBridgeAudio(silenceRinger = silenceRinger)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainLooper) block() else mainHandler.post(block)
    }

    private fun resolveCall(callId: String?): Call? {
        if (!callId.isNullOrBlank()) {
            return callIds.entries.firstOrNull { it.value == callId }?.key
        }
        return currentCall?.takeIf { callIds.containsKey(it) }
    }

    private fun handleSelectPhoneAccount(call: Call, explicitSlot: Int? = null) {
        val slot = explicitSlot ?: pendingSlotsByCall[call] ?: (pendingOutgoing.get()?.simSlot ?: -1)
        val handle = if (slot >= 0) dualSim.getPhoneAccountHandleForSlot(slot) else null
        if (handle != null) {
            call.phoneAccountSelected(handle, false)
        } else {
            call.disconnect()
        }
    }

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            if (state == Call.STATE_SELECT_PHONE_ACCOUNT) {
                handleSelectPhoneAccount(call)
                return
            }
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
            if ((state == Call.STATE_DIALING || state == Call.STATE_ACTIVE) && config.routingMode != "phone_and_pc") {
                enforceSilentBridgeAudio(silenceRinger = false)
                scheduleSilentReapply()
            }
            if (state == Call.STATE_DISCONNECTED) {
                callIds.remove(call)
                pendingSlotsByCall.remove(call)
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
        val state = call.state
        val isIncoming = call.details.callDirection == Call.Details.DIRECTION_INCOMING || state == Call.STATE_RINGING
        val hasActivePrimary = currentCall?.takeIf { callIds.containsKey(it) } != null && currentCall != call
        var matchedSlot = -1
        val pending = if (!isIncoming) pendingOutgoing.getAndSet(null) else null
        val freshPending = pending?.takeIf {
            it.createdAtMs <= 0L || (SystemClock.elapsedRealtime() - it.createdAtMs) <= PENDING_OUTGOING_TTL_MS
        }
        val callId = if (freshPending != null) {
            matchedSlot = freshPending.simSlot
            freshPending.callId
        } else {
            UUID.randomUUID().toString()
        }
        callIds[call] = callId
        if (matchedSlot >= 0) pendingSlotsByCall[call] = matchedSlot
        call.registerCallback(callback)

        // Keep existing active call as primary; do not let call-waiting hijack it
        if (!hasActivePrimary) {
            currentCall = call
            currentCallId = callId
            userOverrodeMicMute = false
        }

        if (state == Call.STATE_SELECT_PHONE_ACCOUNT) {
            handleSelectPhoneAccount(call, matchedSlot.takeIf { it >= 0 })
            return
        }

        val slot = dualSim.resolveSlotFromHandle(call.details.accountHandle)
        val num = call.details.handle?.schemeSpecificPart ?: ""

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
                if (mode == "pc_only_silent") scheduleSilentReapply()
            }
            onCallEvent?.invoke("call.incoming", callId, slot, num, "ringing")
        } else {
            if (config.routingMode != "phone_and_pc" && !hasActivePrimary) {
                enforceSilentBridgeAudio(silenceRinger = false)
            }
            if (state != Call.STATE_NEW) {
                onCallEvent?.invoke("call.state", callId, slot, num, "dialing")
            }
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callback)
        pendingSlotsByCall.remove(call)
        val removedCid = callIds.remove(call)
        if (removedCid != null) {
            val slot = dualSim.resolveSlotFromHandle(call.details.accountHandle)
            val num = call.details.handle?.schemeSpecificPart ?: ""
            onCallEvent?.invoke("call.state", removedCid, slot, num, "ended")
        }
        if (currentCall == call) {
            promoteNextCallOrClear()
        }
        if (callIds.isEmpty()) restoreRinger()
    }

    fun answerCurrent(callId: String? = null) = runOnMain {
        val call = resolveCall(callId) ?: return@runOnMain
        if (!callIds.containsKey(call)) return@runOnMain
        if (config.routingMode != "phone_and_pc") {
            enforceSilentBridgeAudio(silenceRinger = false)
            scheduleSilentReapply()
        } else {
            restoreRinger()
        }
        call.answer(VideoProfile.STATE_AUDIO_ONLY)
    }

    fun rejectCurrent(callId: String? = null) = runOnMain {
        val call = resolveCall(callId) ?: return@runOnMain
        call.reject(false, null)
    }

    fun hangupCurrent(callId: String? = null) = runOnMain {
        val call = resolveCall(callId) ?: return@runOnMain
        call.disconnect()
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
        if (next != null) {
            val nextCall = next.key
            val nextCid = next.value
            @Suppress("DEPRECATION")
            val isRinging = nextCall.state == Call.STATE_RINGING
            if (config.routingMode != "phone_and_pc") {
                enforceSilentBridgeAudio(silenceRinger = isRinging && config.routingMode == "pc_only_silent")
                scheduleSilentReapply()
            }
            if (isRinging) {
                val slot = dualSim.resolveSlotFromHandle(nextCall.details.accountHandle)
                val num = nextCall.details.handle?.schemeSpecificPart ?: ""
                onCallEvent?.invoke("call.incoming", nextCid, slot, num, "ringing")
            }
        }
    }

    fun setHold(held: Boolean, callId: String? = null) = runOnMain {
        val call = resolveCall(callId) ?: return@runOnMain
        if (!call.details.can(Call.Details.CAPABILITY_HOLD)) return@runOnMain
        if (held) call.hold() else call.unhold()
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

    fun sendDtmf(digit: Char) = runOnMain {
        val c = currentCall?.takeIf { callIds.containsKey(it) } ?: return@runOnMain
        stopDtmfRunnable?.let { mainHandler.removeCallbacks(it) }
        runCatching { c.stopDtmfTone() }
        runCatching { c.playDtmfTone(digit) }
        val stopTask = Runnable {
            stopDtmfRunnable = null
            runCatching { c.stopDtmfTone() }
        }
        stopDtmfRunnable = stopTask
        mainHandler.postDelayed(stopTask, 180L)
    }

    /** Silences the server phone speaker/earpiece and physical mic so nobody nearby hears or is heard. */
    private fun enforceSilentBridgeAudio(silenceRinger: Boolean) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (silenceRinger) {
            runCatching {
                (getSystemService(TELECOM_SERVICE) as TelecomManager).silenceRinger()
            }
            runCatching {
                if (prevRingVol == null) prevRingVol = am.getStreamVolume(AudioManager.STREAM_RING)
                val minRing = runCatching { am.getStreamMinVolume(AudioManager.STREAM_RING) }.getOrDefault(0)
                runCatching { am.setStreamVolume(AudioManager.STREAM_RING, minRing, 0) }
                runCatching { am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0) }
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
        stopDtmfRunnable?.let { mainHandler.removeCallbacks(it) }
        stopDtmfRunnable = null
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        resetHalMutes(this)
        runCatching {
            am.isMicrophoneMute = false
            phoneMicMuted = false
            userOverrodeMicMute = false
            prevVoiceCallVol?.let {
                runCatching { am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0) }
                runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, it, 0) }
            }
            prevRingVol?.let {
                runCatching { am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0) }
                runCatching { am.setStreamVolume(AudioManager.STREAM_RING, it, 0) }
            }
            prevSpeakerOn?.let {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = it
            }
        }
        prevRingerMode?.let { runCatching { am.ringerMode = it } }
        prevRingerMode = null
        prevVoiceCallVol = null
        prevRingVol = null
        prevSpeakerOn = null
    }

    override fun onDestroy() {
        restoreRinger()
        callIds.clear()
        pendingSlotsByCall.clear()
        currentCall = null
        currentCallId = null
        clearPendingOutgoingCallId()
        instance = null
        super.onDestroy()
    }
}
