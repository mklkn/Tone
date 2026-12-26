package ru.gsmbridge.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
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
import ru.gsmbridge.shared.SharedHelpers

/**
 * Real libwebrtc bridge wired directly to privileged telephony audio ports:
 *   RX: AudioRecord(VOICE_DOWNLINK, 16 kHz mono) + WebRTC AutoGainControl
 *   TX: AudioTrack(48 kHz stereo, USAGE_MEDIA) routed to TYPE_TELEPHONY (incall_music_uplink, type=18)
 */
class WebRtcBridge(
    private val context: Context,
    private val sendSignal: (type: String, payload: JSONObject) -> Unit,
    private val onLog: (String) -> Unit,
    private val onIceConnected: ((callId: String) -> Unit)? = null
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

    private fun ensureFactory() {
        if (factory != null) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        var createdAdm: JavaAudioDeviceModule? = null
        createdAdm = JavaAudioDeviceModule.builder(context)
            .setInputSampleRate(16000)
            .setOutputSampleRate(48000)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setUseStereoInput(false)
            .setUseStereoOutput(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() {
                    val telephonyOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
                    if (telephonyOut == null) {
                        telephonyRouted = false
                        syncPlayoutMute()
                        onLog("WebRTC TX: waiting for TELEPHONY_TX")
                        return
                    }
                    val ok = routeWebRtcTrackToTelephony(createdAdm, telephonyOut)
                    BridgeInCallService.instance?.reapplySilentAudioIfActive()
                    onLog("WebRTC TX routed to TELEPHONY_TX: $ok")
                }

                override fun onWebRtcAudioTrackStop() {
                    detachRoutingListener()
                    telephonyRouted = false
                    syncPlayoutMute()
                    onLog("WebRTC TX stopped")
                }
            })
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(err: String?) = onLog("RTC RX init err: $err")
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, err: String?) = onLog("RTC RX start err: $code $err")
                override fun onWebRtcAudioRecordError(err: String?) = onLog("RTC RX err: $err")
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(err: String?) = onLog("RTC TX init err: $err")
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode?, err: String?) = onLog("RTC TX start err: $code $err")
                override fun onWebRtcAudioTrackError(err: String?) = onLog("RTC TX err: $err")
            })
            .createAudioDeviceModule()

        adm = createdAdm
        syncPlayoutMute()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(createdAdm)
            .createPeerConnectionFactory()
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
            attachRoutingListener(track)
            val setOk = track.setPreferredDevice(telephonyOut)
            val routedType = track.routedDevice?.type
            val isTelephony = setOk && (routedType == AudioDeviceInfo.TYPE_TELEPHONY || routedType == null)
            telephonyRouted = isTelephony
            syncPlayoutMute()
            onLog("WebRTC AudioTrack setPreferredDevice=$setOk routedType=$routedType")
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
                val isTelephony = routedType == AudioDeviceInfo.TYPE_TELEPHONY
                if (telephonyRouted != isTelephony) {
                    telephonyRouted = isTelephony
                    syncPlayoutMute()
                    onLog("WebRTC TX routing changed: routedType=$routedType telephony=$isTelephony")
                }
            }
            routedTrackRef = track
            routingListener = listener
            runCatching { track.addOnRoutingChangedListener(listener, mainHandler) }
        }
    }

    fun hasActivePeerFor(callId: String): Boolean = synchronized(this) { activeCallId == callId && pc != null }

    /** Re-binds the live WebRTC TX track to TYPE_TELEPHONY once GSM enters DIALING/ACTIVE after pre-connect. */
    fun rebindTelephonyAudio() {
        synchronized(lifecycleLock) {
            val curPc = pc ?: return
            val module = adm ?: return
            runCatching { curPc.setAudioRecording(true) }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val telephonyOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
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
        preConnect: Boolean = false
    ) {
        synchronized(lifecycleLock) {
            closeLocked()
            synchronized(this) {
                activeCallId = callId
                iceReadyNotifiedForCallId = null
            }
            clientMuted = false
            telephonyRouted = false
            ensureFactory()
            syncPlayoutMute()

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val conn = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    onLog("WebRTC ICE: $s")
                    if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                        val notify = synchronized(this@WebRtcBridge) {
                            if (activeCallId == callId && iceReadyNotifiedForCallId != callId) {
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
                    if (c == null || activeCallId != callId) return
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
            synchronized(this) { pc = conn }
            if (preConnect) {
                runCatching { conn.setAudioRecording(false) }
            }

            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            }
            val src = factory!!.createAudioSource(constraints)
            val track = factory!!.createAudioTrack("tone-rx", src)
            synchronized(this) {
                audioSource = src
                localTrack = track
            }
            conn.addTrack(track, listOf("tone-stream"))

            conn.setRemoteDescription(simpleSdpObserver("setRemoteOffer") {
                synchronized(this@WebRtcBridge) {
                    if (pc !== conn) return@simpleSdpObserver
                    flushPendingIce(conn)
                    conn.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) return
                            synchronized(this@WebRtcBridge) {
                                if (pc !== conn) return
                                val patched = SessionDescription(desc.type, preferOpusFec(desc.description))
                                conn.setLocalDescription(simpleSdpObserver("setLocalAnswer") {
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
                        override fun onCreateFailure(e: String?) = onLog("WebRTC createAnswer fail: $e")
                        override fun onSetFailure(e: String?) = onLog("WebRTC set fail: $e")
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

    private fun closeLocked() {
        detachRoutingListener()
        clientMuted = false
        telephonyRouted = false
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
    }

    fun release() {
        synchronized(lifecycleLock) {
            closeLocked()
            runCatching { adm?.release() }
            adm = null
            runCatching { factory?.dispose() }
            factory = null
        }
    }

    private fun simpleSdpObserver(tag: String, onSet: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(e: String?) = onLog("WebRTC $tag create err: $e")
        override fun onSetFailure(e: String?) = onLog("WebRTC $tag set err: $e")
    }

    companion object {
        fun preferOpusFec(sdp: String): String = SharedHelpers.preferOpusFec(sdp)
    }
}
