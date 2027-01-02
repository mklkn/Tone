package ru.gsmbridge.client

import android.content.Context
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import ru.gsmbridge.shared.ApkDeltaCodec
import ru.gsmbridge.shared.SharedHelpers
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-channel manual server OTA uploader (DataChannel-First):
 * 1. For Cloudflare / VPS / Tone Relay+TURN: prepares a clean relay socket, opens a WebRTC DataChannel
 *    (DTLS/SCTP over UDP/TURN) FIRST (~2.5 KB signaling, zero 16 KB TSPU cutoff!), requests the server's
 *    FastCDC manifest INSIDE the open DataChannel, computes FastCDC delta+gzip, and streams the binary
 *    payload over the same DataChannel at full UDP speed.
 * 2. For Tone Relay without TURN (explicit user opt-in) or VPS fallback: streams flow-controlled E2E chunks.
 */
internal object OtaDataChannelSender {

    private const val DC_CHUNK_BYTES = 16 * 1024
    // Cap SCTP send queue at 128 KB so TURN relays / mobile NATs never choke on an initial burst.
    private const val DC_MAX_BUFFERED_BYTES = 128L * 1024L
    private const val DC_OPEN_TIMEOUT_MS = 14_000L
    private const val DC_MANIFEST_TIMEOUT_MS = 8_000L
    private const val DC_BACKPRESSURE_STALL_MS = 12_000L
    private const val DC_BACKPRESSURE_TOTAL_MS = 30_000L
    private const val DC_RESULT_TIMEOUT_MS = 60_000L

    internal fun shouldRetryDataChannelError(err: String): Boolean = err in setOf(
        "dc_open_timeout",
        "ice_failed",
        "offer_send_failed",
        "dc_backpressure_timeout",
        "dc_closed_mid_transfer",
        "dc_chunk_send_failed",
        "dc_eof_send_failed"
    )

    fun pushViaActiveRelay(
        context: Context,
        svc: ClientService,
        apkFile: File,
        sha256: String,
        workDir: File,
        allowSlowE2eFallback: Boolean = false,
        onTransferInfo: (mode: String, wireBytes: Long, fullBytes: Long) -> Unit,
        onProgress: (percent: Int) -> Unit
    ): AppUpdater.PushSummary {
        val mode = svc.prefs.connectionMode
        val fullBytes = apkFile.length()
        val deltaTmp = File(workDir, "tone-relay-delta.gz")
        val gzipTmp = File(workDir, "tone-relay-full.gz")
        try {
            val canUseDataChannel = mode != "mqtt" || !ClientService.isToneRelayCallBlocked(svc.prefs)
            if (canUseDataChannel) {
                try {
                    svc.prepareForRelayOta()
                    var dcResult = runCatching {
                        sendOverDataChannelFirst(
                            context = context,
                            svc = svc,
                            apkFile = apkFile,
                            apkSha256 = sha256,
                            deltaTmp = deltaTmp,
                            gzipTmp = gzipTmp,
                            batchIndex = 0,
                            onTransferInfo = onTransferInfo,
                            onProgress = onProgress
                        )
                    }
                    if (dcResult.isFailure) {
                        val firstErr = dcResult.exceptionOrNull()?.message.orEmpty()
                        if (shouldRetryDataChannelError(firstErr)) {
                            val retryBatch = if (svc.hasOtaSecondaryTurnBatch()) 1 else 0
                            ClientService.onLog?.invoke("OTA DataChannel retrying ($firstErr, turn_batch=$retryBatch)...")
                            svc.prepareForRelayOta(forceRotate = true)
                            dcResult = runCatching {
                                sendOverDataChannelFirst(
                                    context = context,
                                    svc = svc,
                                    apkFile = apkFile,
                                    apkSha256 = sha256,
                                    deltaTmp = deltaTmp,
                                    gzipTmp = gzipTmp,
                                    batchIndex = retryBatch,
                                    onTransferInfo = onTransferInfo,
                                    onProgress = onProgress
                                )
                            }
                        }
                    }
                    if (dcResult.isSuccess) return dcResult.getOrThrow()
                    val err = dcResult.exceptionOrNull()
                    val fallbackAllowed = allowSlowE2eFallback || mode == "vps"
                    if (!fallbackAllowed) throw (err ?: IllegalStateException("ota_dc_failed"))
                    ClientService.onLog?.invoke("OTA DataChannel fallback to E2E chunks (${err?.message ?: "failed"})")
                } finally {
                    svc.finishRelayOta()
                }
            } else if (!allowSlowE2eFallback) {
                error("turn_required_for_fast_ota")
            }

            // Slow E2E chunked path (VPS fallback or explicit Tone Relay without TURN opt-in):
            // Skip 11.5 KB signaling manifest on MQTT to avoid TSPU/broker cutoffs; gzip APK directly.
            var payloadFile = apkFile
            var payloadMode = "raw"
            var isDelta = false
            var isGzip = false
            var baseSha = ""
            if (mode == "vps") {
                val manifest = svc.requestOtaManifestSync(timeoutMs = 8_000L)?.let { ApkDeltaCodec.parseManifest(it) }
                if (manifest != null && manifest.chunks.isNotEmpty()) {
                    val stats = runCatching { ApkDeltaCodec.createDeltaFile(apkFile, manifest.chunks, deltaTmp) }.getOrNull()
                    if (stats != null && deltaTmp.isFile && deltaTmp.length() in 1 until (fullBytes * 85L / 100L)) {
                        payloadFile = deltaTmp
                        payloadMode = "delta+gzip"
                        isDelta = true
                        isGzip = true
                        baseSha = manifest.baseSha256
                    }
                }
            }
            if (!isDelta) {
                val gzLen = runCatching { ApkDeltaCodec.gzipFile(apkFile, gzipTmp) }.getOrDefault(Long.MAX_VALUE)
                if (gzipTmp.isFile && gzLen in 1 until fullBytes) {
                    payloadFile = gzipTmp
                    payloadMode = "gzip"
                    isGzip = true
                }
            }
            val wireBytes = payloadFile.length()
            onTransferInfo("E2E $payloadMode", wireBytes, fullBytes)
            val e2eDetail = sendOverE2eChunks(
                svc = svc,
                mode = mode,
                payloadFile = payloadFile,
                apkSha256 = sha256,
                isDelta = isDelta,
                isGzip = isGzip,
                baseSha = baseSha,
                onProgress = onProgress
            )
            return AppUpdater.PushSummary("e2e+$payloadMode", wireBytes, fullBytes, e2eDetail)
        } finally {
            runCatching { deltaTmp.delete() }
            runCatching { gzipTmp.delete() }
        }
    }

    private fun sendOverDataChannelFirst(
        context: Context,
        svc: ClientService,
        apkFile: File,
        apkSha256: String,
        deltaTmp: File,
        gzipTmp: File,
        batchIndex: Int = 0,
        onTransferInfo: (mode: String, wireBytes: Long, fullBytes: Long) -> Unit,
        onProgress: (percent: Int) -> Unit
    ): AppUpdater.PushSummary {
        val sessionId = UUID.randomUUID().toString()
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "tone-ota-tx").apply { isDaemon = true } }
        val execClosed = AtomicBoolean(false)
        fun safeExec(block: () -> Unit) {
            if (execClosed.get() || exec.isShutdown) return
            runCatching { exec.execute { if (!execClosed.get()) runCatching(block) } }
        }
        val openLatch = CountDownLatch(1)
        val manifestLatch = CountDownLatch(1)
        val resultLatch = CountDownLatch(1)
        val openErr = AtomicReference<String?>(null)
        val manifestJsonRef = AtomicReference<String?>(null)
        val resultRef = AtomicReference<Pair<Boolean, String>?>(null)
        val pcRef = AtomicReference<PeerConnection?>(null)
        val dcRef = AtomicReference<DataChannel?>(null)
        val factoryRef = AtomicReference<PeerConnectionFactory?>(null)
        val remoteDescSet = AtomicBoolean(false)
        val pendingIce = mutableListOf<IceCandidate>()

        val signalHandler: (String, JSONObject) -> Unit = { type, p ->
            if (p.optString("session_id") == sessionId) {
                when (type) {
                    "ota.rtc_answer" -> {
                        val sdp = p.optString("sdp")
                        safeExec {
                            val pc = pcRef.get() ?: return@safeExec
                            pc.setRemoteDescription(object : SdpObserver {
                                override fun onSetSuccess() {
                                    safeExec {
                                        remoteDescSet.set(true)
                                        for (ice in pendingIce) pc.addIceCandidate(ice)
                                        pendingIce.clear()
                                    }
                                }
                                override fun onSetFailure(e: String?) {
                                    openErr.compareAndSet(null, e ?: "remote_desc_fail")
                                    openLatch.countDown()
                                }
                                override fun onCreateSuccess(d: SessionDescription?) {}
                                override fun onCreateFailure(e: String?) {}
                            }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                        }
                    }
                    "ota.rtc_ice" -> {
                        val cand = p.optString("candidate")
                        if (cand.isNotBlank()) {
                            val ice = IceCandidate(
                                p.optString("sdp_mid").ifBlank { null },
                                p.optInt("sdp_m_line_index", 0),
                                cand
                            )
                            safeExec {
                                if (remoteDescSet.get()) pcRef.get()?.addIceCandidate(ice)
                                else if (pendingIce.size < 64) pendingIce.add(ice)
                            }
                        }
                    }
                    "ota.result" -> {
                        val ok = p.optBoolean("ok", false)
                        val detail = p.optString("detail", "error")
                        resultRef.compareAndSet(null, ok to detail)
                        if (!ok) {
                            openErr.compareAndSet(null, detail)
                            openLatch.countDown()
                            manifestLatch.countDown()
                        }
                        resultLatch.countDown()
                    }
                }
            }
        }

        svc.registerOtaSignalListener(sessionId, signalHandler)
        try {
            val iceServers = svc.currentEffectiveIceServers(batchIndex)
            val offerExtras = svc.otaOfferIceExtras(batchIndex)
            val mode = svc.prefs.connectionMode
            safeExec {
                runCatching {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                            .setEnableInternalTracer(false)
                            .createInitializationOptions()
                    )
                }
                val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
                factoryRef.set(factory)
                val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    enableIceGatheringOnAnyAddressPorts = true
                }
                val pc = factory.createPeerConnection(cfg, object : PeerConnection.Observer {
                    override fun onIceCandidate(c: IceCandidate) {
                        if (SharedHelpers.shouldSkipIceCandidateForRelay(mode, c.sdp)) return
                        svc.send("ota.rtc_ice", JSONObject().apply {
                            put("session_id", sessionId)
                            put("candidate", c.sdp)
                            put("sdp_mid", c.sdpMid)
                            put("sdp_m_line_index", c.sdpMLineIndex)
                        })
                    }

                    override fun onIceConnectionChange(st: PeerConnection.IceConnectionState) {
                        if (st == PeerConnection.IceConnectionState.FAILED) {
                            openErr.compareAndSet(null, "ice_failed")
                            openLatch.countDown()
                        }
                    }

                    override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionReceivingChange(b: Boolean) {}
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                    override fun onAddStream(s: MediaStream?) {}
                    override fun onRemoveStream(s: MediaStream?) {}
                    override fun onDataChannel(d: DataChannel?) {}
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
                }) ?: run {
                    openErr.compareAndSet(null, "pc_create_failed")
                    openLatch.countDown()
                    return@safeExec
                }
                pcRef.set(pc)
                val dc = pc.createDataChannel("tone-ota", DataChannel.Init().apply { ordered = true })
                dcRef.set(dc)
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(prev: Long) {}
                    override fun onStateChange() {
                        when (dc.state()) {
                            DataChannel.State.OPEN -> openLatch.countDown()
                            DataChannel.State.CLOSED -> {
                                openErr.compareAndSet(null, "dc_closed")
                                openLatch.countDown()
                                manifestLatch.countDown()
                            }
                            else -> {}
                        }
                    }

                    override fun onMessage(buffer: DataChannel.Buffer) {
                        if (buffer.binary) return
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                        when (obj.optString("type")) {
                            "manifest_resp" -> {
                                if (obj.optBoolean("ok", true)) {
                                    manifestJsonRef.compareAndSet(null, obj.optString("manifest").takeIf { it.isNotBlank() })
                                }
                                manifestLatch.countDown()
                            }
                            "result" -> {
                                resultRef.compareAndSet(null, obj.optBoolean("ok", false) to obj.optString("detail", "error"))
                                resultLatch.countDown()
                            }
                        }
                    }
                })
                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        safeExec {
                            pc.setLocalDescription(object : SdpObserver {
                                override fun onSetSuccess() {
                                    val offerPayload = JSONObject().apply {
                                        put("session_id", sessionId)
                                        put("sdp", desc.description)
                                        val keys = offerExtras.keys()
                                        while (keys.hasNext()) {
                                            val k = keys.next()
                                            put(k, offerExtras.get(k))
                                        }
                                    }
                                    var sent = false
                                    for (attempt in 1..3) {
                                        if (svc.send("ota.rtc_offer", offerPayload)) {
                                            sent = true
                                            break
                                        }
                                        if (attempt < 3) runCatching { Thread.sleep(350L) }
                                    }
                                    ClientService.onLog?.invoke(
                                        "OTA WebRTC offer sent (ok=$sent, mode=$mode, ice=${iceServers.size}, batch=$batchIndex)"
                                    )
                                    if (!sent) {
                                        openErr.compareAndSet(null, "offer_send_failed")
                                        openLatch.countDown()
                                    }
                                }
                                override fun onSetFailure(e: String?) {
                                    openErr.compareAndSet(null, e ?: "local_desc_fail")
                                    openLatch.countDown()
                                }
                                override fun onCreateSuccess(d: SessionDescription?) {}
                                override fun onCreateFailure(e: String?) {}
                            }, desc)
                        }
                    }
                    override fun onCreateFailure(e: String?) {
                        openErr.compareAndSet(null, e ?: "offer_fail")
                        openLatch.countDown()
                    }
                    override fun onSetSuccess() {}
                    override fun onSetFailure(e: String?) {}
                }, MediaConstraints())
            }

            if (!openLatch.await(DC_OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                error("dc_open_timeout")
            }
            val dc = dcRef.get()
            if (openErr.get() != null || dc == null || dc.state() != DataChannel.State.OPEN) {
                error(openErr.get() ?: "dc_not_open")
            }

            // Step 2: Request FastCDC manifest INSIDE the open UDP DataChannel (bypasses 16 KB TSPU completely!)
            val manifestReq = JSONObject().put("type", "manifest_req").toString()
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(manifestReq.toByteArray(Charsets.UTF_8)), false))
            manifestLatch.await(DC_MANIFEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)

            val fullBytes = apkFile.length()
            val manifest = manifestJsonRef.get()?.let { ApkDeltaCodec.parseManifest(it) }
            var payloadFile = apkFile
            var payloadMode = "raw"
            var isDelta = false
            var isGzip = false
            var baseSha = ""
            if (manifest != null && manifest.chunks.isNotEmpty()) {
                val stats = runCatching { ApkDeltaCodec.createDeltaFile(apkFile, manifest.chunks, deltaTmp) }.getOrNull()
                if (stats != null && deltaTmp.isFile && deltaTmp.length() in 1 until (fullBytes * 85L / 100L)) {
                    payloadFile = deltaTmp
                    payloadMode = "delta+gzip"
                    isDelta = true
                    isGzip = true
                    baseSha = manifest.baseSha256
                }
            }
            if (!isDelta) {
                val gzLen = runCatching { ApkDeltaCodec.gzipFile(apkFile, gzipTmp) }.getOrDefault(Long.MAX_VALUE)
                if (gzipTmp.isFile && gzLen in 1 until fullBytes) {
                    payloadFile = gzipTmp
                    payloadMode = "gzip"
                    isGzip = true
                }
            }

            val wireBytes = payloadFile.length().coerceAtLeast(1L)
            onTransferInfo("WebRTC $payloadMode", wireBytes, fullBytes)

            val beginJson = JSONObject().apply {
                put("type", "begin")
                put("size", wireBytes)
                put("sha256", apkSha256)
                put("delta", isDelta)
                put("gzip", isGzip)
                if (baseSha.isNotBlank()) put("base_sha256", baseSha)
            }.toString()
            if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(beginJson.toByteArray(Charsets.UTF_8)), false))) {
                error("dc_begin_send_failed")
            }

            var sent = 0L
            var lastPct = -1
            var lastEmit = 0L
            payloadFile.inputStream().use { input ->
                val buf = ByteArray(DC_CHUNK_BYTES)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    var waited = 0L
                    var stagnantMs = 0L
                    var lastBuffered = dc.bufferedAmount()
                    while (dc.state() == DataChannel.State.OPEN && lastBuffered > DC_MAX_BUFFERED_BYTES) {
                        Thread.sleep(15L)
                        waited += 15L
                        val curBuffered = dc.bufferedAmount()
                        if (curBuffered < lastBuffered) {
                            stagnantMs = 0L
                            lastBuffered = curBuffered
                        } else {
                            stagnantMs += 15L
                            lastBuffered = curBuffered
                        }
                        if (stagnantMs >= DC_BACKPRESSURE_STALL_MS || waited >= DC_BACKPRESSURE_TOTAL_MS) {
                            error("dc_backpressure_timeout")
                        }
                    }
                    val earlyRes = resultRef.get()
                    if (earlyRes != null && !earlyRes.first) error(earlyRes.second)
                    if (dc.state() != DataChannel.State.OPEN) error("dc_closed_mid_transfer")
                    val slice = if (n == buf.size) buf.copyOf() else buf.copyOfRange(0, n)
                    if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(slice), true))) {
                        error("dc_chunk_send_failed")
                    }
                    sent += n
                    val pct = ((sent * 100L) / wireBytes).toInt().coerceIn(0, 99)
                    val now = System.currentTimeMillis()
                    if (pct != lastPct && (pct == 0 || pct - lastPct >= 3 || now - lastEmit >= 350L)) {
                        lastPct = pct
                        lastEmit = now
                        onProgress(pct)
                    }
                }
            }

            var drainWait = 0
            while (dc.state() == DataChannel.State.OPEN && dc.bufferedAmount() > 0L && drainWait < 20_000) {
                Thread.sleep(20L)
                drainWait += 20
            }
            val eofJson = JSONObject().put("type", "eof").toString()
            if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(eofJson.toByteArray(Charsets.UTF_8)), false))) {
                error("dc_eof_send_failed")
            }
            onProgress(100)

            if (!resultLatch.await(DC_RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                error("server_verify_timeout")
            }
            val (ok, detail) = resultRef.get() ?: (false to "no_result")
            if (!ok) error(detail)
            return AppUpdater.PushSummary("webrtc+$payloadMode", wireBytes, fullBytes, detail)
        } catch (t: Throwable) {
            svc.send("ota.chunk_abort", JSONObject().put("session_id", sessionId))
            throw t
        } finally {
            svc.unregisterOtaSignalListener(sessionId)
            execClosed.set(true)
            runCatching {
                exec.submit {
                    val dc = dcRef.getAndSet(null)
                    runCatching { dc?.unregisterObserver() }
                    runCatching { dc?.close() }
                    runCatching { dc?.dispose() }
                    val pc = pcRef.getAndSet(null)
                    runCatching { pc?.close() }
                    runCatching { pc?.dispose() }
                    runCatching { factoryRef.getAndSet(null)?.dispose() }
                }.get(2, TimeUnit.SECONDS)
            }
            exec.shutdownNow()
        }
    }

    private fun sendOverE2eChunks(
        svc: ClientService,
        mode: String,
        payloadFile: File,
        apkSha256: String,
        isDelta: Boolean,
        isGzip: Boolean,
        baseSha: String,
        onProgress: (percent: Int) -> Unit
    ): String {
        val sessionId = UUID.randomUUID().toString()
        val chunkRawSize = if (mode == "vps" || mode == "p2p") 24 * 1024 else 2_400
        val ackTimeoutMs = if (mode == "mqtt") 15_000L else 10_000L
        val total = payloadFile.length().coerceAtLeast(1L)
        val ackLock = Any()
        var awaitingSeq = Int.MIN_VALUE
        var ackSeq = Int.MIN_VALUE
        var ackOk = false
        var ackDetail = ""
        val ackLatchRef = AtomicReference<CountDownLatch?>(null)
        val resultLatch = CountDownLatch(1)
        val resultRef = AtomicReference<Pair<Boolean, String>?>(null)

        val listener: (String, JSONObject) -> Unit = { type, p ->
            if (p.optString("session_id") == sessionId) {
                when (type) {
                    "ota.chunk_ack" -> {
                        val incomingSeq = p.optInt("seq", Int.MIN_VALUE)
                        val match = synchronized(ackLock) {
                            if (incomingSeq == awaitingSeq) {
                                ackSeq = incomingSeq
                                ackOk = p.optBoolean("ok", false)
                                ackDetail = p.optString("detail")
                                true
                            } else false
                        }
                        if (match) ackLatchRef.get()?.countDown()
                    }
                    "ota.result" -> {
                        resultRef.compareAndSet(null, p.optBoolean("ok", false) to p.optString("detail", "error"))
                        resultLatch.countDown()
                    }
                }
            }
        }
        svc.registerOtaSignalListener(sessionId, listener)
        try {
            fun sendAndAwaitAck(expectSeq: Int, sendAction: () -> Boolean) {
                for (attempt in 1..3) {
                    val latch = CountDownLatch(1)
                    synchronized(ackLock) {
                        awaitingSeq = expectSeq
                        ackSeq = Int.MIN_VALUE
                        ackOk = false
                        ackDetail = ""
                    }
                    ackLatchRef.set(latch)
                    if (!sendAction()) {
                        Thread.sleep(600L)
                        continue
                    }
                    if (latch.await(ackTimeoutMs, TimeUnit.MILLISECONDS)) {
                        val (s, ok, det) = synchronized(ackLock) { Triple(ackSeq, ackOk, ackDetail) }
                        if (s == expectSeq) {
                            if (ok) return
                            error(det.ifBlank { "chunk_rejected_$expectSeq" })
                        }
                    }
                }
                error("chunk_ack_timeout_$expectSeq")
            }

            sendAndAwaitAck(-1) {
                svc.send("ota.chunk_begin", JSONObject().apply {
                    put("session_id", sessionId)
                    put("size", total)
                    put("sha256", apkSha256)
                    put("delta", isDelta)
                    put("gzip", isGzip)
                    if (baseSha.isNotBlank()) put("base_sha256", baseSha)
                })
            }

            var sent = 0L
            var seq = 0
            var lastPct = -1
            payloadFile.inputStream().use { input ->
                val buf = ByteArray(chunkRawSize)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val slice = if (n == buf.size) buf else buf.copyOfRange(0, n)
                    val b64 = Base64.getEncoder().encodeToString(slice)
                    val curSeq = seq
                    sendAndAwaitAck(curSeq) {
                        svc.send("ota.chunk_data", JSONObject().apply {
                            put("session_id", sessionId)
                            put("seq", curSeq)
                            put("data", b64)
                        })
                    }
                    seq++
                    sent += n
                    val pct = ((sent * 100L) / total).toInt().coerceIn(0, 99)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            }

            var commitSent = false
            for (attempt in 1..3) {
                if (svc.send("ota.chunk_commit", JSONObject().put("session_id", sessionId))) {
                    commitSent = true
                    break
                }
                Thread.sleep(800L)
            }
            if (!commitSent) error("commit_send_failed")
            onProgress(100)
            if (!resultLatch.await(DC_RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                error("server_verify_timeout")
            }
            val (ok, detail) = resultRef.get() ?: (false to "no_result")
            if (!ok) error(detail)
            return detail
        } catch (t: Throwable) {
            svc.send("ota.chunk_abort", JSONObject().put("session_id", sessionId))
            throw t
        } finally {
            svc.unregisterOtaSignalListener(sessionId)
        }
    }
}
