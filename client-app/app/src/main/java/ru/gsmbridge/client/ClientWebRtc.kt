package ru.gsmbridge.client

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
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
import ru.gsmbridge.shared.AudioCompatConstants
import ru.gsmbridge.shared.ClientAudioProfile
import ru.gsmbridge.shared.SharedHelpers
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class ClientCallRtpSummary(
    val inboundPackets: Long = -1L,
    val outboundPackets: Long = -1L,
    val inboundAudioLevel: Double = -1.0,
    val outboundAudioLevel: Double = -1.0,
    val iceConnected: Boolean = false,
    val audioFocusLost: Boolean = false,
    val btScoFailed: Boolean = false
)

enum class AudioRoute(val label: String) {
    HEADSET("Headset"),
    EARPIECE("Earpiece"),
    SPEAKER("Speaker");

    fun localizedLabel(context: Context): String = when (this) {
        HEADSET -> context.getString(R.string.route_headset)
        EARPIECE -> context.getString(R.string.route_earpiece)
        SPEAKER -> context.getString(R.string.route_speaker)
    }
}

class ClientWebRtc(
    private val context: Context,
    private val sendSignal: (type: String, payload: JSONObject) -> Unit,
    private val onStats: (String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onRouteChanged: (AudioRoute) -> Unit = {},
    private val onIceConnected: (callId: String) -> Unit = {},
    private val onIceFailed: (callId: String) -> Unit = {},
    private val onIceDisconnectedLong: (callId: String) -> Unit = {},
    private val activeChannelTitleProvider: () -> String = { "" },
    private val resolveTurnDisplayTitle: (relayUrl: String?) -> String? = { null },
    private val onRelayBytesDelta: (relayUrl: String?, deltaBytes: Long) -> Unit = { _, _ -> },
    private val profileProvider: () -> ClientAudioProfile = { ClientAudioProfile() },
    private val onMetrics: (ClientLogic.CallMetricsSnapshot?) -> Unit = {}
) {
    private val rtcExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "client-webrtc").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val disconnectLock = Any()
    private var iceDisconnectedRunnable: Runnable? = null
    @Volatile private var released = false
    @Volatile private var requestedCallId: String? = null
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    @Volatile private var pc: PeerConnection? = null
    @Volatile private var activeCallId: String? = null
    private var audioSource: AudioSource? = null
    private var localTrack: AudioTrack? = null
    @Volatile private var isMuted = false
    @Volatile private var iceReadyNotifiedForCallId: String? = null
    @Volatile private var iceFailedNotifiedForCallId: String? = null
    private var statsRunnable: Runnable? = null
    private val pendingIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteDescSet = false
    private var focusRequest: AudioFocusRequest? = null
    private var proximityLock: PowerManager.WakeLock? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var scoReceiver: BroadcastReceiver? = null
    @Volatile var currentRoute: AudioRoute = AudioRoute.EARPIECE
        private set
    @Volatile var currentDeviceName: String? = null
        private set
    @Volatile var isBluetoothActive: Boolean = false
        private set
    @Volatile private var factoryInitDone = false
    @Volatile private var activeFactoryProfileKey: String? = null
    @Volatile private var lastInboundPackets: Long = -1L
    @Volatile private var lastOutboundPackets: Long = -1L
    @Volatile private var maxInboundAudioLevel: Double = -1.0
    @Volatile private var maxOutboundAudioLevel: Double = -1.0
    @Volatile private var callIceConnected: Boolean = false
    @Volatile private var callAudioFocusLost: Boolean = false
    @Volatile private var callBtScoFailed: Boolean = false
    @Volatile private var usedLegacyBtScoOnApi31: Boolean = false

    fun snapshotRtpSummary(): ClientCallRtpSummary = ClientCallRtpSummary(
        inboundPackets = lastInboundPackets,
        outboundPackets = lastOutboundPackets,
        inboundAudioLevel = maxInboundAudioLevel,
        outboundAudioLevel = maxOutboundAudioLevel,
        iceConnected = callIceConnected,
        audioFocusLost = callAudioFocusLost,
        btScoFailed = callBtScoFailed
    )

    fun applyAudioProfile(profile: ClientAudioProfile) {
        runOnRtc {
            if (pc == null && factory != null && activeFactoryProfileKey != profile.profileKey()) {
                val oldAdm = adm; adm = null
                val oldFactory = factory; factory = null
                activeFactoryProfileKey = null
                runCatching { oldAdm?.release() }
                runCatching { oldFactory?.dispose() }
                onLog("Client WebRTC audio profile updated (${profile.shortSummary()})")
            }
        }
    }

    private fun runOnRtc(block: () -> Unit) {
        if (released || rtcExecutor.isShutdown) return
        runCatching {
            rtcExecutor.execute {
                if (!released) runCatching(block).onFailure { onLog("WebRTC err: ${it.message}") }
            }
        }
    }

    /** Warms up libwebrtc factory on the background RTC thread so the first call connects immediately. */
    fun warmUp() {
        runOnRtc { ensureFactory() }
    }

    private fun ensureFactory() {
        if (!factoryInitDone) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            factoryInitDone = true
        }
        val profile = profileProvider()
        if (factory != null && activeFactoryProfileKey != null && activeFactoryProfileKey != profile.profileKey()) {
            val oldAdm = adm; adm = null
            val oldFactory = factory; factory = null
            activeFactoryProfileKey = null
            runCatching { oldAdm?.release() }
            runCatching { oldFactory?.dispose() }
        }
        if (factory != null) return
        val micSource = if (profile.micSource == AudioCompatConstants.CLIENT_MIC_RAW) {
            MediaRecorder.AudioSource.MIC
        } else {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        val m = JavaAudioDeviceModule.builder(context)
            .setAudioSource(micSource)
            .setUseHardwareAcousticEchoCanceler(profile.hwAec)
            .setUseHardwareNoiseSuppressor(profile.hwNs)
            .createAudioDeviceModule()
        adm = m
        activeFactoryProfileKey = profile.profileKey()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(m)
            .createPeerConnectionFactory()
    }

    fun startOffer(
        callId: String,
        iceServers: List<PeerConnection.IceServer>,
        extraOfferFields: JSONObject? = null
    ) {
        requestedCallId = callId
        val extraCopy = extraOfferFields?.let { JSONObject(it.toString()) }
        val serversCopy = iceServers.toList()
        runOnRtc {
            if (requestedCallId != callId) return@runOnRtc
            closeOnRtc(resetMute = false)
            if (requestedCallId != callId) return@runOnRtc
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val cfg = PeerConnection.RTCConfiguration(serversCopy).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                enableIceGatheringOnAnyAddressPorts = true
            }

            activeCallId = callId
            iceReadyNotifiedForCallId = null
            iceFailedNotifiedForCallId = null
            lastInboundPackets = 0L
            lastOutboundPackets = 0L
            maxInboundAudioLevel = -1.0
            maxOutboundAudioLevel = -1.0
            callIceConnected = false
            callAudioFocusLost = false
            callBtScoFailed = false
            usedLegacyBtScoOnApi31 = false
            // Initialize WebRTC factory BEFORE grabbing AudioFocus / MODE_IN_COMMUNICATION / proximity WakeLock
            // so a factory failure cannot leak system audio or the 60-min proximity lock.
            ensureFactory()
            try {
                requestAudioFocus(am)
                runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                registerAudioDeviceWatcherOnRtc(am)
                // Auto-pick connected Bluetooth/BLE/USB/wired headset if present, else earpiece.
                val initial = if (findHeadsetDevice(am) != null) AudioRoute.HEADSET else AudioRoute.EARPIECE
                val appliedRoute = applyAudioRouteOnRtc(initial)

                val f = factory
                val conn = f?.createPeerConnection(cfg, object : PeerConnection.Observer {
                    override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                        if (activeCallId != callId) return
                        onLog("ICE: $s")
                        onStats("ICE: $s | ${currentRoute.localizedLabel(context)}")
                        if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                            callIceConnected = true
                            cancelIceDisconnectGrace()
                            iceFailedNotifiedForCallId = null
                            if (iceReadyNotifiedForCallId != callId) {
                                iceReadyNotifiedForCallId = callId
                                onIceConnected(callId)
                            }
                        } else if (s == PeerConnection.IceConnectionState.DISCONNECTED) {
                            scheduleIceDisconnectGrace(callId)
                        } else if (s == PeerConnection.IceConnectionState.FAILED) {
                            cancelIceDisconnectGrace()
                            if (iceFailedNotifiedForCallId != callId) {
                                iceFailedNotifiedForCallId = callId
                                onIceFailed(callId)
                            }
                        }
                    }
                    override fun onIceConnectionReceivingChange(b: Boolean) {}
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                    override fun onIceCandidate(c: IceCandidate?) {
                        if (c == null || activeCallId != callId) return
                        onLog("ICE cand: ${SharedHelpers.summarizeIceCandidate(c.sdp)}")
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
                })
                if (conn == null) {
                    onLog("WebRTC: createPeerConnection returned null")
                    closeOnRtc(resetMute = false)
                    return@runOnRtc
                }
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
                        if (desc == null) return
                        runOnRtc {
                            if (pc !== conn || requestedCallId != callId) return@runOnRtc
                            val patched = SessionDescription(desc.type, SharedHelpers.preferOpusFec(desc.description))
                            conn.setLocalDescription(object : SdpObserver {
                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                override fun onSetSuccess() {
                                    runOnRtc {
                                        if (pc !== conn || requestedCallId != callId) return@runOnRtc
                                        sendSignal("webrtc.offer", JSONObject().apply {
                                            put("call_id", callId)
                                            put("sdp", patched.description)
                                            if (extraCopy != null) {
                                                val keys = extraCopy.keys()
                                                while (keys.hasNext()) {
                                                    val k = keys.next()
                                                    if (k != "call_id" && k != "sdp") put(k, extraCopy.get(k))
                                                }
                                            }
                                        })
                                    }
                                }
                                override fun onCreateFailure(e: String?) = onLog("setLocal err: $e")
                                override fun onSetFailure(e: String?) = onLog("setLocal err: $e")
                            }, patched)
                        }
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(e: String?) = onLog("createOffer err: $e")
                    override fun onSetFailure(e: String?) = onLog("offer set err: $e")
                }, offerConstraints)

                onRouteChanged(appliedRoute)
                startStatsLoopOnRtc()
            } catch (t: Throwable) {
                onLog("WebRTC startOffer rollback: ${t.message}")
                closeOnRtc(resetMute = false)
            }
        }
    }

    private fun scheduleIceDisconnectGrace(callId: String) {
        synchronized(disconnectLock) {
            iceDisconnectedRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                if (activeCallId == callId && pc != null) {
                    onIceDisconnectedLong(callId)
                }
            }
            iceDisconnectedRunnable = r
            mainHandler.postDelayed(r, 3_000L)
        }
    }

    private fun cancelIceDisconnectGrace() {
        synchronized(disconnectLock) {
            iceDisconnectedRunnable?.let { mainHandler.removeCallbacks(it) }
            iceDisconnectedRunnable = null
        }
    }

    /** Triggers an in-call WebRTC ICE Restart on the active PeerConnection (optionally swapping ICE servers first). */
    fun restartIce(
        callId: String,
        newIceServers: List<PeerConnection.IceServer>? = null,
        extraOfferFields: JSONObject? = null
    ): Boolean {
        if (activeCallId != callId || pc == null) return false
        val serversCopy = newIceServers?.toList()
        val extraCopy = extraOfferFields?.let { JSONObject(it.toString()) }
        runOnRtc {
            val conn = pc ?: return@runOnRtc
            if (activeCallId != callId) return@runOnRtc
            cancelIceDisconnectGrace()
            iceFailedNotifiedForCallId = null
            remoteDescSet = false
            pendingIce.clear()
            if (!serversCopy.isNullOrEmpty()) {
                val cfg = PeerConnection.RTCConfiguration(serversCopy).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    enableIceGatheringOnAnyAddressPorts = true
                }
                runCatching { conn.setConfiguration(cfg) }
                    .onFailure { onLog("WebRTC ICE restart setConfiguration err: ${it.message}") }
            }
            onLog("WebRTC triggering ICE restart ($callId)...")
            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
            conn.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null) return
                    runOnRtc {
                        if (pc !== conn || activeCallId != callId) return@runOnRtc
                        val patched = SessionDescription(desc.type, SharedHelpers.preferOpusFec(desc.description))
                        conn.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {
                                runOnRtc {
                                    if (pc !== conn || activeCallId != callId) return@runOnRtc
                                    sendSignal("webrtc.offer", JSONObject().apply {
                                        put("call_id", callId)
                                        put("sdp", patched.description)
                                        put("ice_restart", true)
                                        if (extraCopy != null) {
                                            val keys = extraCopy.keys()
                                            while (keys.hasNext()) {
                                                val k = keys.next()
                                                if (k != "call_id" && k != "sdp" && k != "ice_restart") {
                                                    put(k, extraCopy.get(k))
                                                }
                                            }
                                        }
                                    })
                                }
                            }
                            override fun onCreateFailure(e: String?) = onLog("ICE restart setLocal err: $e")
                            override fun onSetFailure(e: String?) = onLog("ICE restart setLocal err: $e")
                        }, patched)
                    }
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(e: String?) = onLog("ICE restart createOffer err: $e")
                override fun onSetFailure(e: String?) = onLog("ICE restart set err: $e")
            }, constraints)
        }
        return true
    }

    fun updateIceServers(servers: List<PeerConnection.IceServer>) {
        val serversCopy = servers.toList()
        runOnRtc {
            val conn = pc ?: return@runOnRtc
            val cfg = PeerConnection.RTCConfiguration(serversCopy).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                enableIceGatheringOnAnyAddressPorts = true
            }
            runCatching { conn.setConfiguration(cfg) }
                .onFailure { onLog("WebRTC setConfiguration err: ${it.message}") }
        }
    }

    fun handleAnswer(sdp: String) {
        runOnRtc {
            val conn = pc ?: return@runOnRtc
            conn.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    runOnRtc {
                        if (pc === conn) flushPendingIceOnRtc(conn)
                    }
                    onLog("WebRTC connected (answer applied)")
                }
                override fun onCreateFailure(e: String?) {}
                override fun onSetFailure(e: String?) = onLog("setRemoteAnswer err: $e")
            }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        }
    }

    fun addIceCandidate(candidate: String, sdpMid: String?, mLineIndex: Int) {
        val ice = IceCandidate(sdpMid, mLineIndex, candidate)
        runOnRtc {
            val conn = pc
            if (conn == null || !remoteDescSet) {
                if (pendingIce.size < 64) pendingIce.add(ice)
            } else {
                conn.addIceCandidate(ice)
            }
        }
    }

    private fun flushPendingIceOnRtc(conn: PeerConnection) {
        remoteDescSet = true
        val queued = pendingIce.toList()
        pendingIce.clear()
        for (ice in queued) conn.addIceCandidate(ice)
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        runOnRtc {
            localTrack?.setEnabled(!muted)
        }
    }

    fun cycleAudioRoute() {
        runOnRtc {
            if (pc == null) return@runOnRtc
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val headset = findHeadsetDevice(am)
            val order = when {
                headset == null -> listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
                Build.VERSION.SDK_INT < 31 && !isBluetoothType(headset.type) ->
                    listOf(AudioRoute.HEADSET, AudioRoute.SPEAKER)
                else -> listOf(AudioRoute.HEADSET, AudioRoute.EARPIECE, AudioRoute.SPEAKER)
            }
            val idx = order.indexOf(currentRoute)
            val next = order[(if (idx >= 0) idx + 1 else 0) % order.size]
            val applied = applyAudioRouteOnRtc(next)
            onRouteChanged(applied)
        }
    }

    private fun applyAudioRouteOnRtc(route: AudioRoute): AudioRoute {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val activeHeadset = if (route == AudioRoute.HEADSET) findHeadsetDevice(am) else null
        var actualRoute = route
        var btActive = activeHeadset != null && isBluetoothType(activeHeadset.type)
        var devName = activeHeadset?.let { cleanDeviceName(it) }
        if (Build.VERSION.SDK_INT >= 31) {
            val commDevices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
            val target = when (route) {
                AudioRoute.HEADSET -> activeHeadset
                AudioRoute.SPEAKER -> commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                AudioRoute.EARPIECE -> commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            if (target != null) {
                val ok = runCatching { am.setCommunicationDevice(target) }.getOrDefault(false)
                if (!ok) {
                    var legacyRecovered = false
                    if (route == AudioRoute.HEADSET && isBluetoothType(target.type)) {
                        callBtScoFailed = true
                        if (profileProvider().legacyBtScoFallback && target.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            @Suppress("DEPRECATION")
                            legacyRecovered = runCatching {
                                am.isSpeakerphoneOn = false
                                am.startBluetoothSco()
                                am.isBluetoothScoOn = true
                                usedLegacyBtScoOnApi31 = true
                                true
                            }.getOrDefault(false)
                            if (legacyRecovered) {
                                onLog("Audio route BT fallback: legacy SCO enabled")
                            }
                        }
                    }
                    if (!legacyRecovered) {
                        if (route == AudioRoute.HEADSET) {
                            actualRoute = AudioRoute.EARPIECE
                            btActive = false
                            devName = null
                            val ear = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                            val earOk = ear != null && runCatching { am.setCommunicationDevice(ear) }.getOrDefault(false)
                            if (!earOk) runCatching { am.clearCommunicationDevice() }
                        } else {
                            val currentDev = runCatching { am.communicationDevice }.getOrNull()
                            actualRoute = routeFromDevice(currentDev)
                            btActive = currentDev != null && isBluetoothType(currentDev.type)
                            devName = if (actualRoute == AudioRoute.HEADSET) currentDev?.let { cleanDeviceName(it) } else null
                        }
                    }
                } else if (usedLegacyBtScoOnApi31 && route != AudioRoute.HEADSET) {
                    @Suppress("DEPRECATION")
                    runCatching {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                    }
                    usedLegacyBtScoOnApi31 = false
                }
                onLog("Audio route: ${actualRoute.label}${devName?.let { " ($it)" } ?: ""} (${target.type}, ok=$ok)")
            } else {
                if (route == AudioRoute.HEADSET) {
                    actualRoute = AudioRoute.EARPIECE
                    btActive = false
                    devName = null
                }
                runCatching { am.clearCommunicationDevice() }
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
                        runCatching {
                            am.isBluetoothScoOn = false
                            am.stopBluetoothSco()
                            am.isSpeakerphoneOn = false
                        }
                    } else {
                        runCatching { am.isSpeakerphoneOn = false }
                        if (activeHeadset.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            runCatching {
                                am.startBluetoothSco()
                                am.isBluetoothScoOn = true
                            }
                        } else {
                            runCatching {
                                am.isBluetoothScoOn = false
                                am.stopBluetoothSco()
                            }
                        }
                    }
                }
                AudioRoute.SPEAKER -> {
                    runCatching {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                        am.isSpeakerphoneOn = true
                    }
                }
                AudioRoute.EARPIECE -> {
                    runCatching {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                        am.isSpeakerphoneOn = false
                    }
                }
            }
            onLog("Audio route (legacy): ${actualRoute.label}")
        }
        currentRoute = actualRoute
        isBluetoothActive = btActive
        currentDeviceName = devName
        updateProximityLockLocked(actualRoute == AudioRoute.EARPIECE)
        return actualRoute
    }

    private fun routeFromDevice(dev: AudioDeviceInfo?): AudioRoute = when {
        dev == null -> AudioRoute.EARPIECE
        dev.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
        isHeadsetType(dev.type) -> AudioRoute.HEADSET
        else -> AudioRoute.EARPIECE
    }

    private fun requestAudioFocus(am: AudioManager) {
        runCatching {
            val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        callAudioFocusLost = true
                        onLog("AudioFocus lost ($focusChange)")
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        runOnRtc {
                            if (pc != null) {
                                runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                                val restored = applyAudioRouteOnRtc(currentRoute)
                                onRouteChanged(restored)
                                onLog("AudioFocus regained -> restored ${restored.label}")
                            }
                        }
                    }
                }
            }
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(listener, mainHandler)
                .setWillPauseWhenDucked(true)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun registerAudioDeviceWatcherOnRtc(am: AudioManager) {
        if (deviceCallback == null) {
            val cb = object : AudioDeviceCallback() {
                private var initialSnapshotIgnored = false

                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (!initialSnapshotIgnored) {
                        initialSnapshotIgnored = true
                        return
                    }
                    val addedHeadset = addedDevices?.any { it.isSink && isHeadsetType(it.type) } == true
                    if (!addedHeadset) return
                    runOnRtc {
                        if (pc != null && findHeadsetDevice(am) != null && currentRoute != AudioRoute.HEADSET) {
                            val next = applyAudioRouteOnRtc(AudioRoute.HEADSET)
                            onRouteChanged(next)
                        }
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    val removedHeadset = removedDevices?.any { it.isSink && isHeadsetType(it.type) } == true
                    if (!removedHeadset) return
                    runOnRtc {
                        if (pc != null && currentRoute == AudioRoute.HEADSET && findHeadsetDevice(am) == null) {
                            val next = applyAudioRouteOnRtc(AudioRoute.EARPIECE)
                            onRouteChanged(next)
                        }
                    }
                }
            }
            deviceCallback = cb
            runCatching { am.registerAudioDeviceCallback(cb, mainHandler) }
                .onFailure { deviceCallback = null }
        }

        if (Build.VERSION.SDK_INT >= 31 && commDeviceListener == null) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                runOnRtc {
                    if (pc == null) return@runOnRtc
                    val nextRoute = routeFromDevice(device)
                    val nextBt = device != null && isBluetoothType(device.type)
                    val nextName = if (nextRoute == AudioRoute.HEADSET) device?.let { cleanDeviceName(it) } else null
                    if (nextRoute != currentRoute || nextBt != isBluetoothActive || nextName != currentDeviceName) {
                        currentRoute = nextRoute
                        isBluetoothActive = nextBt
                        currentDeviceName = nextName
                        updateProximityLockLocked(nextRoute == AudioRoute.EARPIECE)
                        onRouteChanged(nextRoute)
                    }
                }
            }
            runCatching {
                am.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
                commDeviceListener = listener
            }
        } else if (Build.VERSION.SDK_INT < 31 && scoReceiver == null) {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (isInitialStickyBroadcast) return
                    if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                    val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    val prevState = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, -1)
                    runOnRtc {
                        if (pc == null) return@runOnRtc
                        when {
                            state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED &&
                                prevState == AudioManager.SCO_AUDIO_STATE_CONNECTED &&
                                currentRoute == AudioRoute.HEADSET && isBluetoothActive -> {
                                val fallback = if (findWiredOrUsbHeadset(am) != null) AudioRoute.HEADSET else AudioRoute.EARPIECE
                                val next = applyAudioRouteOnRtc(fallback)
                                onRouteChanged(next)
                            }
                            state == AudioManager.SCO_AUDIO_STATE_CONNECTED &&
                                currentRoute == AudioRoute.HEADSET && isBluetoothActive -> {
                                @Suppress("DEPRECATION")
                                runCatching { am.isBluetoothScoOn = true }
                            }
                        }
                    }
                }
            }
            runCatching {
                context.registerReceiver(rx, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
                scoReceiver = rx
            }
        }
    }

    private fun updateProximityLockLocked(enable: Boolean) {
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
        val allowBt = hasBluetoothConnectPermission()
        val dev = findHeadsetDevice(am)
            ?: runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }
                .getOrDefault(emptyList())
                .filter { allowBt || !isBluetoothType(it.type) }
                .let { list -> HEADSET_PRIORITY.firstNotNullOfOrNull { type -> list.firstOrNull { it.type == type } } }
            ?: return null
        val bt = isBluetoothType(dev.type)
        val name = cleanDeviceName(dev) ?: if (bt) "Bluetooth" else "Headset"
        return bt to name
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID

    private fun isHeadsetType(type: Int): Boolean = type in HEADSET_PRIORITY

    private fun cleanDeviceName(dev: AudioDeviceInfo): String? =
        runCatching { dev.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()

    private fun findWiredOrUsbHeadset(am: AudioManager): AudioDeviceInfo? {
        val devices = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        return HEADSET_PRIORITY
            .filter { !isBluetoothType(it) }
            .firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
    }

    private fun findHeadsetDevice(am: AudioManager): AudioDeviceInfo? {
        val allowBt = hasBluetoothConnectPermission()
        val devices = if (Build.VERSION.SDK_INT >= 31) {
            runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        } else {
            runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        }.filter { allowBt || !isBluetoothType(it.type) }
        return HEADSET_PRIORITY.firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
    }

    companion object {
        private val HEADSET_PRIORITY = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        )
    }

    private fun startStatsLoopOnRtc() {
        stopStatsLoopOnRtc()
        var prevRecv = -1L
        var prevLost = -1L
        var prevBytes = -1L
        var prevSampleMs = 0L
        var prevPairId: String? = null
        var prevPairBytes = -1L
        val r = object : Runnable {
            override fun run() {
                runOnRtc {
                    if (statsRunnable !== this) return@runOnRtc
                    val conn = pc ?: return@runOnRtc
                    conn.getStats { report ->
                        if (pc !== conn || statsRunnable !== this) return@getStats
                        var rttMs: Int? = null
                        var pathLabel: String? = null
                        var lossPct: Double? = null
                        var kbps: Int? = null
                        val nowMs = SharedHelpers.monoMs()
                        val selectedPairId = report.statsMap.values
                            .firstOrNull { it.type == "transport" }
                            ?.members?.get("selectedCandidatePairId") as? String
                        val selectedPair = selectedPairId?.let { report.statsMap[it] }
                            ?: report.statsMap.values.firstOrNull {
                                it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true
                            }
                            ?: report.statsMap.values.firstOrNull {
                                it.type == "candidate-pair" && it.members["state"] == "succeeded"
                            }
                        if (selectedPair != null) {
                            val pairId = selectedPair.id ?: selectedPairId
                            val v = selectedPair.members["currentRoundTripTime"] as? Double
                            if (v != null) rttMs = (v * 1000).toInt()
                            val localId = selectedPair.members["localCandidateId"] as? String
                            val remoteId = selectedPair.members["remoteCandidateId"] as? String
                            val localCand = localId?.let { report.statsMap[it] }
                            val localType = localCand?.members?.get("candidateType") as? String
                            val remoteType = remoteId?.let { report.statsMap[it]?.members?.get("candidateType") as? String }
                            val isRelay = localType == "relay" || remoteType == "relay"
                            val localUrl = if (isRelay) localCand?.members?.get("url") as? String else null
                            pathLabel = when {
                                isRelay -> runCatching { resolveTurnDisplayTitle(localUrl) }.getOrNull()
                                    ?.takeIf { it.isNotBlank() } ?: "TURN"
                                localType != null || remoteType != null -> "P2P"
                                else -> null
                            }
                            if (isRelay && pairId != null) {
                                val sent = (selectedPair.members["bytesSent"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                val recv = (selectedPair.members["bytesReceived"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                val pairBytes = sent + recv
                                val delta = when {
                                    prevPairId != pairId -> pairBytes
                                    prevPairBytes >= 0L && pairBytes > prevPairBytes -> pairBytes - prevPairBytes
                                    else -> 0L
                                }
                                if (delta > 0L) {
                                    runCatching { onRelayBytesDelta(localUrl, delta) }
                                }
                                prevPairId = pairId
                                prevPairBytes = pairBytes
                            } else {
                                prevPairId = pairId
                                prevPairBytes = -1L
                            }
                        } else {
                            prevPairId = null
                            prevPairBytes = -1L
                        }
                        for (stat in report.statsMap.values) {
                            if (stat.type == "inbound-rtp" && stat.members["kind"] == "audio") {
                                val recv = (stat.members["packetsReceived"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                val lost = (stat.members["packetsLost"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                val bytes = (stat.members["bytesReceived"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                lastInboundPackets = recv
                                (stat.members["audioLevel"] as? Number)?.toDouble()?.let { lvl ->
                                    if (lvl > maxInboundAudioLevel) maxInboundAudioLevel = lvl
                                }
                                if (prevRecv >= 0L && prevSampleMs > 0L) {
                                    val dRecv = (recv - prevRecv).coerceAtLeast(0L)
                                    val dLost = (lost - prevLost).coerceAtLeast(0L)
                                    if (dRecv + dLost > 0L) {
                                        lossPct = (dLost * 100.0) / (dRecv + dLost)
                                    }
                                    val dtMs = (nowMs - prevSampleMs).coerceAtLeast(1L)
                                    val dBytes = (bytes - prevBytes).coerceAtLeast(0L)
                                    kbps = ((dBytes * 8L) / dtMs).toInt()
                                } else if (recv + lost > 0L) {
                                    lossPct = (lost * 100.0) / (recv + lost)
                                }
                                prevRecv = recv
                                prevLost = lost
                                prevBytes = bytes
                                prevSampleMs = nowMs
                            } else if (stat.type == "outbound-rtp" && stat.members["kind"] == "audio") {
                                val sentPkts = (stat.members["packetsSent"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                lastOutboundPackets = sentPkts
                            } else if (stat.type == "media-source" && stat.members["kind"] == "audio") {
                                (stat.members["audioLevel"] as? Number)?.toDouble()?.let { lvl ->
                                    if (lvl > maxOutboundAudioLevel) maxOutboundAudioLevel = lvl
                                }
                            }
                        }
                        if (pc !== conn || statsRunnable !== this) return@getStats
                        val chTitle = activeChannelTitleProvider()
                        onMetrics(
                            ClientLogic.CallMetricsSnapshot(
                                channelTitle = chTitle,
                                pathLabel = pathLabel,
                                rttMs = rttMs,
                                lossPct = lossPct,
                                kbps = kbps,
                                routeLabel = currentRoute.label
                            )
                        )
                        onStats(
                            ClientLogic.formatCallMetrics(
                                channelTitle = chTitle,
                                pathLabel = pathLabel,
                                rttMs = rttMs,
                                lossPct = lossPct,
                                kbps = kbps,
                                routeLabel = currentRoute.label
                            )
                        )
                    }
                    mainHandler.postDelayed(this, 2000)
                }
            }
        }
        statsRunnable = r
        mainHandler.postDelayed(r, 2000)
    }

    private fun stopStatsLoopOnRtc() {
        statsRunnable?.let { mainHandler.removeCallbacks(it) }
        statsRunnable = null
    }

    fun close() {
        requestedCallId = null
        activeCallId = null
        isMuted = false
        runOnRtc { closeOnRtc(resetMute = true) }
    }

    private fun closeOnRtc(resetMute: Boolean) {
        cancelIceDisconnectGrace()
        stopStatsLoopOnRtc()
        activeCallId = null
        iceReadyNotifiedForCallId = null
        iceFailedNotifiedForCallId = null
        if (resetMute) isMuted = false
        remoteDescSet = false
        pendingIce.clear()
        updateProximityLockLocked(false)
        val oldPc = pc; pc = null
        val oldTrack = localTrack; localTrack = null
        val oldSource = audioSource; audioSource = null
        currentRoute = AudioRoute.EARPIECE
        currentDeviceName = null
        isBluetoothActive = false
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            deviceCallback?.let { runCatching { am.unregisterAudioDeviceCallback(it) } }
            deviceCallback = null
            if (Build.VERSION.SDK_INT >= 31) {
                commDeviceListener?.let { runCatching { am.removeOnCommunicationDeviceChangedListener(it) } }
                commDeviceListener = null
            } else {
                scoReceiver?.let { runCatching { context.unregisterReceiver(it) } }
                scoReceiver = null
            }
            focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
            focusRequest = null
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching { am.clearCommunicationDevice() }
                if (usedLegacyBtScoOnApi31) {
                    @Suppress("DEPRECATION")
                    runCatching {
                        am.isBluetoothScoOn = false
                        am.stopBluetoothSco()
                    }
                    usedLegacyBtScoOnApi31 = false
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                    am.isSpeakerphoneOn = false
                }
            }
            runCatching { am.mode = AudioManager.MODE_NORMAL }
        }
        runCatching { oldPc?.close(); oldPc?.dispose() }
        runCatching { oldTrack?.dispose() }
        runCatching { oldSource?.dispose() }
    }

    fun release() {
        requestedCallId = null
        released = true
        runCatching {
            rtcExecutor.submit {
                closeOnRtc(resetMute = true)
                val oldAdm = adm; adm = null
                val oldFactory = factory; factory = null
                runCatching { oldAdm?.release() }
                runCatching { oldFactory?.dispose() }
            }.get(2, TimeUnit.SECONDS)
        }
        rtcExecutor.shutdownNow()
    }
}
