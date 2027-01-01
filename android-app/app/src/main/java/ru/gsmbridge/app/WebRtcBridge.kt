package ru.gsmbridge.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack as RtcAudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import ru.gsmbridge.shared.AudioCompatConstants
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ServerAudioProfile
import ru.gsmbridge.shared.SharedHelpers
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.log10

/**
 * Adaptive libwebrtc bridge wired to privileged telephony audio ports using [ServerAudioProfile]:
 *   RX: AudioRecord (VOICE_DOWNLINK / VOICE_CALL / VOICE_COMMUNICATION, 16/48 kHz mono)
 *   TX: AudioTrack (MEDIA / SIGNALLING / VOICE_COMM, 48/16 kHz stereo/mono) routed to TYPE_TELEPHONY
 */
class WebRtcBridge(
    private val context: Context,
    private val sendSignal: (type: String, payload: JSONObject) -> Unit,
    private val onLog: (String) -> Unit,
    private val onIceConnected: ((callId: String) -> Unit)? = null,
    private val onAsyncClose: (() -> Unit) -> Unit = { it() },
    private val profileProvider: () -> ServerAudioProfile = { ServerAudioProfile() },
    private val onCallReport: ((CallAudioReport) -> Unit)? = null,
    private val routingModeProvider: () -> String = { BridgeConfig(context).routingMode }
) {
    private val lifecycleLock = Any()
    private val routingLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    @Volatile private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localTrack: RtcAudioTrack? = null
    private var routedTrackRef: AudioTrack? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private val iceLock = Any()
    private val pendingIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteDescSet = false
    @Volatile private var iceReadyNotifiedForCallId: String? = null
    @Volatile private var clientMuted = false
    @Volatile private var telephonyRouted = false
    @Volatile private var rxRecordFailed = false
    // Guarded by lifecycleLock. Holds client TX playout until the GSM call is ACTIVE
    // so Android's PlaybackActivityMonitor cannot permanently call-mute the pre-call AudioTrack.
    private var waitingForAnswer: String? = null
    private var activePollRunnable: Runnable? = null
    private var activePollAttempts: Int = 0
    private var activeFactoryProfileKey: String? = null
    @Volatile private var activeProfile: ServerAudioProfile = ServerAudioProfile()
    @Volatile private var activeCallDirection: String = "unknown"
    @Volatile private var callStartedMonoMs: Long = 0L
    @Volatile private var rxInitError: String = ""
    @Volatile private var txInitError: String = ""
    @Volatile private var txRoutedType: Int = -1
    @Volatile private var txPreferredTelephonySet: Boolean = false
    @Volatile private var txOutputDeviceAvailable: Boolean = true
    @Volatile private var txFreshTrackUsed: Boolean = false
    @Volatile private var txCallMuted: Boolean = false
    @Volatile private var txTrackGainInf: Boolean = false
    @Volatile private var txMediaVolumeZero: Boolean = false
    @Volatile private var activeTxSessionId: Int = -1
    private var prevMediaVolume: Int? = null
    private var prevMediaMuted: Boolean = false
    @Volatile private var liveTxDiagCheckedForCall: String? = null
    @Volatile private var forceLiveDiagNextCall: Boolean = false
    private val rxActiveMsCounter = AtomicLong(0L)
    private val rxSilentMsCounter = AtomicLong(0L)
    private val rxPeakSample = AtomicInteger(0)
    @Volatile var activeCallId: String? = null
        private set

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
    }

    private fun syncPlayoutMute() {
        runCatching { adm?.setSpeakerMute(clientMuted || !telephonyRouted) }
    }

    /**
     * When TX uses USAGE_MEDIA routed exclusively to TYPE_TELEPHONY, Android scales the track by STREAM_MUSIC.
     * Temporarily raises a muted/zero STREAM_MUSIC while routed to TELEPHONY_TX and restores it on call end.
     */
    private fun ensureTelephonyMediaVolume() {
        if (!telephonyRouted || activeProfile.txUsage != AudioCompatConstants.TX_USAGE_MEDIA) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (muted || vol <= 0) {
                if (prevMediaVolume == null) {
                    prevMediaVolume = vol
                    prevMediaMuted = muted
                }
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val targetVol = maxOf(1, (maxVol * 8) / 10)
                if (muted) {
                    runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) }
                }
                runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
                val afterVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val afterMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
                if (afterMuted || afterVol <= 0) {
                    txMediaVolumeZero = true
                    onLog("WebRTC TX warning: STREAM_MUSIC stayed muted/0 during TELEPHONY_TX call")
                } else {
                    onLog("WebRTC TX: temporarily raised STREAM_MUSIC $vol->$afterVol for TELEPHONY_TX")
                }
            }
        }
    }

    private fun restoreMediaVolumeIfAdjusted() {
        val savedVol = prevMediaVolume ?: return
        val wasMuted = prevMediaMuted
        prevMediaVolume = null
        prevMediaMuted = false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVol, 0)
            if (wasMuted) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        }
    }

    private fun detachRoutingListener() {
        synchronized(routingLock) {
            val track = routedTrackRef
            val listener = routingListener
            routedTrackRef = null
            routingListener = null
            if (track != null && listener != null) {
                runCatching { track.removeOnRoutingChangedListener(listener) }
            }
        }
    }

    /** Updates the active profile; recycles the cached ADM/factory immediately if no call is running. */
    fun applyAudioProfile(profile: ServerAudioProfile, probeLiveDiagOnNextCall: Boolean = true) {
        synchronized(lifecycleLock) {
            val norm = profile.normalized()
            activeProfile = norm
            if (probeLiveDiagOnNextCall) forceLiveDiagNextCall = true
            if (pc == null && shouldRecycleFactory(factory != null, activeFactoryProfileKey, norm.profileKey())) {
                disposeFactoryLocked()
                onLog("WebRTC audio profile updated (${norm.shortSummary()})")
            }
        }
    }

    private fun onRxSamplesReady(samples: JavaAudioDeviceModule.AudioSamples) {
        if (activeCallId == null) return
        val data = samples.data ?: return
        val len = data.size and 0x7FFFFFFE
        if (len < 2) return
        var framePeak = 0
        var i = 0
        while (i < len) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val mag = abs(sample)
            if (mag > framePeak) framePeak = mag
            i += 2
        }
        val sr = samples.sampleRate.coerceAtLeast(8_000)
        val ch = samples.channelCount.coerceAtLeast(1)
        val frameMs = ((len / 2L) * 1000L / (sr.toLong() * ch.toLong())).coerceIn(1L, 100L)
        if (framePeak >= 40) rxActiveMsCounter.addAndGet(frameMs) else rxSilentMsCounter.addAndGet(frameMs)
        var prev = rxPeakSample.get()
        while (framePeak > prev && !rxPeakSample.compareAndSet(prev, framePeak)) {
            prev = rxPeakSample.get()
        }
    }

    private fun scheduleLiveTxDiagIfNeeded(callId: String, anomalyDetected: Boolean) {
        if (liveTxDiagCheckedForCall == callId) return
        if (!anomalyDetected && !forceLiveDiagNextCall) return
        liveTxDiagCheckedForCall = callId
        forceLiveDiagNextCall = false
        mainHandler.postDelayed({
            if (activeCallId != callId) return@postDelayed
            Thread({
                if (activeCallId != callId) return@Thread
                val (muted, gainInf) = runCatching {
                    AudioCompatProber.captureLiveTxDiagnostics(context, activeSessionId = activeTxSessionId)
                }.getOrDefault(false to false)
                if (activeCallId == callId) {
                    if (muted) txCallMuted = true
                    if (gainInf) txTrackGainInf = true
                    if (muted || gainInf) {
                        onLog("WebRTC TX live diag: callMuted=$muted gainInf=$gainInf session=$activeTxSessionId")
                    }
                }
            }, "tone-tx-live-diag").start()
        }, 2_200L)
    }

    private fun resetCallTelemetryLocked(profile: ServerAudioProfile, direction: String) {
        activeProfile = profile
        activeCallDirection = direction
        callStartedMonoMs = SharedHelpers.monoMs()
        rxInitError = ""
        txInitError = ""
        txRoutedType = -1
        txPreferredTelephonySet = false
        txOutputDeviceAvailable = true
        txFreshTrackUsed = false
        txCallMuted = false
        txTrackGainInf = false
        txMediaVolumeZero = false
        activeTxSessionId = -1
        liveTxDiagCheckedForCall = null
        rxActiveMsCounter.set(0L)
        rxSilentMsCounter.set(0L)
        rxPeakSample.set(0)
    }

    private fun ensureFactory() {
        val profile = profileProvider().normalized()
        activeProfile = profile
        if (shouldRecycleFactory(factory != null, activeFactoryProfileKey, profile.profileKey())) {
            disposeFactoryLocked()
        }
        if (factory != null) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        var createdAdm: JavaAudioDeviceModule? = null
        createdAdm = JavaAudioDeviceModule.builder(context)
            .setInputSampleRate(profile.rxSampleRate)
            .setOutputSampleRate(profile.txSampleRate)
            .setAudioSource(resolveAudioSource(profile.rxSource))
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setUseStereoInput(false)
            .setUseStereoOutput(profile.txStereo)
            .setAudioAttributes(buildTxAudioAttributes(profile.txUsage))
            .setSamplesReadyCallback { samples -> onRxSamplesReady(samples) }
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() {
                    val curCid = activeCallId
                    if (!activeProfile.routeToTelephony) {
                        telephonyRouted = true
                        syncPlayoutMute()
                        BridgeInCallService.instance?.reapplySilentAudioIfActive()
                        onLog("WebRTC TX started on default output (routeToTelephony=false)")
                        if (curCid != null) scheduleLiveTxDiagIfNeeded(curCid, anomalyDetected = false)
                        return
                    }
                    val telephonyOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
                    if (telephonyOut == null) {
                        txOutputDeviceAvailable = false
                        telephonyRouted = false
                        syncPlayoutMute()
                        onLog("WebRTC TX: waiting for TELEPHONY_TX")
                        if (curCid != null) scheduleLiveTxDiagIfNeeded(curCid, anomalyDetected = true)
                        return
                    }
                    txOutputDeviceAvailable = true
                    val ok = routeWebRtcTrackToTelephony(createdAdm, telephonyOut)
                    BridgeInCallService.instance?.reapplySilentAudioIfActive()
                    onLog("WebRTC TX routed to TELEPHONY_TX: $ok")
                    val needsDiag = !ok || (activeProfile.afterAnswerFreshTrack && !txFreshTrackUsed)
                    if (curCid != null) scheduleLiveTxDiagIfNeeded(curCid, anomalyDetected = needsDiag)
                }

                override fun onWebRtcAudioTrackStop() {
                    detachRoutingListener()
                    activeTxSessionId = -1
                    telephonyRouted = false
                    syncPlayoutMute()
                    onLog("WebRTC TX stopped")
                }
            })
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(err: String?) {
                    rxRecordFailed = true
                    if (rxInitError.isBlank()) rxInitError = err ?: "init_error"
                    onLog("RTC RX init err: $err")
                }
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, err: String?) {
                    rxRecordFailed = true
                    if (rxInitError.isBlank()) rxInitError = "${code?.name.orEmpty()} ${err.orEmpty()}".trim()
                    onLog("RTC RX start err: $code $err")
                }
                override fun onWebRtcAudioRecordError(err: String?) {
                    rxRecordFailed = true
                    if (rxInitError.isBlank()) rxInitError = err ?: "record_error"
                    onLog("RTC RX err: $err")
                }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(err: String?) {
                    if (txInitError.isBlank()) txInitError = err ?: "init_error"
                    onLog("RTC TX init err: $err")
                }
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode?, err: String?) {
                    if (txInitError.isBlank()) txInitError = "${code?.name.orEmpty()} ${err.orEmpty()}".trim()
                    onLog("RTC TX start err: $code $err")
                }
                override fun onWebRtcAudioTrackError(err: String?) {
                    if (txInitError.isBlank()) txInitError = err ?: "track_error"
                    onLog("RTC TX err: $err")
                }
            })
            .createAudioDeviceModule()

        adm = createdAdm
        activeFactoryProfileKey = profile.profileKey()
        syncPlayoutMute()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(createdAdm)
            .createPeerConnectionFactory()
        onLog("WebRTC factory created (${profile.shortSummary()})")
    }

    private fun routeWebRtcTrackToTelephony(
        module: JavaAudioDeviceModule?,
        telephonyOut: AudioDeviceInfo?
    ): Boolean {
        if (telephonyOut == null) {
            telephonyRouted = false
            syncPlayoutMute()
            return false
        }
        val output = module?.audioOutput ?: run {
            telephonyRouted = false
            syncPlayoutMute()
            return false
        }
        return try {
            val field = output.javaClass.getDeclaredField("audioTrack")
            field.isAccessible = true
            val track = field.get(output) as? AudioTrack ?: run {
                telephonyRouted = false
                syncPlayoutMute()
                return false
            }
            activeTxSessionId = runCatching { track.audioSessionId }.getOrDefault(-1)
            attachRoutingListener(track)
            val setOk = track.setPreferredDevice(telephonyOut)
            val routedType = track.routedDevice?.type
            txPreferredTelephonySet = setOk
            if (routedType != null) txRoutedType = routedType
            val isTelephony = setOk && routedType == AudioDeviceInfo.TYPE_TELEPHONY
            telephonyRouted = isTelephony
            syncPlayoutMute()
            if (isTelephony) ensureTelephonyMediaVolume()
            onLog("WebRTC AudioTrack setPreferredDevice=$setOk routedType=$routedType")
            if (setOk && !isTelephony) {
                val recheckDelays = longArrayOf(150L, 450L)
                for (delayMs in recheckDelays) {
                    mainHandler.postDelayed({
                        val curTrack = synchronized(routingLock) { routedTrackRef }
                        if (curTrack === track) {
                            val delayedType = curTrack.routedDevice?.type
                            if (delayedType != null) txRoutedType = delayedType
                            val nowTelephony = delayedType == AudioDeviceInfo.TYPE_TELEPHONY
                            if (telephonyRouted != nowTelephony) {
                                telephonyRouted = nowTelephony
                                syncPlayoutMute()
                                if (nowTelephony) ensureTelephonyMediaVolume()
                                onLog("WebRTC TX routing recheck: routedType=$delayedType telephony=$nowTelephony")
                            }
                        }
                    }, delayMs)
                }
            }
            isTelephony
        } catch (e: Exception) {
            telephonyRouted = false
            syncPlayoutMute()
            onLog("WebRTC route reflection err: ${e.message}")
            false
        }
    }

    private fun attachRoutingListener(track: AudioTrack) {
        synchronized(routingLock) {
            if (routedTrackRef === track && routingListener != null) return
            val oldTrack = routedTrackRef
            val oldListener = routingListener
            if (oldTrack != null && oldListener != null) {
                runCatching { oldTrack.removeOnRoutingChangedListener(oldListener) }
            }
            val listener = AudioRouting.OnRoutingChangedListener { router ->
                val routedType = router.routedDevice?.type
                if (routedType != null) txRoutedType = routedType
                val isTelephony = routedType == AudioDeviceInfo.TYPE_TELEPHONY
                if (telephonyRouted != isTelephony) {
                    telephonyRouted = isTelephony
                    syncPlayoutMute()
                    if (isTelephony) ensureTelephonyMediaVolume()
                    onLog("WebRTC TX routing changed: routedType=$routedType telephony=$isTelephony")
                }
            }
            routedTrackRef = track
            routingListener = listener
            runCatching { track.addOnRoutingChangedListener(listener, mainHandler) }
        }
    }

    fun hasActivePeerFor(callId: String): Boolean = synchronized(this) { activeCallId == callId && pc != null }

    /** Applies an in-call ICE restart offer on the existing PeerConnection without interrupting Telephony audio. */
    fun handleIceRestartOffer(
        callId: String,
        sdp: String,
        iceServers: List<PeerConnection.IceServer>? = null
    ) {
        synchronized(lifecycleLock) {
            val conn = synchronized(this) { if (activeCallId == callId) pc else null } ?: return
            onLog("WebRTC ICE restart offer received ($callId)")
            if (!iceServers.isNullOrEmpty()) {
                val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    enableIceGatheringOnAnyAddressPorts = true
                }
                runCatching { conn.setConfiguration(cfg) }
                    .onFailure { onLog("WebRTC ICE restart setConfiguration err: ${it.message}") }
            }
            conn.setRemoteDescription(simpleSdpObserver("setRemoteIceRestart") {
                synchronized(this@WebRtcBridge) {
                    if (pc !== conn) return@simpleSdpObserver
                    flushPendingIce(conn)
                    conn.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) return
                            synchronized(this@WebRtcBridge) {
                                if (pc !== conn) return
                                val patched = SessionDescription(desc.type, preferOpusFec(desc.description))
                                conn.setLocalDescription(simpleSdpObserver("setLocalIceRestart") {
                                    val stillCurrent = synchronized(this@WebRtcBridge) { pc === conn }
                                    if (!stillCurrent) return@simpleSdpObserver
                                    sendSignal("webrtc.answer", JSONObject().apply {
                                        put("call_id", callId)
                                        put("sdp", patched.description)
                                    })
                                }, patched)
                            }
                        }
                        override fun onSetSuccess() {}
                        override fun onCreateFailure(e: String?) = onLog("WebRTC ICE restart answer fail: $e")
                        override fun onSetFailure(e: String?) = onLog("WebRTC ICE restart set fail: $e")
                    }, MediaConstraints())
                }
            }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        }
    }

    private fun cancelActivePollLocked() {
        activePollRunnable?.let { mainHandler.removeCallbacks(it) }
        activePollRunnable = null
        activePollAttempts = 0
    }

    private fun scheduleActivePollLocked(conn: PeerConnection) {
        cancelActivePollLocked()
        val poll = object : Runnable {
            override fun run() {
                onAsyncClose {
                    synchronized(lifecycleLock) {
                        if (pc !== conn || activePollRunnable !== this || waitingForAnswer == null) return@synchronized
                        if (startIfAnsweredLocked(conn)) return@synchronized
                        if (++activePollAttempts < MAX_ACTIVE_POLL_ATTEMPTS) {
                            mainHandler.postDelayed(this, ACTIVE_POLL_INTERVAL_MS)
                        } else {
                            activePollRunnable = null
                        }
                    }
                }
            }
        }
        activePollRunnable = poll
        mainHandler.postDelayed(poll, ACTIVE_POLL_INTERVAL_MS)
    }

    private fun startIfAnsweredLocked(conn: PeerConnection): Boolean {
        val expected = waitingForAnswer ?: return false
        if (pc !== conn || activeCallId != expected || !BridgeInCallService.isCallActive(expected)) {
            return false
        }
        val output = adm?.audioOutput ?: return false
        AfterAnswerTrack.arm(output, onLog = onLog, onReplaced = { txFreshTrackUsed = true })
        val started = runCatching { conn.setAudioPlayout(true) }
            .onSuccess {
                waitingForAnswer = null
                cancelActivePollLocked()
                onLog("WebRTC TX playout started after call active ($expected)")
            }
            .onFailure {
                AfterAnswerTrack.cancel(output)
                onLog("WebRTC TX after-answer start err: ${it.javaClass.simpleName}: ${it.message}")
            }
            .isSuccess
        return started
    }

    /** Re-binds the live WebRTC TX track to TYPE_TELEPHONY once GSM enters DIALING/ACTIVE after pre-connect. */
    fun rebindTelephonyAudio() {
        synchronized(lifecycleLock) {
            val curPc = pc ?: return
            val module = adm ?: return
            // If VOICE_DOWNLINK init/start failed earlier (e.g. during STATE_CONNECTING before modem opened),
            // cycle recording false -> true so libwebrtc actually re-opens AudioRecord instead of no-oping.
            if (rxRecordFailed) {
                rxRecordFailed = false
                runCatching { curPc.setAudioRecording(false) }
            }
            runCatching { curPc.setAudioRecording(true) }
            if (waitingForAnswer != null) {
                // No playing TX track to rebind yet; startPlayout -> onWebRtcAudioTrackStart
                // will create a fresh AudioTrack and bind it to TYPE_TELEPHONY once ACTIVE.
                startIfAnsweredLocked(curPc)
                return
            }
            if (!activeProfile.routeToTelephony) {
                telephonyRouted = true
                syncPlayoutMute()
                BridgeInCallService.instance?.reapplySilentAudioIfActive()
                return
            }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val telephonyOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            if (telephonyOut == null) txOutputDeviceAvailable = false
            val ok = routeWebRtcTrackToTelephony(module, telephonyOut)
            if (ok) {
                BridgeInCallService.instance?.reapplySilentAudioIfActive()
                onLog("WebRTC TX rebound to TELEPHONY_TX")
            }
        }
    }

    fun handleOffer(
        callId: String,
        sdp: String,
        iceServers: List<PeerConnection.IceServer>,
        preConnect: Boolean = false,
        direction: String = "unknown"
    ) {
        synchronized(lifecycleLock) {
            closeLocked()
            val profile = profileProvider().normalized()
            resetCallTelemetryLocked(profile, direction)
            synchronized(this) {
                activeCallId = callId
                iceReadyNotifiedForCallId = null
            }
            clientMuted = false
            telephonyRouted = !profile.routeToTelephony
            ensureFactory()
            syncPlayoutMute()

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                enableIceGatheringOnAnyAddressPorts = true
            }

            val createdConnRef = AtomicReference<PeerConnection?>(null)
            val conn = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    val createdConn = createdConnRef.get()
                    val isCurrent = synchronized(this@WebRtcBridge) {
                        activeCallId == callId && (createdConn == null || pc === createdConn)
                    }
                    if (!isCurrent) return
                    onLog("WebRTC ICE: $s")
                    if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                        val notify = synchronized(this@WebRtcBridge) {
                            if (activeCallId == callId && (createdConn == null || pc === createdConn) && iceReadyNotifiedForCallId != callId) {
                                iceReadyNotifiedForCallId = callId
                                true
                            } else false
                        }
                        if (notify) onIceConnected?.invoke(callId)
                    }
                }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(c: IceCandidate?) {
                    val createdConn = createdConnRef.get()
                    if (c == null || activeCallId != callId || (createdConn != null && pc !== createdConn)) return
                    onLog("WebRTC ICE cand: ${SharedHelpers.summarizeIceCandidate(c.sdp)}")
                    sendSignal("webrtc.ice", JSONObject().apply {
                        put("call_id", callId)
                        put("candidate", c.sdp)
                        put("sdp_mid", c.sdpMid)
                        put("sdp_m_line_index", c.sdpMLineIndex)
                    })
                }
                override fun onIceCandidatesRemoved(arr: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
                override fun onTrack(t: RtpTransceiver?) {
                    if (t?.receiver?.track()?.kind() == MediaStreamTrack.AUDIO_TRACK_KIND) {
                        onLog("WebRTC remote audio track attached -> TX")
                    }
                }
            }) ?: run {
                synchronized(this) {
                    activeCallId = null
                    iceReadyNotifiedForCallId = null
                }
                onLog("WebRTC: createPeerConnection returned null")
                return
            }
            synchronized(this) {
                createdConnRef.set(conn)
                pc = conn
            }
            if (shouldDeferPlayout(preConnect, activeProfile.afterAnswerFreshTrack, BridgeInCallService.isCallActive(callId))) {
                runCatching { conn.setAudioRecording(false) }
                // Defer TX AudioTrack start until the GSM call is ACTIVE (both outgoing and incoming)
                // so Android's PlaybackActivityMonitor cannot call-mute the early player.
                runCatching { conn.setAudioPlayout(false) }
                    .onSuccess {
                        waitingForAnswer = callId
                        scheduleActivePollLocked(conn)
                        onLog("WebRTC TX deferred until call active ($callId)")
                    }
                    .onFailure {
                        onLog("WebRTC TX defer err: ${it.javaClass.simpleName}: ${it.message}")
                    }
            } else if (preConnect && !BridgeInCallService.isCallActive(callId)) {
                runCatching { conn.setAudioRecording(false) }
            }

            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", if (activeProfile.rxAgc) "true" else "false"))
            }
            val src = factory!!.createAudioSource(constraints)
            val track = factory!!.createAudioTrack("tone-rx", src)
            synchronized(this) {
                audioSource = src
                localTrack = track
            }
            conn.addTrack(track, listOf("tone-stream"))

            conn.setRemoteDescription(simpleSdpObserver("setRemoteOffer", onFailure = { onAsyncClose { closeIfCurrent(conn) } }) {
                synchronized(this@WebRtcBridge) {
                    if (pc !== conn) return@simpleSdpObserver
                    flushPendingIce(conn)
                    conn.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) return
                            synchronized(this@WebRtcBridge) {
                                if (pc !== conn) return
                                val patched = SessionDescription(desc.type, preferOpusFec(desc.description))
                                conn.setLocalDescription(simpleSdpObserver("setLocalAnswer", onFailure = { onAsyncClose { closeIfCurrent(conn) } }) {
                                    val stillCurrent = synchronized(this@WebRtcBridge) { pc === conn }
                                    if (!stillCurrent) return@simpleSdpObserver
                                    sendSignal("webrtc.answer", JSONObject().apply {
                                        put("call_id", callId)
                                        put("sdp", patched.description)
                                    })
                                }, patched)
                            }
                        }
                        override fun onSetSuccess() {}
                        override fun onCreateFailure(e: String?) {
                            onLog("WebRTC createAnswer fail: $e")
                            onAsyncClose { closeIfCurrent(conn) }
                        }
                        override fun onSetFailure(e: String?) {
                            onLog("WebRTC set fail: $e")
                            onAsyncClose { closeIfCurrent(conn) }
                        }
                    }, MediaConstraints())
                }
            }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        }
    }

    fun addIceCandidate(candidate: String, sdpMid: String?, mLineIndex: Int) {
        synchronized(lifecycleLock) {
            val ice = IceCandidate(sdpMid, mLineIndex, candidate)
            val target = synchronized(iceLock) {
                val conn = pc
                if (conn == null || !remoteDescSet) {
                    if (pendingIce.size < 64) pendingIce.add(ice)
                    null
                } else {
                    conn
                }
            }
            target?.addIceCandidate(ice)
        }
    }

    private fun flushPendingIce(conn: PeerConnection) {
        val queued = synchronized(iceLock) {
            remoteDescSet = true
            pendingIce.toList().also { pendingIce.clear() }
        }
        for (ice in queued) conn.addIceCandidate(ice)
    }

    fun setMuted(muted: Boolean) {
        clientMuted = muted
        syncPlayoutMute()
    }

    fun close() {
        synchronized(lifecycleLock) {
            closeLocked()
        }
    }

    private fun closeIfCurrent(conn: PeerConnection) {
        synchronized(lifecycleLock) {
            if (pc === conn) closeLocked()
        }
    }

    private fun buildCurrentCallReportLocked(callId: String): CallAudioReport {
        val elapsedSec = if (callStartedMonoMs > 0L) {
            ((SharedHelpers.monoMs() - callStartedMonoMs).coerceAtLeast(0L) / 1000L).toInt()
        } else 0
        val peak = rxPeakSample.get()
        val peakDbfs = if (peak > 0) (20.0 * log10(peak / 32768.0)).toInt().coerceIn(-120, 0) else -120
        val silenceSnap = BridgeInCallService.consumeSilenceSnapshot(callId, context)
        return CallAudioReport(
            callIdShort = callId.take(8),
            direction = activeCallDirection,
            durationSec = elapsedSec,
            timestampMs = System.currentTimeMillis(),
            rxInitError = rxInitError,
            rxSilentMs = rxSilentMsCounter.get(),
            rxActiveMs = rxActiveMsCounter.get(),
            rxPeakDbfs = peakDbfs,
            txInitError = txInitError,
            txRoutedType = txRoutedType,
            txPreferredTelephonySet = txPreferredTelephonySet,
            txOutputDeviceAvailable = txOutputDeviceAvailable,
            txCallMuted = txCallMuted,
            txTrackGainInf = txTrackGainInf,
            txFreshTrackUsed = txFreshTrackUsed,
            txMediaVolumeZero = txMediaVolumeZero,
            routingMode = routingModeProvider(),
            serverAudioMode = silenceSnap.audioMode,
            serverMicMuted = silenceSnap.micMuted,
            serverTelecomMuted = silenceSnap.telecomMuted,
            serverVoiceMuted = silenceSnap.voiceMuted,
            halMuteApplied = silenceSnap.halMuteApplied,
            serverProfileUsed = activeProfile
        ).withAnalyzedIssues()
    }

    private fun closeLocked() {
        val closedCallId = activeCallId
        val hadRealCall = !closedCallId.isNullOrBlank() && callStartedMonoMs > 0L && waitingForAnswer == null
        val reportToEmit = if (hadRealCall) buildCurrentCallReportLocked(closedCallId!!) else null

        // An abandoned pre-connect leaves playout disabled on the shared WebRTC audio engine
        // even after disposing the PeerConnection. Recycle the factory/ADM for the next call.
        val abandonedDeferredPlayout = waitingForAnswer != null
        waitingForAnswer = null
        cancelActivePollLocked()
        adm?.audioOutput?.let { AfterAnswerTrack.cancel(it) }
        detachRoutingListener()
        restoreMediaVolumeIfAdjusted()
        clientMuted = false
        telephonyRouted = false
        rxRecordFailed = false
        callStartedMonoMs = 0L
        val oldPc: PeerConnection?
        val oldTrack: RtcAudioTrack?
        val oldSource: AudioSource?
        synchronized(this) {
            activeCallId = null
            iceReadyNotifiedForCallId = null
            synchronized(iceLock) {
                remoteDescSet = false
                pendingIce.clear()
            }
            oldPc = pc
            pc = null
            oldTrack = localTrack
            localTrack = null
            oldSource = audioSource
            audioSource = null
        }
        syncPlayoutMute()
        runCatching { oldPc?.close() }
        runCatching { oldPc?.dispose() }
        runCatching { oldTrack?.dispose() }
        runCatching { oldSource?.dispose() }
        if (abandonedDeferredPlayout) {
            disposeFactoryLocked()
            onLog("WebRTC factory recycled after pre-active close")
        }
        if (reportToEmit != null) {
            runCatching { onCallReport?.invoke(reportToEmit) }
        }
    }

    private fun disposeFactoryLocked() {
        runCatching { factory?.dispose() }
        factory = null
        runCatching { adm?.release() }
        adm = null
        activeFactoryProfileKey = null
    }

    fun release() {
        synchronized(lifecycleLock) {
            closeLocked()
            disposeFactoryLocked()
        }
    }

    private fun simpleSdpObserver(
        tag: String,
        onFailure: (() -> Unit)? = null,
        onSet: () -> Unit
    ) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(e: String?) {
            onLog("WebRTC $tag create err: $e")
            onFailure?.invoke()
        }
        override fun onSetFailure(e: String?) {
            onLog("WebRTC $tag set err: $e")
            onFailure?.invoke()
        }
    }

    companion object {
        private const val ACTIVE_POLL_INTERVAL_MS = 250L
        private const val MAX_ACTIVE_POLL_ATTEMPTS = 360 // up to 90s fallback while ringing/dialing

        fun preferOpusFec(sdp: String): String = SharedHelpers.preferOpusFec(sdp)

        internal fun resolveAudioSource(rxSource: String): Int = when (rxSource) {
            AudioCompatConstants.RX_VOICE_CALL -> MediaRecorder.AudioSource.VOICE_CALL
            AudioCompatConstants.RX_VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else -> MediaRecorder.AudioSource.VOICE_DOWNLINK
        }

        internal const val SYSTEM_USAGE_CALL_ASSISTANT = 17 // @SystemApi AudioAttributes.USAGE_CALL_ASSISTANT (API 33+)

        internal fun resolveTxUsage(txUsage: String): Int = when (txUsage) {
            AudioCompatConstants.TX_USAGE_CALL_ASSISTANT ->
                if (Build.VERSION.SDK_INT >= 33) SYSTEM_USAGE_CALL_ASSISTANT
                else AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
            AudioCompatConstants.TX_USAGE_SIGNALLING -> AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
            AudioCompatConstants.TX_USAGE_VOICE_COMM -> AudioAttributes.USAGE_VOICE_COMMUNICATION
            else -> AudioAttributes.USAGE_MEDIA
        }

        internal fun buildTxAudioAttributes(txUsage: String): AudioAttributes {
            val usage = resolveTxUsage(txUsage)
            if (usage == SYSTEM_USAGE_CALL_ASSISTANT) {
                runCatching {
                    return AudioAttributes.Builder()
                        .setUsage(SYSTEM_USAGE_CALL_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                }
                runCatching {
                    val builder = AudioAttributes.Builder()
                    val m = AudioAttributes.Builder::class.java.getMethod("setSystemUsage", Int::class.javaPrimitiveType)
                    m.invoke(builder, SYSTEM_USAGE_CALL_ASSISTANT)
                    return builder.setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                }
                return AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            }
            return AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }

        internal fun shouldDeferPlayout(
            preConnect: Boolean,
            afterAnswerFreshTrack: Boolean,
            callAlreadyActive: Boolean
        ): Boolean = preConnect && afterAnswerFreshTrack && !callAlreadyActive

        internal fun shouldRecycleFactory(
            hasFactory: Boolean,
            activeProfileKey: String?,
            desiredProfileKey: String
        ): Boolean = hasFactory && activeProfileKey != null && activeProfileKey != desiredProfileKey
    }
}
