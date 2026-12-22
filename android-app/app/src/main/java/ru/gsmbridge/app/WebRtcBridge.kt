package ru.gsmbridge.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder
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
    private val onLog: (String) -> Unit
) {
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localTrack: RtcAudioTrack? = null
    private val iceLock = Any()
    private val pendingIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteDescSet = false
    @Volatile var activeCallId: String? = null
        private set

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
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
                        onLog("WebRTC TX: TYPE_TELEPHONY not found!")
                        return
                    }
                    val ok = routeWebRtcTrackToTelephony(createdAdm, telephonyOut)
                    BridgeInCallService.instance?.reapplySilentAudioIfActive()
                    onLog("WebRTC TX routed to TELEPHONY_TX: $ok")
                }

                override fun onWebRtcAudioTrackStop() {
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
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(createdAdm)
            .createPeerConnectionFactory()
    }

    private fun routeWebRtcTrackToTelephony(
        module: JavaAudioDeviceModule?,
        telephonyOut: AudioDeviceInfo
    ): Boolean {
        val output = module?.audioOutput ?: return false
        return try {
            val field = output.javaClass.getDeclaredField("audioTrack")
            field.isAccessible = true
            val track = field.get(output) as? AudioTrack ?: return false
            val setOk = track.setPreferredDevice(telephonyOut)
            onLog("WebRTC AudioTrack setPreferredDevice=$setOk routedType=${track.routedDevice?.type}")
            setOk
        } catch (e: Exception) {
            onLog("WebRTC route reflection err: ${e.message}")
            false
        }
    }

    fun hasActivePeerFor(callId: String): Boolean = synchronized(this) { activeCallId == callId && pc != null }

    @Synchronized
    fun handleOffer(callId: String, sdp: String, iceServers: List<PeerConnection.IceServer>) {
        close()
        activeCallId = callId
        ensureFactory()

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val conn = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                onLog("WebRTC ICE: $s")
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(c: IceCandidate?) {
                if (c == null) return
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
            onLog("WebRTC: createPeerConnection returned null")
            return
        }
        pc = conn

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        val src = factory!!.createAudioSource(constraints)
        audioSource = src
        val track = factory!!.createAudioTrack("tone-rx", src)
        localTrack = track
        conn.addTrack(track, listOf("tone-stream"))

        conn.setRemoteDescription(simpleSdpObserver("setRemoteOffer") {
            flushPendingIce(conn)
            conn.createAnswer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null) return
                    val patched = SessionDescription(desc.type, preferOpusFec(desc.description))
                    conn.setLocalDescription(simpleSdpObserver("setLocalAnswer") {
                        sendSignal("webrtc.answer", JSONObject().apply {
                            put("call_id", callId)
                            put("sdp", patched.description)
                        })
                    }, patched)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(e: String?) = onLog("WebRTC createAnswer fail: $e")
                override fun onSetFailure(e: String?) = onLog("WebRTC set fail: $e")
            }, MediaConstraints())
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    @Synchronized
    fun addIceCandidate(candidate: String, sdpMid: String?, mLineIndex: Int) {
        val ice = IceCandidate(sdpMid, mLineIndex, candidate)
        val conn = pc
        if (conn == null || !remoteDescSet) {
            synchronized(iceLock) {
                if (pendingIce.size < 64) pendingIce.add(ice)
            }
            return
        }
        conn.addIceCandidate(ice)
    }

    private fun flushPendingIce(conn: PeerConnection) {
        val queued = synchronized(iceLock) {
            remoteDescSet = true
            pendingIce.toList().also { pendingIce.clear() }
        }
        for (ice in queued) conn.addIceCandidate(ice)
    }

    @Synchronized
    fun setMuted(muted: Boolean) {
        adm?.setSpeakerMute(muted) // mutes remote client mic -> GSM TX uplink
    }

    @Synchronized
    fun close() {
        activeCallId = null
        synchronized(iceLock) {
            remoteDescSet = false
            pendingIce.clear()
        }
        // Reset mute because ADM instance is reused across calls
        runCatching { adm?.setSpeakerMute(false) }
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        pc = null
        runCatching { localTrack?.dispose() }
        localTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
    }

    @Synchronized
    fun release() {
        close()
        runCatching { adm?.release() }
        adm = null
        runCatching { factory?.dispose() }
        factory = null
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
