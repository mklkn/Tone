package ru.gsmbridge.app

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
import ru.gsmbridge.shared.SharedHelpers
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Data-only WebRTC DataChannel OTA receiver (+ E2E chunked fallback receiver) for Tone Server.
 * Uses DTLS/SCTP over UDP/TURN so multi-megabyte FastCDC deltas bypass ISP 16 KB TCP/TLS limits.
 */
internal class OtaDataChannelReceiver(
    private val context: Context?,
    private val sendSignal: (type: String, payload: JSONObject) -> Unit,
    private val onLog: (String) -> Unit,
    private val otaDirProvider: () -> File = {
        File(requireNotNull(context) { "context required" }.cacheDir, "ota")
    },
    private val onApplyFile: (
        payloadFile: File,
        expectedSha256: String,
        deltaMode: Boolean,
        gzipEncoded: Boolean,
        baseSha256: String,
        onResult: (ok: Boolean, detail: String) -> Unit
    ) -> Unit = { payloadFile, expectedSha256, deltaMode, gzipEncoded, baseSha256, onResult ->
        val ctx = context
        if (ctx == null) {
            runCatching { payloadFile.delete() }
            onResult(false, "no_context")
        } else {
            BridgeUpdateServer.applyAndInstallFromFile(
                context = ctx,
                payloadFile = payloadFile,
                expectedSha256 = expectedSha256,
                deltaMode = deltaMode,
                gzipEncoded = gzipEncoded,
                baseSha256 = baseSha256,
                onLog = onLog,
                onResult = onResult
            )
        }
    }
) {
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tone-ota-rx").apply { isDaemon = true }
    }
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    @Volatile private var activeSessionId: String? = null
    private var remoteDescSet = false
    private val pendingIce = mutableListOf<IceCandidate>()
    private val preOfferIce = LinkedHashMap<String, MutableList<IceCandidate>>()
    private var watchdog: ScheduledFuture<*>? = null
    private var chunkWatchdog: ScheduledFuture<*>? = null

    private fun safeSessionTag(sid: String): String =
        sid.filter { it.isLetterOrDigit() }.take(12).ifEmpty { "ota" }

    private var dcFile: File? = null
    private var dcOut: BufferedOutputStream? = null
    private var dcExpectedSize: Long = 0L
    private var dcReceived: Long = 0L
    private var dcSha256: String = ""
    private var dcDelta: Boolean = false
    private var dcGzip: Boolean = false
    private var dcBaseSha: String = ""

    // E2E chunked fallback state (used on Tone Relay without TURN or if DataChannel fails)
    private var chunkSessionId: String? = null
    private var chunkFile: File? = null
    private var chunkOut: BufferedOutputStream? = null
    private var chunkExpectedSize: Long = 0L
    private var chunkReceived: Long = 0L
    private var chunkExpectedSeq: Int = 0
    private var chunkSha256: String = ""
    private var chunkDelta: Boolean = false
    private var chunkGzip: Boolean = false
    private var chunkBaseSha: String = ""

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        runCatching {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(requireNotNull(context).applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
        }
        return PeerConnectionFactory.builder()
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    fun handleOffer(sessionId: String, sdp: String, iceServers: List<PeerConnection.IceServer>) {
        if (sessionId.isBlank() || sdp.isBlank()) return
        executor.execute {
            closeRtcInternal()
            activeSessionId = sessionId
            remoteDescSet = false
            pendingIce.clear()
            preOfferIce.remove(sessionId)?.let { buffered ->
                pendingIce.addAll(buffered.take(64))
            }
            armWatchdog(sessionId, 120_000L)

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                enableIceGatheringOnAnyAddressPorts = true
            }
            val conn = ensureFactory().createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceCandidate(c: IceCandidate) {
                    if (activeSessionId != sessionId) return
                    sendSignal("ota.rtc_ice", JSONObject().apply {
                        put("session_id", sessionId)
                        put("candidate", c.sdp)
                        put("sdp_mid", c.sdpMid)
                        put("sdp_m_line_index", c.sdpMLineIndex)
                    })
                }

                override fun onDataChannel(channel: DataChannel) {
                    executor.execute {
                        if (activeSessionId != sessionId) {
                            runCatching { channel.close() }
                            return@execute
                        }
                        attachDataChannel(sessionId, channel)
                    }
                }

                override fun onIceConnectionChange(st: PeerConnection.IceConnectionState) {
                    if (st == PeerConnection.IceConnectionState.FAILED || st == PeerConnection.IceConnectionState.CLOSED) {
                        executor.execute {
                            if (activeSessionId == sessionId) {
                                onLog("OTA DataChannel ICE $st — closing")
                                closeRtcInternal()
                            }
                        }
                    }
                }

                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            }) ?: run {
                sendSignal("ota.result", JSONObject().put("session_id", sessionId).put("ok", false).put("detail", "pc_create_failed"))
                return@execute
            }
            pc = conn
            fun failSdp(tag: String, err: String?) {
                onLog("OTA $tag fail: $err")
                runCatching {
                    executor.execute {
                        if (activeSessionId == sessionId) {
                            sendSignal("ota.result", JSONObject().apply {
                                put("session_id", sessionId)
                                put("ok", false)
                                put("detail", "${tag}_failed")
                            })
                            closeRtcInternal()
                        }
                    }
                }
            }
            conn.setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() {
                    executor.execute {
                        if (pc !== conn) return@execute
                        remoteDescSet = true
                        for (ice in pendingIce) conn.addIceCandidate(ice)
                        pendingIce.clear()
                        conn.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(desc: SessionDescription) {
                                executor.execute {
                                    if (pc !== conn) return@execute
                                    conn.setLocalDescription(object : SdpObserver {
                                        override fun onSetSuccess() {
                                            sendSignal("ota.rtc_answer", JSONObject().apply {
                                                put("session_id", sessionId)
                                                put("sdp", desc.description)
                                            })
                                        }
                                        override fun onSetFailure(e: String?) = failSdp("setLocalDesc", e)
                                        override fun onCreateSuccess(d: SessionDescription?) {}
                                        override fun onCreateFailure(e: String?) = failSdp("setLocalDesc", e)
                                    }, desc)
                                }
                            }
                            override fun onCreateFailure(e: String?) = failSdp("createAnswer", e)
                            override fun onSetSuccess() {}
                            override fun onSetFailure(e: String?) = failSdp("createAnswer", e)
                        }, MediaConstraints())
                    }
                }
                override fun onSetFailure(e: String?) = failSdp("setRemoteDesc", e)
                override fun onCreateSuccess(d: SessionDescription?) {}
                override fun onCreateFailure(e: String?) = failSdp("setRemoteDesc", e)
            }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        }
    }

    fun addIceCandidate(sessionId: String, candidate: String, sdpMid: String?, mLineIndex: Int) {
        if (sessionId.isBlank() || candidate.isBlank()) return
        executor.execute {
            val ice = IceCandidate(sdpMid, mLineIndex, candidate)
            if (activeSessionId != sessionId) {
                // Buffer early ota.rtc_ice candidates that arrive slightly before ota.rtc_offer.
                val bucket = preOfferIce.getOrPut(sessionId) {
                    while (preOfferIce.size >= 2) {
                        val firstKey = preOfferIce.keys.firstOrNull() ?: break
                        preOfferIce.remove(firstKey)
                    }
                    mutableListOf()
                }
                if (bucket.size < 64) bucket.add(ice)
                return@execute
            }
            if (remoteDescSet) pc?.addIceCandidate(ice)
            else if (pendingIce.size < 64) pendingIce.add(ice)
        }
    }

    private fun attachDataChannel(sessionId: String, channel: DataChannel) {
        dc = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val isBinary = buffer.binary
                executor.execute {
                    if (activeSessionId != sessionId) return@execute
                    if (!isBinary) {
                        handleDcControl(sessionId, channel, String(bytes, Charsets.UTF_8))
                    } else {
                        handleDcBinary(sessionId, channel, bytes)
                    }
                }
            }
        })
    }

    private fun handleDcControl(sessionId: String, channel: DataChannel, text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "manifest_req" -> {
                Thread {
                    val manifestJson = context?.let { ctx ->
                        runCatching { BridgeUpdateServer.loadInstalledManifestJson(ctx) }.getOrNull()
                    }
                    executor.execute {
                        if (activeSessionId != sessionId || channel.state() != DataChannel.State.OPEN) return@execute
                        val resp = JSONObject().apply {
                            put("type", "manifest_resp")
                            put("ok", !manifestJson.isNullOrBlank())
                            if (!manifestJson.isNullOrBlank()) put("manifest", manifestJson)
                        }.toString()
                        runCatching {
                            channel.send(DataChannel.Buffer(ByteBuffer.wrap(resp.toByteArray(Charsets.UTF_8)), false))
                        }
                    }
                }.apply { isDaemon = true; name = "tone-ota-manifest" }.start()
            }
            "begin" -> {
                closeDcFile(delete = true)
                val size = obj.optLong("size", -1L)
                if (size <= 0L || size > SharedHelpers.MAX_SERVER_APK_BYTES) {
                    sendDcResult(sessionId, channel, false, "invalid_size")
                    return
                }
                val dir = otaDirProvider().apply { mkdirs() }
                val f = File(dir, "ota_dc_${safeSessionTag(sessionId)}.bin")
                if (f.exists()) f.delete()
                val outStream = runCatching { BufferedOutputStream(FileOutputStream(f), 64 * 1024) }.getOrElse { err ->
                    runCatching { f.delete() }
                    sendDcResult(sessionId, channel, false, err.message ?: "io_open_failed")
                    return
                }
                dcFile = f
                dcOut = outStream
                dcExpectedSize = size
                dcReceived = 0L
                dcSha256 = obj.optString("sha256").trim().lowercase()
                dcDelta = obj.optBoolean("delta", false)
                dcGzip = obj.optBoolean("gzip", false)
                dcBaseSha = obj.optString("base_sha256").trim().lowercase()
                armWatchdog(sessionId, 180_000L)
                onLog("OTA DataChannel receiving ${size / 1024} KB (delta=$dcDelta, gzip=$dcGzip)...")
            }
            "eof" -> {
                watchdog?.cancel(false)
                watchdog = null
                val f = dcFile
                runCatching { dcOut?.flush(); dcOut?.close() }
                dcOut = null
                dcFile = null
                if (f == null || dcReceived != dcExpectedSize) {
                    runCatching { f?.delete() }
                    sendDcResult(sessionId, channel, false, "size_mismatch ($dcReceived/$dcExpectedSize)")
                    scheduleRtcClose(sessionId)
                    return
                }
                onApplyFile(f, dcSha256, dcDelta, dcGzip, dcBaseSha) { ok, detail ->
                    runCatching {
                        executor.execute {
                            sendDcResult(sessionId, channel, ok, detail)
                            scheduleRtcClose(sessionId)
                        }
                    }
                }
            }
        }
    }

    private fun handleDcBinary(sessionId: String, channel: DataChannel, bytes: ByteArray) {
        val out = dcOut ?: return
        if (dcReceived + bytes.size > SharedHelpers.MAX_SERVER_APK_BYTES || dcReceived + bytes.size > dcExpectedSize) {
            closeDcFile(delete = true)
            sendDcResult(sessionId, channel, false, "payload_overflow")
            closeRtcInternal()
            return
        }
        runCatching {
            out.write(bytes)
            dcReceived += bytes.size
        }.onFailure { err ->
            closeDcFile(delete = true)
            sendDcResult(sessionId, channel, false, err.message ?: "write_error")
            closeRtcInternal()
        }
    }

    private fun sendDcResult(sessionId: String, channel: DataChannel?, ok: Boolean, detail: String) {
        val payload = JSONObject().apply {
            put("type", "result")
            put("session_id", sessionId)
            put("ok", ok)
            put("detail", detail)
        }
        runCatching {
            if (channel != null && channel.state() == DataChannel.State.OPEN) {
                val buf = ByteBuffer.wrap(payload.toString().toByteArray(Charsets.UTF_8))
                channel.send(DataChannel.Buffer(buf, false))
            }
        }
        sendSignal("ota.result", JSONObject().apply {
            put("session_id", sessionId)
            put("ok", ok)
            put("detail", detail)
        })
    }

    // ---- E2E chunked fallback (when WebRTC DataChannel is unavailable) ----

    fun handleChunkBegin(p: JSONObject) {
        executor.execute {
            closeChunkFile(delete = true)
            val sid = p.optString("session_id").trim()
            val size = p.optLong("size", -1L)
            if (sid.isBlank() || size <= 0L || size > SharedHelpers.MAX_SERVER_APK_BYTES) {
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", -1).put("ok", false).put("detail", "invalid_size"))
                return@execute
            }
            val dir = otaDirProvider().apply { mkdirs() }
            val f = File(dir, "ota_e2e_${safeSessionTag(sid)}.bin")
            if (f.exists()) f.delete()
            val outStream = runCatching { BufferedOutputStream(FileOutputStream(f), 32 * 1024) }.getOrElse { err ->
                runCatching { f.delete() }
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", -1).put("ok", false).put("detail", err.message ?: "io_open_failed"))
                return@execute
            }
            chunkSessionId = sid
            chunkFile = f
            chunkOut = outStream
            chunkExpectedSize = size
            chunkReceived = 0L
            chunkExpectedSeq = 0
            chunkSha256 = p.optString("sha256").trim().lowercase()
            chunkDelta = p.optBoolean("delta", false)
            chunkGzip = p.optBoolean("gzip", false)
            chunkBaseSha = p.optString("base_sha256").trim().lowercase()
            armChunkWatchdog(sid, 180_000L)
            onLog("OTA E2E chunks receiving ${size / 1024} KB (delta=$chunkDelta, gzip=$chunkGzip)...")
            sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", -1).put("ok", true))
        }
    }

    fun handleChunkData(p: JSONObject) {
        executor.execute {
            val sid = p.optString("session_id").trim()
            val seq = p.optInt("seq", -1)
            if (sid != chunkSessionId || chunkOut == null) {
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", false).put("detail", "no_session"))
                return@execute
            }
            if (seq < 0) {
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", false).put("detail", "bad_seq"))
                return@execute
            }
            if (seq < chunkExpectedSeq) {
                // Duplicate retry of already-written chunk
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", true))
                return@execute
            }
            if (seq != chunkExpectedSeq) {
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", false).put("detail", "out_of_order"))
                return@execute
            }
            val bytes = runCatching { Base64.getDecoder().decode(p.optString("data")) }.getOrNull()
            if (bytes == null || chunkReceived + bytes.size > chunkExpectedSize || chunkReceived + bytes.size > SharedHelpers.MAX_SERVER_APK_BYTES) {
                closeChunkFile(delete = true)
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", false).put("detail", "bad_chunk"))
                return@execute
            }
            runCatching {
                chunkOut!!.write(bytes)
                chunkReceived += bytes.size
                chunkExpectedSeq++
                armChunkWatchdog(sid, 180_000L)
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", true))
            }.onFailure { err ->
                closeChunkFile(delete = true)
                sendSignal("ota.chunk_ack", JSONObject().put("session_id", sid).put("seq", seq).put("ok", false).put("detail", err.message ?: "io_err"))
            }
        }
    }

    fun handleChunkCommit(p: JSONObject) {
        executor.execute {
            val sid = p.optString("session_id").trim()
            if (sid.isBlank() || sid != chunkSessionId) {
                sendSignal("ota.result", JSONObject().put("session_id", sid).put("ok", false).put("detail", "session_mismatch"))
                return@execute
            }
            chunkWatchdog?.cancel(false)
            chunkWatchdog = null
            val f = chunkFile
            val rec = chunkReceived
            val exp = chunkExpectedSize
            val sha = chunkSha256
            val dlt = chunkDelta
            val gz = chunkGzip
            val bSha = chunkBaseSha
            runCatching { chunkOut?.flush(); chunkOut?.close() }
            chunkOut = null
            chunkFile = null
            chunkSessionId = null
            if (f == null || rec != exp) {
                runCatching { f?.delete() }
                sendSignal("ota.result", JSONObject().put("session_id", sid).put("ok", false).put("detail", "size_mismatch ($rec/$exp)"))
                return@execute
            }
            onApplyFile(f, sha, dlt, gz, bSha) { ok, detail ->
                sendSignal("ota.result", JSONObject().apply {
                    put("session_id", sid)
                    put("ok", ok)
                    put("detail", detail)
                })
            }
        }
    }

    fun handleChunkAbort(p: JSONObject) {
        executor.execute {
            val sid = p.optString("session_id").trim()
            if (sid.isBlank() || sid == chunkSessionId) closeChunkFile(delete = true)
            if (sid.isBlank() || sid == activeSessionId) closeRtcInternal()
        }
    }

    private fun armWatchdog(sessionId: String, ttlMs: Long) {
        watchdog?.cancel(false)
        watchdog = executor.schedule({
            if (activeSessionId == sessionId) {
                onLog("OTA DataChannel timeout — closing")
                closeRtcInternal()
            }
        }, ttlMs, TimeUnit.MILLISECONDS)
    }

    private fun armChunkWatchdog(sessionId: String, ttlMs: Long) {
        chunkWatchdog?.cancel(false)
        chunkWatchdog = executor.schedule({
            if (chunkSessionId == sessionId) {
                onLog("OTA E2E chunk timeout — cleaning up")
                closeChunkFile(delete = true)
            }
        }, ttlMs, TimeUnit.MILLISECONDS)
    }

    private fun scheduleRtcClose(sessionId: String) {
        runCatching {
            executor.schedule({
                if (activeSessionId == sessionId) closeRtcInternal()
            }, 250L, TimeUnit.MILLISECONDS)
        }.onFailure { closeRtcInternal() }
    }

    private fun closeDcFile(delete: Boolean) {
        runCatching { dcOut?.close() }
        dcOut = null
        if (delete) runCatching { dcFile?.delete() }
        dcFile = null
    }

    private fun closeChunkFile(delete: Boolean) {
        chunkWatchdog?.cancel(false)
        chunkWatchdog = null
        runCatching { chunkOut?.close() }
        chunkOut = null
        if (delete) runCatching { chunkFile?.delete() }
        chunkFile = null
        chunkSessionId = null
    }

    private fun closeRtcInternal() {
        watchdog?.cancel(false)
        watchdog = null
        activeSessionId = null
        remoteDescSet = false
        pendingIce.clear()
        closeDcFile(delete = true)
        val oldDc = dc
        dc = null
        runCatching { oldDc?.unregisterObserver() }
        runCatching { oldDc?.close() }
        runCatching { oldDc?.dispose() }
        val oldPc = pc
        pc = null
        runCatching { oldPc?.close() }
        runCatching { oldPc?.dispose() }
    }

    fun release() {
        runCatching {
            executor.submit {
                closeRtcInternal()
                closeChunkFile(delete = true)
                runCatching { factory?.dispose() }
                factory = null
            }.get(2, TimeUnit.SECONDS)
        }
        executor.shutdownNow()
    }
}
