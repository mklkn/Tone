package ru.gsmbridge.client

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import ru.gsmbridge.shared.SharedHelpers

enum class AudioRoute(val label: String) {
    HEADSET("Headset"),
    EARPIECE("Earpiece"),
    SPEAKER("Speaker")
}

class ClientWebRtc(
    private val context: Context,
    private val sendSignal: (type: String, payload: JSONObject) -> Unit,
    private val onStats: (String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onRouteChanged: (AudioRoute) -> Unit = {}
) {
    private val rtcLock = Any()
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    @Volatile private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localTrack: AudioTrack? = null
    @Volatile private var isMuted = false
    private val handler = Handler(Looper.getMainLooper())
    private var statsRunnable: Runnable? = null
    private val iceLock = Any()
    private val pendingIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteDescSet = false
    private var focusRequest: AudioFocusRequest? = null
    private var proximityLock: PowerManager.WakeLock? = null
    private var deviceCallback: AudioDeviceCallback? = null
    @Volatile var currentRoute: AudioRoute = AudioRoute.EARPIECE
        private set
    @Volatile var currentDeviceName: String? = null
        private set
    @Volatile var isBluetoothActive: Boolean = false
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
        val m = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        adm = m
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(m)
            .createPeerConnectionFactory()
    }

    fun startOffer(callId: String, iceServers: List<PeerConnection.IceServer>) {
        closeInternal(resetMute = false)
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        requestAudioFocus(am)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        registerAudioDeviceWatcher(am)
        // Auto-pick connected Bluetooth/BLE/USB/wired headset if present, else earpiece.
        val initial = if (findHeadsetDevice(am) != null) AudioRoute.HEADSET else AudioRoute.EARPIECE
        applyAudioRoute(initial)

        val ice = iceServers.ifEmpty {
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        }
        val cfg = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val started = synchronized(rtcLock) {
            ensureFactory()
            val f = factory ?: return@synchronized false
            val conn = f.createPeerConnection(cfg, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    onLog("ICE: $s")
                    onStats("ICE: $s | ${currentRoute.label}")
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
                override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
                override fun onAddStream(p0: MediaStream?) {}
                override fun onRemoveStream(p0: MediaStream?) {}
                override fun onDataChannel(p0: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
                override fun onTrack(t: RtpTransceiver?) {
                    onLog("Remote audio track received (${t?.receiver?.track()?.kind()})")
                }
            }) ?: return@synchronized false
            pc = conn

            val src = f.createAudioSource(MediaConstraints())
            audioSource = src
            val track = f.createAudioTrack("client-mic", src)
            track.setEnabled(!isMuted)
            localTrack = track
            conn.addTrack(track, listOf("client-stream"))

            val offerConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            }
            conn.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null || pc !== conn) return
                    val patched = SessionDescription(desc.type, SharedHelpers.preferOpusFec(desc.description))
                    conn.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            sendSignal("webrtc.offer", JSONObject().apply {
                                put("call_id", callId)
                                put("sdp", patched.description)
                            })
                        }
                        override fun onCreateFailure(e: String?) = onLog("setLocal err: $e")
                        override fun onSetFailure(e: String?) = onLog("setLocal err: $e")
                    }, patched)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(e: String?) = onLog("createOffer err: $e")
                override fun onSetFailure(e: String?) = onLog("offer set err: $e")
            }, offerConstraints)
            true
        }
        if (started) startStatsLoop()
    }

    fun handleAnswer(sdp: String) {
        synchronized(rtcLock) {
            val conn = pc ?: return
            conn.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    if (pc === conn) flushPendingIce(conn)
                    onLog("WebRTC connected (answer applied)")
                }
                override fun onCreateFailure(e: String?) {}
                override fun onSetFailure(e: String?) = onLog("setRemoteAnswer err: $e")
            }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        }
    }

    fun addIceCandidate(candidate: String, sdpMid: String?, mLineIndex: Int) {
        val ice = IceCandidate(sdpMid, mLineIndex, candidate)
        synchronized(rtcLock) {
            val conn = pc
            if (conn == null || !remoteDescSet) {
                synchronized(iceLock) {
                    if (pendingIce.size < 64) pendingIce.add(ice)
                }
                return
            }
            conn.addIceCandidate(ice)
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
        isMuted = muted
        synchronized(rtcLock) {
            localTrack?.setEnabled(!muted)
        }
    }

    fun cycleAudioRoute(): AudioRoute {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val hasHeadset = findHeadsetDevice(am) != null
        val order = if (hasHeadset) listOf(AudioRoute.HEADSET, AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        else listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        val next = order[(order.indexOf(currentRoute) + 1) % order.size]
        applyAudioRoute(next)
        return currentRoute
    }

    private fun applyAudioRoute(route: AudioRoute) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val activeHeadset = if (route == AudioRoute.HEADSET) findHeadsetDevice(am) else null
        var actualRoute = route
        var btActive = activeHeadset != null && isBluetoothType(activeHeadset.type)
        var devName = activeHeadset?.let { cleanDeviceName(it) }
        if (Build.VERSION.SDK_INT >= 31) {
            val target = when (route) {
                AudioRoute.HEADSET -> activeHeadset
                AudioRoute.SPEAKER -> am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                AudioRoute.EARPIECE -> am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            if (target != null) {
                val ok = am.setCommunicationDevice(target)
                if (!ok && route == AudioRoute.HEADSET) {
                    actualRoute = AudioRoute.EARPIECE
                    btActive = false
                    devName = null
                    am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                        ?.let { am.setCommunicationDevice(it) } ?: am.clearCommunicationDevice()
                }
                onLog("Audio route: ${actualRoute.label}${devName?.let { " ($it)" } ?: ""} (${target.type}, ok=$ok)")
            } else {
                if (route == AudioRoute.HEADSET) {
                    actualRoute = AudioRoute.EARPIECE
                    btActive = false
                    devName = null
                }
                am.clearCommunicationDevice()
                onLog("Audio route: ${actualRoute.label} (default)")
            }
        } else {
            @Suppress("DEPRECATION")
            when (route) {
                AudioRoute.HEADSET -> {
                    if (activeHeadset == null) {
                        actualRoute = AudioRoute.EARPIECE
                        btActive = false
                        devName = null
                        if (am.isBluetoothScoOn) { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
                        am.isSpeakerphoneOn = false
                    } else {
                        am.isSpeakerphoneOn = false
                        if (btActive) {
                            if (!am.isBluetoothScoOn) {
                                am.startBluetoothSco()
                                am.isBluetoothScoOn = true
                            }
                        } else if (am.isBluetoothScoOn) {
                            am.isBluetoothScoOn = false
                            am.stopBluetoothSco()
                        }
                    }
                }
                AudioRoute.SPEAKER -> {
                    if (am.isBluetoothScoOn) { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
                    am.isSpeakerphoneOn = true
                }
                AudioRoute.EARPIECE -> {
                    if (am.isBluetoothScoOn) { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
                    am.isSpeakerphoneOn = false
                }
            }
            onLog("Audio route (legacy): ${actualRoute.label}")
        }
        currentRoute = actualRoute
        isBluetoothActive = btActive
        currentDeviceName = devName
        updateProximityLock(actualRoute == AudioRoute.EARPIECE)
        onRouteChanged(actualRoute)
    }

    private fun requestAudioFocus(am: AudioManager) {
        runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setWillPauseWhenDucked(true)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun registerAudioDeviceWatcher(am: AudioManager) {
        if (deviceCallback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val addedHeadset = addedDevices?.any { isHeadsetType(it.type) } == true
                if (pc != null && addedHeadset && findHeadsetDevice(am) != null && currentRoute != AudioRoute.HEADSET) {
                    applyAudioRoute(AudioRoute.HEADSET)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (pc != null && currentRoute == AudioRoute.HEADSET && findHeadsetDevice(am) == null) {
                    applyAudioRoute(AudioRoute.EARPIECE)
                }
            }
        }
        deviceCallback = cb
        am.registerAudioDeviceCallback(cb, handler)
    }

    private fun updateProximityLock(enable: Boolean) {
        runCatching {
            if (enable) {
                if (proximityLock == null) {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                        proximityLock = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "gsmclient:proximity").apply {
                            setReferenceCounted(false)
                        }
                    }
                }
                if (proximityLock?.isHeld == false) proximityLock?.acquire(60 * 60_000L)
            } else {
                if (proximityLock?.isHeld == true) proximityLock?.release()
            }
        }
    }

    /** Best-effort headset name & BT flag even before MODE_IN_COMMUNICATION (e.g. while ringing). */
    fun previewHeadset(): Pair<Boolean, String>? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val dev = findHeadsetDevice(am)
            ?: am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).let { list ->
                HEADSET_PRIORITY.firstNotNullOfOrNull { type -> list.firstOrNull { it.type == type } }
            }
            ?: return null
        val bt = isBluetoothType(dev.type)
        val name = cleanDeviceName(dev) ?: if (bt) "Bluetooth" else "Headset"
        return bt to name
    }

    private fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    private fun isHeadsetType(type: Int): Boolean = type in HEADSET_PRIORITY

    private fun cleanDeviceName(dev: AudioDeviceInfo): String? =
        runCatching { dev.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()

    private fun findHeadsetDevice(am: AudioManager): AudioDeviceInfo? {
        val devices = if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        return HEADSET_PRIORITY.firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
    }

    companion object {
        private val HEADSET_PRIORITY = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        )
    }

    private fun startStatsLoop() {
        stopStatsLoop()
        val r = object : Runnable {
            override fun run() {
                synchronized(rtcLock) {
                    val conn = pc ?: return
                    conn.getStats { report ->
                        var rtt = "—"
                        var jitter = "—"
                        var loss = "—"
                        for (stat in report.statsMap.values) {
                            if (stat.type == "candidate-pair" && stat.members["state"] == "succeeded") {
                                val v = stat.members["currentRoundTripTime"] as? Double
                                if (v != null) rtt = "${(v * 1000).toInt()}ms"
                            }
                            if (stat.type == "inbound-rtp" && stat.members["kind"] == "audio") {
                                val j = stat.members["jitter"] as? Double
                                if (j != null) jitter = "${(j * 1000).toInt()}ms"
                                val recv = (stat.members["packetsReceived"] as? Number)?.toLong() ?: 0L
                                val lost = (stat.members["packetsLost"] as? Number)?.toLong() ?: 0L
                                if (recv > 0) loss = "${"%.1f".format(lost * 100.0 / (recv + lost))}%"
                            }
                        }
                        onStats("RTT: $rtt | Loss: $loss | Jitter: $jitter | ${currentRoute.label}")
                    }
                }
                handler.postDelayed(this, 2000)
            }
        }
        statsRunnable = r
        handler.postDelayed(r, 2000)
    }

    private fun stopStatsLoop() {
        statsRunnable?.let { handler.removeCallbacks(it) }
        statsRunnable = null
    }

    fun close() = closeInternal(resetMute = true)

    private fun closeInternal(resetMute: Boolean) {
        stopStatsLoop()
        if (resetMute) isMuted = false
        synchronized(iceLock) {
            remoteDescSet = false
            pendingIce.clear()
        }
        updateProximityLock(false)
        synchronized(rtcLock) {
            val oldPc = pc; pc = null
            val oldTrack = localTrack; localTrack = null
            val oldSource = audioSource; audioSource = null
            runCatching { oldPc?.close(); oldPc?.dispose() }
            runCatching { oldTrack?.dispose() }
            runCatching { oldSource?.dispose() }
        }
        currentDeviceName = null
        isBluetoothActive = false
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            deviceCallback?.let { am.unregisterAudioDeviceCallback(it) }
            deviceCallback = null
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoOn) { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
            }
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    fun release() {
        close()
        synchronized(rtcLock) {
            val oldAdm = adm; adm = null
            val oldFactory = factory; factory = null
            runCatching { oldAdm?.release() }
            runCatching { oldFactory?.dispose() }
        }
    }
}
