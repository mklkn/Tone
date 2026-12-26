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
import ru.gsmbridge.shared.SharedHelpers
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private val onRouteChanged: (AudioRoute) -> Unit = {},
    private val onIceConnected: (callId: String) -> Unit = {},
    private val onIceFailed: (callId: String) -> Unit = {}
) {
    private val rtcExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "client-webrtc").apply { isDaemon = true }
    }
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
    private val handler = Handler(Looper.getMainLooper())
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

    private fun runOnRtc(block: () -> Unit) {
        if (released || rtcExecutor.isShutdown) return
        runCatching {
            rtcExecutor.execute {
                if (!released) runCatching(block).onFailure { onLog("WebRTC err: ${it.message}") }
            }
        }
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
            }

            activeCallId = callId
            iceReadyNotifiedForCallId = null
            iceFailedNotifiedForCallId = null
            requestAudioFocus(am)
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            registerAudioDeviceWatcherOnRtc(am)
            // Auto-pick connected Bluetooth/BLE/USB/wired headset if present, else earpiece.
            val initial = if (findHeadsetDevice(am) != null) AudioRoute.HEADSET else AudioRoute.EARPIECE
            val appliedRoute = applyAudioRouteOnRtc(initial)

            ensureFactory()
            val f = factory
            val conn = f?.createPeerConnection(cfg, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    if (activeCallId != callId) return
                    onLog("ICE: $s")
                    onStats("ICE: $s | ${currentRoute.label}")
                    if ((s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) &&
                        iceReadyNotifiedForCallId != callId
                    ) {
                        iceReadyNotifiedForCallId = callId
                        onIceConnected(callId)
                    } else if (s == PeerConnection.IceConnectionState.FAILED &&
                        iceFailedNotifiedForCallId != callId
                    ) {
                        iceFailedNotifiedForCallId = callId
                        onIceFailed(callId)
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
        }
    }

    fun updateIceServers(servers: List<PeerConnection.IceServer>) {
        val serversCopy = servers.toList()
        runOnRtc {
            val conn = pc ?: return@runOnRtc
            val cfg = PeerConnection.RTCConfiguration(serversCopy).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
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
            runCatching { am.registerAudioDeviceCallback(cb, handler) }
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
                    if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                    val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    runOnRtc {
                        if (pc == null) return@runOnRtc
                        when {
                            state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED &&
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
        val r = object : Runnable {
            override fun run() {
                runOnRtc {
                    if (statsRunnable !== this) return@runOnRtc
                    val conn = pc ?: return@runOnRtc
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
                                val recv = (stat.members["packetsReceived"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                val lost = (stat.members["packetsLost"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                                if (recv > 0L) loss = "${"%.1f".format(lost * 100.0 / (recv + lost))}%"
                            }
                        }
                        onStats("RTT: $rtt | Loss: $loss | Jitter: $jitter | ${currentRoute.label}")
                    }
                    handler.postDelayed(this, 2000)
                }
            }
        }
        statsRunnable = r
        handler.postDelayed(r, 2000)
    }

    private fun stopStatsLoopOnRtc() {
        statsRunnable?.let { handler.removeCallbacks(it) }
        statsRunnable = null
    }

    fun close() {
        requestedCallId = null
        activeCallId = null
        isMuted = false
        runOnRtc { closeOnRtc(resetMute = true) }
    }

    private fun closeOnRtc(resetMute: Boolean) {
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
