package ru.gsmbridge.app

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import ru.gsmbridge.shared.AudioCompatConstants
import ru.gsmbridge.shared.SharedHelpers
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class BridgeInCallService : InCallService() {

    private data class PendingOutgoing(val callId: String, val simSlot: Int, val createdAtMs: Long)

    internal enum class SilenceAction { NONE, RINGER_ONLY, IN_CALL }

    data class SilenceSnapshot(
        val audioMode: Int,
        val micMuted: Boolean,
        val telecomMuted: Boolean,
        val voiceMuted: Boolean,
        val halMuteApplied: Boolean
    )

    companion object {
        private const val PENDING_OUTGOING_TTL_MS = 15_000L
        private const val MAX_CONSECUTIVE_TELECOM_MUTE_REASSERTS = 4
        private const val MAX_CONSECUTIVE_SPEAKER_ROUTE_OVERRIDES = 3
        private val lastCallSilenceSnapshots = ConcurrentHashMap<String, SilenceSnapshot>()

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

        @Suppress("DEPRECATION")
        fun isCallActive(callId: String): Boolean {
            val svc = instance
            if (svc != null) {
                val matched = svc.resolveCall(callId)
                if (matched != null) return matched.state == Call.STATE_ACTIVE
            }
            return currentCallId == callId && currentCall?.state == Call.STATE_ACTIVE
        }

        internal fun resolveSilenceAction(
            routingMode: String,
            callStates: Collection<Int>,
            answeringInProgress: Boolean
        ): SilenceAction {
            if (routingMode == "phone_and_pc" || callStates.isEmpty()) return SilenceAction.NONE
            if (answeringInProgress || callStates.any {
                    it == Call.STATE_DIALING ||
                        it == Call.STATE_CONNECTING ||
                        it == Call.STATE_ACTIVE ||
                        it == Call.STATE_HOLDING
                }
            ) {
                return SilenceAction.IN_CALL
            }
            if (callStates.any { it == Call.STATE_RINGING } && routingMode == "pc_only_silent") {
                return SilenceAction.RINGER_ONLY
            }
            return SilenceAction.NONE
        }

        internal fun shouldApplyHalSpeechMutes(hwDlMuteEnabled: Boolean, audioMode: Int): Boolean =
            hwDlMuteEnabled && audioMode == AudioManager.MODE_IN_CALL

        internal fun resolveUseMtkHalMute(silenceMode: String, hwDlMuteEnabled: Boolean, isMtkHal: Boolean = SharedHelpers.isMediaTekHal()): Boolean =
            when (silenceMode) {
                AudioCompatConstants.SILENCE_MTK_HAL -> true
                AudioCompatConstants.SILENCE_AOSP_ONLY, AudioCompatConstants.SILENCE_NONE -> false
                else -> hwDlMuteEnabled || isMtkHal
            }

        @Suppress("DEPRECATION")
        fun captureSilenceSnapshot(context: Context): SilenceSnapshot {
            val am = context.getSystemService(AUDIO_SERVICE) as? AudioManager
            val svc = instance
            return SilenceSnapshot(
                audioMode = am?.mode ?: 0,
                micMuted = am?.isMicrophoneMute ?: false,
                telecomMuted = svc?.callAudioState?.isMuted ?: phoneMicMuted,
                voiceMuted = am?.let { it.isStreamMute(AudioManager.STREAM_VOICE_CALL) || it.getStreamVolume(AudioManager.STREAM_VOICE_CALL) == 0 } ?: false,
                halMuteApplied = svc?.halDlActiveConfirmedCallId != null
            )
        }

        internal fun recordSilenceSnapshot(callId: String, snap: SilenceSnapshot) {
            if (callId.isBlank()) return
            if (lastCallSilenceSnapshots.size >= 4 && !lastCallSilenceSnapshots.containsKey(callId)) {
                lastCallSilenceSnapshots.keys.firstOrNull()?.let { lastCallSilenceSnapshots.remove(it) }
            }
            lastCallSilenceSnapshots[callId] = snap
        }

        internal fun consumeCachedSilenceSnapshot(callId: String): SilenceSnapshot? =
            lastCallSilenceSnapshots.remove(callId)

        /** Returns the pre-teardown in-call silence snapshot if captured before restoreRinger(), else live state. */
        fun consumeSilenceSnapshot(callId: String, context: Context): SilenceSnapshot =
            consumeCachedSilenceSnapshot(callId) ?: captureSilenceSnapshot(context)

        internal fun applyHalSpeechMutesWith(
            forceRefresh: Boolean,
            muteUplink: Boolean,
            setMicMute: ((Boolean) -> Unit)? = null,
            setter: (String) -> Unit
        ) {
            // MediaTek SpeechDriverOpenDSP caches both mDownlinkMuteOn and mUplinkMuteOn and
            // returns early if it already thinks mute is on (e.g. from a pre-SpeechOn call while
            // SpeechDriverNormal had mApplication == 0xFF and silently dropped the modem IPC).
            // A one-time 0 -> 1 refresh once STATE_ACTIVE + MODE_IN_CALL guarantees modem delivery.
            if (forceRefresh) {
                setter("Set_SpeechCall_DL_Mute=0")
                if (muteUplink) setMicMute?.invoke(false)
            }
            setter("Set_SpeechCall_DL_Mute=1")
            if (muteUplink) {
                setMicMute?.invoke(true)
                setter("Set_SpeechCall_UL_Mute=1")
            }
        }

        internal fun muteStreamSafely(
            isAlreadyMuted: Boolean,
            currentVolume: Int,
            minVolume: Int,
            setVolume: (Int) -> Unit,
            muteStream: () -> Unit
        ) {
            // Never call setStreamVolume(minVolume) on an already-muted stream: when minVolume >= 1
            // (Android 10 STREAM_VOICE_CALL), setStreamVolume unmutes the stream to audible level 1.
            if (isAlreadyMuted) return
            if (currentVolume > minVolume) setVolume(minVolume)
            muteStream()
        }

        internal fun shouldReassertTelecomMute(
            routingMode: String,
            userOverrodeMicMute: Boolean,
            telecomIsMuted: Boolean,
            action: SilenceAction
        ): Boolean = routingMode != "phone_and_pc" &&
            !userOverrodeMicMute &&
            !telecomIsMuted &&
            action == SilenceAction.IN_CALL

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
    @Volatile private var answeringInProgress = false
    @Volatile private var halDlActiveConfirmedCallId: String? = null
    private var consecutiveTelecomMuteReasserts = 0
    private var consecutiveSpeakerRouteOverrides = 0
    private val callIds = ConcurrentHashMap<Call, String>()
    private val pendingSlotsByCall = ConcurrentHashMap<Call, Int>()
    private val mainHandler by lazy { Handler(mainLooper) }
    private var stopDtmfRunnable: Runnable? = null
    private val reapplySilenceTask = Runnable {
        applySilenceForCurrentState()
    }

    @Suppress("DEPRECATION")
    private fun currentCallStates(): List<Int> = callIds.keys.map { it.state }

    @Suppress("DEPRECATION")
    private fun currentActiveCallId(): String? =
        callIds.entries.firstOrNull { it.key.state == Call.STATE_ACTIVE }?.value

    private fun applySilenceForCurrentState(activeCallId: String? = null) {
        when (resolveSilenceAction(config.routingMode, currentCallStates(), answeringInProgress)) {
            SilenceAction.NONE -> Unit
            SilenceAction.RINGER_ONLY -> silenceRingerOnly()
            SilenceAction.IN_CALL -> enforceInCallSilence(activeCallId = activeCallId)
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
            if (state == Call.STATE_ACTIVE) {
                answeringInProgress = false
                consecutiveTelecomMuteReasserts = 0
                consecutiveSpeakerRouteOverrides = 0
            }
            if ((state == Call.STATE_DIALING || state == Call.STATE_CONNECTING || state == Call.STATE_ACTIVE) &&
                config.routingMode != "phone_and_pc"
            ) {
                enforceInCallSilence(activeCallId = if (state == Call.STATE_ACTIVE) cid else null)
                scheduleSilentReapply()
            }
            if (state == Call.STATE_DISCONNECTED) {
                recordSilenceSnapshot(cid, captureSilenceSnapshot(this@BridgeInCallService))
                callIds.remove(call)
                pendingSlotsByCall.remove(call)
                if (halDlActiveConfirmedCallId == cid) halDlActiveConfirmedCallId = null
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
            answeringInProgress = false
            halDlActiveConfirmedCallId = null
            consecutiveTelecomMuteReasserts = 0
            consecutiveSpeakerRouteOverrides = 0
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
                if (!userOverrodeMicMute) phoneMicMuted = true
                if (state == Call.STATE_ACTIVE) {
                    enforceInCallSilence(activeCallId = callId)
                    scheduleSilentReapply()
                } else if (mode == "pc_only_silent") {
                    // Silence only the ringer during STATE_RINGING; never send speech HAL DL/UL
                    // mute before MODE_IN_CALL, or MediaTek SpeechDriverOpenDSP caches the mute
                    // while SpeechDriverNormal drops it before SpeechOn().
                    silenceRingerOnly()
                    scheduleSilentReapply()
                }
            }
            onCallEvent?.invoke("call.incoming", callId, slot, num, "ringing")
        } else {
            if (config.routingMode != "phone_and_pc" && !hasActivePrimary) {
                enforceInCallSilence(activeCallId = if (state == Call.STATE_ACTIVE) callId else null)
                scheduleSilentReapply()
            }
            if (state != Call.STATE_NEW) {
                onCallEvent?.invoke("call.state", callId, slot, num, "dialing")
            }
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState == null || callIds.isEmpty()) return
        val profile = config.serverAudioProfile
        if (profile.silenceMode == AudioCompatConstants.SILENCE_NONE) return
        val action = resolveSilenceAction(config.routingMode, currentCallStates(), answeringInProgress)
        if (audioState.isMuted) {
            consecutiveTelecomMuteReasserts = 0
        } else if (shouldReassertTelecomMute(config.routingMode, userOverrodeMicMute, audioState.isMuted, action) &&
            consecutiveTelecomMuteReasserts < MAX_CONSECUTIVE_TELECOM_MUTE_REASSERTS
        ) {
            consecutiveTelecomMuteReasserts++
            // Telecom (e.g. MtkTelecom CallAudioManager.onIncomingCallAnswered) resets mute to
            // false during answer(). Immediately re-assert mute through both Telecom and AudioManager.
            runCatching { setMuted(true) }
            runCatching {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.isMicrophoneMute = true
                phoneMicMuted = true
                val useMtkHal = resolveUseMtkHalMute(profile.silenceMode, config.hwDlMuteEnabled)
                if (shouldApplyHalSpeechMutes(useMtkHal, am.mode)) {
                    enforceInCallSilence()
                }
            }
        }
        if (audioState.route == CallAudioState.ROUTE_SPEAKER) {
            if (action == SilenceAction.IN_CALL &&
                consecutiveSpeakerRouteOverrides < MAX_CONSECUTIVE_SPEAKER_ROUTE_OVERRIDES
            ) {
                consecutiveSpeakerRouteOverrides++
                @Suppress("DEPRECATION")
                runCatching { setAudioRoute(CallAudioState.ROUTE_EARPIECE) }
            }
        } else {
            consecutiveSpeakerRouteOverrides = 0
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callback)
        pendingSlotsByCall.remove(call)
        val removedCid = callIds.remove(call)
        if (removedCid != null) {
            if (!lastCallSilenceSnapshots.containsKey(removedCid)) {
                recordSilenceSnapshot(removedCid, captureSilenceSnapshot(this))
            }
            if (halDlActiveConfirmedCallId == removedCid) halDlActiveConfirmedCallId = null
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
            answeringInProgress = true
            consecutiveTelecomMuteReasserts = 0
            if (config.routingMode == "pc_only_silent") silenceRingerOnly()
            enforceInCallSilence()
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
                @Suppress("DEPRECATION")
                val activeCid = if (!isRinging && nextCall.state == Call.STATE_ACTIVE) nextCid else null
                applySilenceForCurrentState(activeCallId = activeCid)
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
        runCatching { setMuted(muted) }
        runCatching {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.isMicrophoneMute = muted
            val useMtkHal = resolveUseMtkHalMute(config.serverAudioProfile.silenceMode, config.hwDlMuteEnabled)
            if (!muted || shouldApplyHalSpeechMutes(useMtkHal, am.mode)) {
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

    /** Silences only the ringtone during STATE_RINGING without touching speech-call HAL mutes. */
    private fun silenceRingerOnly() {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        runCatching {
            (getSystemService(TELECOM_SERVICE) as TelecomManager).silenceRinger()
        }
        runCatching {
            if (prevRingVol == null) prevRingVol = am.getStreamVolume(AudioManager.STREAM_RING)
            val minRing = runCatching { am.getStreamMinVolume(AudioManager.STREAM_RING) }.getOrDefault(0)
            muteStreamSafely(
                isAlreadyMuted = am.isStreamMute(AudioManager.STREAM_RING),
                currentVolume = am.getStreamVolume(AudioManager.STREAM_RING),
                minVolume = minRing,
                setVolume = { v -> runCatching { am.setStreamVolume(AudioManager.STREAM_RING, v, 0) } },
                muteStream = { runCatching { am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0) } }
            )
        }
        runCatching {
            val currentMode = am.ringerMode
            am.ringerMode = AudioManager.RINGER_MODE_SILENT
            if (prevRingerMode == null) prevRingerMode = currentMode
        }
    }

    /** Silences the server phone speaker/earpiece and physical mic during a live call. */
    private fun enforceInCallSilence(activeCallId: String? = null) {
        val profile = config.serverAudioProfile
        if (profile.silenceMode == AudioCompatConstants.SILENCE_NONE) return
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        runCatching {
            if (prevSpeakerOn == null) {
                @Suppress("DEPRECATION")
                prevSpeakerOn = am.isSpeakerphoneOn
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            @Suppress("DEPRECATION")
            if (callAudioState?.route == CallAudioState.ROUTE_SPEAKER) {
                runCatching { setAudioRoute(CallAudioState.ROUTE_EARPIECE) }
            }
            if (prevVoiceCallVol == null) prevVoiceCallVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            val minVol = runCatching { am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(0)
            muteStreamSafely(
                isAlreadyMuted = am.isStreamMute(AudioManager.STREAM_VOICE_CALL),
                currentVolume = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL),
                minVolume = minVol,
                setVolume = { v -> runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, v, 0) } },
                muteStream = { runCatching { am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_MUTE, 0) } }
            )
            val useMtkHal = resolveUseMtkHalMute(profile.silenceMode, config.hwDlMuteEnabled)
            if (shouldApplyHalSpeechMutes(useMtkHal, am.mode)) {
                val resolvedActiveId = activeCallId ?: currentActiveCallId()
                val needsActiveRefresh = resolvedActiveId != null && halDlActiveConfirmedCallId != resolvedActiveId
                applyHalSpeechMutesWith(
                    forceRefresh = needsActiveRefresh,
                    muteUplink = !userOverrodeMicMute,
                    setMicMute = { muted -> am.isMicrophoneMute = muted }
                ) { param ->
                    runCatching { am.setParameters(param) }
                }
                if (needsActiveRefresh) {
                    halDlActiveConfirmedCallId = resolvedActiveId
                }
            }
            if (!userOverrodeMicMute) {
                runCatching { setMuted(true) }
                am.isMicrophoneMute = true
                phoneMicMuted = true
            }
            (activeCallId ?: currentActiveCallId())?.let { cid ->
                recordSilenceSnapshot(cid, captureSilenceSnapshot(this))
            }
        }
    }

    private fun restoreRinger() {
        mainHandler.removeCallbacks(reapplySilenceTask)
        stopDtmfRunnable?.let { mainHandler.removeCallbacks(it) }
        stopDtmfRunnable = null
        answeringInProgress = false
        halDlActiveConfirmedCallId = null
        consecutiveTelecomMuteReasserts = 0
        consecutiveSpeakerRouteOverrides = 0
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        resetHalMutes(this)
        runCatching {
            runCatching { setMuted(false) }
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
