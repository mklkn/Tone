package ru.gsmbridge.app

import android.content.Context
import android.media.MediaRecorder
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack as RtcAudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.DataChannel
import org.webrtc.ExternalAudioProcessingFactory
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sin

/**
 * Pure-Kotlin PCM echo & 3-beep synthesizer used by [DiagEchoBridge].
 * Buffers incoming client voice PCM with a ~400ms delay so the user can clearly test their
 * microphone and full WebRTC transport without touching GSM or playing audio on the server phone.
 */
internal class EchoPcmEngine(
    private val playIntroBeeps: Boolean,
    private val sampleRateHz: Int = 16_000,
    delayMs: Int = 400,
    startArmed: Boolean = true,
    leadInSilenceMs: Int = 0
) {
    private val lock = Any()
    private val delaySamples = (sampleRateHz * delayMs) / 1000
    private val capacity = delaySamples * 4
    private val ring = ShortArray(capacity)
    private var writePos = 0
    private var readPos = 0
    private var buffered = 0
    private var primingComplete = false
    private var introCursor = 0
    @Volatile private var armed: Boolean = startArmed

    // Optional short silence after ICE connects + 3 crisp 880 Hz beeps (320ms on, 280ms pause).
    private val introSamples: ShortArray = if (playIntroBeeps) {
        val leadSamples = (sampleRateHz * leadInSilenceMs.coerceAtLeast(0)) / 1000
        val beeps = buildIntroBeeps(sampleRateHz, freqHz = 880.0, beeps = 3, toneMs = 320, gapMs = 280)
        if (leadSamples > 0) ShortArray(leadSamples) + beeps else beeps
    } else {
        ShortArray(0)
    }

    /** Starts intro beeps / echo output once WebRTC ICE is connected so beeps are not lost during handshake. */
    fun arm() {
        armed = true
    }

    fun isIntroFinished(): Boolean = synchronized(lock) { introCursor >= introSamples.size }

    /** Feeds decoded remote PCM16 frames from [AudioTrackSink] (handles arbitrary rate/channels). */
    fun pushRemotePcm(
        data: ByteBuffer,
        bitsPerSample: Int,
        srcSampleRate: Int,
        channels: Int,
        frames: Int
    ) {
        if (bitsPerSample != 16 || srcSampleRate <= 0 || channels <= 0 || frames <= 0) return
        val dup = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val totalShorts = frames * channels
        if (dup.remaining() < totalShorts * 2) return
        val mono = ShortArray(frames)
        for (i in 0 until frames) {
            var sum = 0
            for (ch in 0 until channels) sum += dup.short.toInt()
            mono[i] = (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val resampled = if (srcSampleRate == sampleRateHz) {
            mono
        } else {
            val outLen = ((frames.toLong() * sampleRateHz) / srcSampleRate).toInt().coerceAtLeast(1)
            ShortArray(outLen) { i ->
                val srcIdx = ((i.toLong() * frames) / outLen).toInt().coerceIn(0, frames - 1)
                mono[srcIdx]
            }
        }
        synchronized(lock) {
            // Do not buffer remote mic while waiting for ICE or while intro beeps are still playing
            if (!armed || introCursor < introSamples.size) return
            for (s in resampled) {
                ring[writePos] = s
                writePos = (writePos + 1) % capacity
                if (buffered < capacity) {
                    buffered++
                } else {
                    readPos = (readPos + 1) % capacity
                }
            }
            if (buffered >= delaySamples) primingComplete = true
        }
    }

    /** Generates [dstFrames] mono PCM16 samples at [dstSampleRate] (silence if not armed yet). */
    private fun nextMonoSamples(dstFrames: Int, dstSampleRate: Int): ShortArray {
        val outMono = ShortArray(dstFrames)
        if (!armed || dstFrames <= 0) return outMono
        val srcFrames = if (dstSampleRate > 0 && dstSampleRate != sampleRateHz) {
            ((dstFrames.toLong() * sampleRateHz) / dstSampleRate).toInt().coerceAtLeast(1)
        } else {
            dstFrames
        }
        val srcMono = ShortArray(srcFrames)
        synchronized(lock) {
            for (i in 0 until srcFrames) {
                srcMono[i] = when {
                    introCursor < introSamples.size -> introSamples[introCursor++]
                    primingComplete && buffered > 0 -> {
                        val s = ring[readPos]
                        readPos = (readPos + 1) % capacity
                        buffered--
                        s
                    }
                    else -> 0
                }
            }
        }
        for (i in 0 until dstFrames) {
            outMono[i] = if (srcFrames == dstFrames) {
                srcMono[i]
            } else {
                srcMono[((i.toLong() * srcFrames) / dstFrames).toInt().coerceIn(0, srcFrames - 1)]
            }
        }
        return outMono
    }

    /**
     * Overwrites WebRTC APM [ExternalAudioProcessingFactory.AudioProcessing.process] capture buffer
     * in-place so the server microphone is 100% replaced by intro beeps + client echo before Opus encoding.
     * Supports PCM16 full-band, PCM16 split-band, and Float32 planar/interleaved buffers.
     */
    fun fillApmCaptureBuffer(
        buffer: ByteBuffer,
        numBands: Int,
        numFrames: Int,
        numChannels: Int,
        sampleRateHz: Int
    ) {
        val cap = buffer.capacity()
        if (cap <= 0 || numFrames <= 0) return
        val ch = numChannels.coerceAtLeast(1)
        val bands = numBands.coerceAtLeast(1)
        val dup = buffer.duplicate().order(ByteOrder.nativeOrder())
        dup.clear()

        // First wipe the entire buffer so zero server-mic audio can ever bleed through in any band/tail.
        zeroByteBuffer(dup)
        dup.clear()

        val fullBandShorts = numFrames * ch
        val splitBandShorts = bands * numFrames * ch
        val effectiveRate = if (sampleRateHz > 0) sampleRateHz else numFrames * 100

        when {
            // Case 1: Full-band PCM16 (e.g. 16kHz -> 160*1*2=320B, 48kHz -> 480*1*2=960B)
            cap == fullBandShorts * 2 -> {
                val mono = nextMonoSamples(numFrames, effectiveRate)
                for (i in 0 until numFrames) {
                    val s = mono[i]
                    for (c in 0 until ch) dup.putShort(s)
                }
            }
            // Case 3a: Full-band Float32 (checked before split-band PCM16 to disambiguate 32kHz numBands==2)
            cap == fullBandShorts * 4 && (bands == 1 || numFrames == effectiveRate / 100) -> {
                val mono = nextMonoSamples(numFrames, effectiveRate)
                for (i in 0 until numFrames) {
                    val f = mono[i].toFloat()
                    for (c in 0 until ch) dup.putFloat(f)
                }
            }
            // Case 2: Split-band PCM16 (band 0 = 0..8kHz baseband at numFrames*100 Hz; bands 1..N stay zero)
            bands > 1 && cap == splitBandShorts * 2 -> {
                val bandRate = (effectiveRate / bands).coerceAtLeast(8_000)
                val mono = nextMonoSamples(numFrames, bandRate)
                for (i in 0 until numFrames) {
                    val s = mono[i]
                    for (c in 0 until ch) dup.putShort(s)
                }
            }
            // Case 3b: Float32 (WebRTC AudioBuffer S16-scaled float [-32768f, 32767f])
            cap == fullBandShorts * 4 || (bands > 1 && cap == splitBandShorts * 4) -> {
                val isSplit = bands > 1 && cap == splitBandShorts * 4
                val rate = if (isSplit) (effectiveRate / bands).coerceAtLeast(8_000) else effectiveRate
                val mono = nextMonoSamples(numFrames, rate)
                for (i in 0 until numFrames) {
                    val f = mono[i].toFloat()
                    for (c in 0 until ch) dup.putFloat(f)
                }
            }
            // Fallback: treat remaining bytes as PCM16
            else -> {
                val frames = (cap / 2) / ch
                if (frames > 0) {
                    val mono = nextMonoSamples(frames, effectiveRate)
                    for (i in 0 until frames) {
                        val s = mono[i]
                        for (c in 0 until ch) dup.putShort(s)
                    }
                }
            }
        }
    }

    companion object {
        private val ZERO_CHUNK = ByteArray(2048)

        internal fun zeroByteBuffer(buf: ByteBuffer) {
            val dup = buf.duplicate()
            dup.clear()
            while (dup.hasRemaining()) {
                val n = minOf(ZERO_CHUNK.size, dup.remaining())
                dup.put(ZERO_CHUNK, 0, n)
            }
        }

        internal fun buildIntroBeeps(
            sampleRate: Int,
            freqHz: Double,
            beeps: Int,
            toneMs: Int,
            gapMs: Int
        ): ShortArray {
            val tone = (sampleRate * toneMs) / 1000
            val gap = (sampleRate * gapMs) / 1000
            val fade = minOf(320, tone / 4).coerceAtLeast(1)
            val out = ShortArray((tone + gap) * beeps)
            var idx = 0
            for (b in 0 until beeps) {
                for (i in 0 until tone) {
                    val env = when {
                        i < fade -> i.toDouble() / fade
                        i > tone - fade -> (tone - i).toDouble() / fade
                        else -> 1.0
                    }
                    out[idx++] = (sin(2.0 * Math.PI * freqHz * i / sampleRate) * 14000.0 * env)
                        .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                idx += gap
            }
            return out
        }
    }
}

/**
 * Isolated diagnostic WebRTC echo bridge for Tone Server.
 * Never touches GSM/TelecomManager and mutes server speaker completely; streams 3 intro beeps
 * (for incoming test) followed by ~400ms delayed voice loopback back to Tone Client via native
 * [ExternalAudioProcessingFactory] (since JavaAudioDeviceModule.setAudioRecordDataCallback is a
 * no-op in stream-webrtc-android:1.3.10).
 *
 * Kept as a process-level singleton via [acquire] so restarting BridgeService never leaks native
 * WebRTC factories or overwrites the global native APM singleton.
 */
class DiagEchoBridge private constructor(
    private val context: Context
) {
    @Volatile private var sendSignal: (type: String, payload: JSONObject) -> Unit = { _, _ -> }
    @Volatile private var onLog: (String) -> Unit = {}
    @Volatile private var onIceConnected: (callId: String) -> Unit = {}

    private val lifecycleLock = Any()
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var apm: ExternalAudioProcessingFactory? = null
    @Volatile private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localTrack: RtcAudioTrack? = null
    private var remoteTrack: RtcAudioTrack? = null
    private var remoteSink: AudioTrackSink? = null
    @Volatile private var engine: EchoPcmEngine? = null
    private val iceLock = Any()
    private val pendingIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteDescSet = false
    @Volatile private var iceNotifiedForCallId: String? = null
    @Volatile var activeCallId: String? = null
        private set

    fun setCallbacks(
        sendSignal: (type: String, payload: JSONObject) -> Unit,
        onLog: (String) -> Unit,
        onIceConnected: (callId: String) -> Unit
    ) {
        this.sendSignal = sendSignal
        this.onLog = onLog
        this.onIceConnected = onIceConnected
    }

    fun clearCallbacks() {
        sendSignal = { _, _ -> }
        onLog = {}
        onIceConnected = {}
    }

    companion object {
        @Volatile private var singleton: DiagEchoBridge? = null

        fun acquire(
            context: Context,
            sendSignal: (type: String, payload: JSONObject) -> Unit,
            onLog: (String) -> Unit,
            onIceConnected: (callId: String) -> Unit
        ): DiagEchoBridge {
            val inst = singleton ?: synchronized(this) {
                singleton ?: DiagEchoBridge(context.applicationContext).also { singleton = it }
            }
            inst.setCallbacks(sendSignal, onLog, onIceConnected)
            return inst
        }
    }

    fun hasActivePeerFor(callId: String): Boolean = synchronized(this) { activeCallId == callId && pc != null }

    @Synchronized
    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val createdApm = ExternalAudioProcessingFactory()
        createdApm.setCapturePostProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
            @Volatile private var rateHz = 16_000
            @Volatile private var channels = 1
            @Volatile private var loggedForEngine: EchoPcmEngine? = null

            override fun initialize(sampleRateHz: Int, numChannels: Int) {
                rateHz = sampleRateHz.coerceAtLeast(8_000)
                channels = numChannels.coerceAtLeast(1)
            }

            override fun reset(newRate: Int) {
                if (newRate > 0) rateHz = newRate
            }

            override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                val cur = engine
                if (cur == null) {
                    runCatching { EchoPcmEngine.zeroByteBuffer(buffer) }
                    return
                }
                runCatching {
                    if (loggedForEngine !== cur) {
                        loggedForEngine = cur
                        onLog("Diag APM capture active: ${rateHz}Hz ch=$channels bands=$numBands frames=$numFrames cap=${buffer.capacity()}B")
                    }
                    cur.fillApmCaptureBuffer(buffer, numBands, numFrames, channels, rateHz)
                }
            }
        })
        createdApm.setRenderPreProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
            override fun initialize(sampleRateHz: Int, numChannels: Int) {}
            override fun reset(newRate: Int) {}
            override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                if (engine == null) return
                runCatching {
                    // Double guard: keep server phone speaker silent while AudioTrackSink still gets full-volume client voice.
                    EchoPcmEngine.zeroByteBuffer(buffer)
                }
            }
        })
        createdApm.setBypassFlagForCapturePost(true)
        createdApm.setBypassFlagForRenderPre(true)
        apm = createdApm

        val createdAdm = JavaAudioDeviceModule.builder(context)
            .setInputSampleRate(16_000)
            .setOutputSampleRate(16_000)
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()
        // Never play client's audio out of the headless server's speaker or capture live room mic
        createdAdm.setSpeakerMute(true)
        createdAdm.setMicrophoneMute(true)
        adm = createdAdm

        val createdFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(createdAdm)
            .setAudioProcessingFactory(createdApm)
            .createPeerConnectionFactory()
        factory = createdFactory
        return createdFactory
    }

    fun handleOffer(
        callId: String,
        sdp: String,
        iceServers: List<PeerConnection.IceServer>,
        playIntroBeeps: Boolean
    ) {
        synchronized(lifecycleLock) {
            closeLocked()
            synchronized(this) {
                activeCallId = callId
                iceNotifiedForCallId = null
            }
            val echoEngine = EchoPcmEngine(
                playIntroBeeps = playIntroBeeps,
                sampleRateHz = 16_000,
                delayMs = 400,
                startArmed = false,
                leadInSilenceMs = if (playIntroBeeps) 150 else 0
            )
            val createdFactory = ensureFactory()
            engine = echoEngine
            runCatching {
                apm?.setBypassFlagForCapturePost(false)
                apm?.setBypassFlagForRenderPre(false)
            }

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                enableIceGatheringOnAnyAddressPorts = true
            }
            val createdConnRef = AtomicReference<PeerConnection?>(null)
            val conn = createdFactory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    onLog("Diag WebRTC ICE: $s")
                    if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                        val createdConn = createdConnRef.get()
                        val shouldNotify = synchronized(this@DiagEchoBridge) {
                            if (activeCallId == callId && iceNotifiedForCallId != callId && (createdConn == null || pc === createdConn)) {
                                iceNotifiedForCallId = callId
                                true
                            } else false
                        }
                        if (shouldNotify) {
                            engine?.arm()
                            onIceConnected(callId)
                        }
                    }
                }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(c: IceCandidate?) {
                    val createdConn = createdConnRef.get()
                    if (c == null || activeCallId != callId || (createdConn != null && pc !== createdConn)) return
                    onLog("Diag WebRTC ICE cand: ${SharedHelpers.summarizeIceCandidate(c.sdp)}")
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
                    val tr = t?.receiver?.track() as? RtcAudioTrack ?: return
                    if (tr.kind() != MediaStreamTrack.AUDIO_TRACK_KIND) return
                    // Do NOT call tr.setVolume(0.0): that zeroes samples before AudioTrackSink; speaker is muted via ADM + renderPreProcessing.
                    val sink = AudioTrackSink { audioData, bitsPerSample, sampleRate, channels, frames, _ ->
                        engine?.pushRemotePcm(audioData, bitsPerSample, sampleRate, channels, frames)
                    }
                    val createdConn = createdConnRef.get()
                    val attached = synchronized(this@DiagEchoBridge) {
                        if (activeCallId != callId || (createdConn != null && pc !== createdConn)) return@synchronized false
                        remoteSink?.let { prev -> runCatching { remoteTrack?.removeSink(prev) } }
                        remoteTrack = tr
                        remoteSink = sink
                        runCatching { tr.addSink(sink) }
                        true
                    }
                    if (attached) onLog("Diag WebRTC echo sink attached")
                }
            }) ?: run {
                onLog("Diag WebRTC: createPeerConnection returned null")
                closeLocked()
                return
            }
            synchronized(this) {
                createdConnRef.set(conn)
                pc = conn
            }

            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            }
            val src = createdFactory.createAudioSource(constraints)
            val track = createdFactory.createAudioTrack("tone-diag-echo", src)
            synchronized(this) {
                audioSource = src
                localTrack = track
            }
            conn.addTrack(track, listOf("tone-diag-stream"))

            conn.setRemoteDescription(simpleSdpObserver("setRemoteOffer") {
                synchronized(this@DiagEchoBridge) {
                    if (pc !== conn) return@simpleSdpObserver
                    flushPendingIce(conn)
                    conn.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) return
                            synchronized(this@DiagEchoBridge) {
                                if (pc !== conn) return
                                val patched = SessionDescription(desc.type, SharedHelpers.preferOpusFec(desc.description))
                                conn.setLocalDescription(simpleSdpObserver("setLocalAnswer") {
                                    val stillCurrent = synchronized(this@DiagEchoBridge) { pc === conn }
                                    if (!stillCurrent) return@simpleSdpObserver
                                    sendSignal("webrtc.answer", JSONObject().apply {
                                        put("call_id", callId)
                                        put("sdp", patched.description)
                                    })
                                }, patched)
                            }
                        }
                        override fun onSetSuccess() {}
                        override fun onCreateFailure(e: String?) = onLog("Diag WebRTC createAnswer fail: $e")
                        override fun onSetFailure(e: String?) = onLog("Diag WebRTC set fail: $e")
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

    fun close() {
        synchronized(lifecycleLock) {
            closeLocked()
        }
    }

    private fun closeLocked() {
        val oldPc: PeerConnection?
        val oldTrack: RtcAudioTrack?
        val oldSource: AudioSource?
        val oldRemoteTrack: RtcAudioTrack?
        val oldRemoteSink: AudioTrackSink?
        synchronized(this) {
            activeCallId = null
            iceNotifiedForCallId = null
            synchronized(iceLock) {
                remoteDescSet = false
                pendingIce.clear()
            }
            oldRemoteSink = remoteSink
            oldRemoteTrack = remoteTrack
            remoteSink = null
            remoteTrack = null
            oldPc = pc
            pc = null
            oldTrack = localTrack
            localTrack = null
            oldSource = audioSource
            audioSource = null
        }
        oldRemoteSink?.let { sink -> runCatching { oldRemoteTrack?.removeSink(sink) } }
        // Close and dispose PeerConnection BEFORE clearing engine/APM bypass so live room mic cannot leak during teardown.
        runCatching { oldPc?.close() }
        runCatching { oldPc?.dispose() }
        runCatching { oldTrack?.dispose() }
        runCatching { oldSource?.dispose() }
        engine = null
        runCatching {
            apm?.setBypassFlagForCapturePost(true)
            apm?.setBypassFlagForRenderPre(true)
        }
        // Intentionally keep adm, factory, and ExternalAudioProcessingFactory alive for process lifetime:
        // ExternalAudioProcessingFactory wraps a global native APM singleton whose destroy() triggers SIGSEGV/SIGABRT.
    }

    private fun simpleSdpObserver(tag: String, onSet: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(e: String?) = onLog("Diag WebRTC $tag create err: $e")
        override fun onSetFailure(e: String?) = onLog("Diag WebRTC $tag set err: $e")
    }
}
