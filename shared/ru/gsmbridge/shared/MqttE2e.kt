package ru.gsmbridge.shared

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin MQTT 3.1.1 over OkHttp WebSocket with gzip + AES-256-GCM E2E encryption.
 * The public broker only sees an unguessable 128-bit topic hash and authenticated ciphertext.
 */
object MqttE2eCodec {
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val MAX_DECOMPRESSED_BYTES = 262_144
    const val MAX_TS_SKEW_MS = 300_000L
    const val MAX_ENCRYPTED_BYTES = 56_000
    private val rng = SecureRandom()

    fun topicId(secret: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("tone-mqtt-topic-v1:$secret".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun deriveKey(secret: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("tone-mqtt-enc-v1:$secret".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }

    fun encrypt(key: SecretKeySpec, directionAad: String, plaintextJson: String): ByteArray {
        val gz = gzip(plaintextJson.toByteArray(Charsets.UTF_8))
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(directionAad.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(gz)
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        return Base64.getEncoder().encode(combined)
    }

    fun decrypt(key: SecretKeySpec, directionAad: String, wirePayload: ByteArray): String? {
        return runCatching {
            val raw = Base64.getDecoder().decode(wirePayload)
            if (raw.size < IV_BYTES + 16) return null
            val iv = raw.copyOfRange(0, IV_BYTES)
            val ct = raw.copyOfRange(IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(directionAad.toByteArray(Charsets.UTF_8))
            val gz = cipher.doFinal(ct)
            gunzipBounded(gz).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    /** Builds a replay-protected JSON envelope and encrypts it to Base64 ciphertext. */
    fun sealEnvelope(key: SecretKeySpec, directionAad: String, type: String, payload: JSONObject): ByteArray {
        val env = JSONObject().apply {
            put("type", type)
            put("id", UUID.randomUUID().toString())
            put("ts", System.currentTimeMillis())
            put("payload", payload)
        }.toString()
        return encrypt(key, directionAad, env)
    }

    /** Decrypts a Base64 ciphertext envelope and validates replay/timestamp bounds. */
    fun openEnvelope(
        key: SecretKeySpec,
        directionAad: String,
        replay: ReplayGuard,
        wirePayload: ByteArray
    ): Pair<String, JSONObject>? {
        val jsonText = decrypt(key, directionAad, wirePayload) ?: return null
        val env = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        if (!replay.accept(env.optString("id"), env.optLong("ts", 0L))) return null
        val type = env.optString("type")
        if (type.isBlank()) return null
        return type to (env.optJSONObject("payload") ?: JSONObject())
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(bytes) }
        return bos.toByteArray()
    }

    private fun gunzipBounded(bytes: ByteArray): ByteArray {
        GZIPInputStream(ByteArrayInputStream(bytes)).use { gis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = gis.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_DECOMPRESSED_BYTES) error("decompressed payload too large")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}

class ReplayGuard(private val maxSize: Int = 4096) {
    private val seen = LinkedHashMap<String, Long>()
    @Volatile private var minAcceptedTsMs = 0L
    private var oldestSeenTsMs = Long.MAX_VALUE
    private var lastPruneNowMs = Long.MIN_VALUE

    @Synchronized
    fun accept(id: String, tsMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (id.isBlank()) return false
        val cutoffMs = nowMs - MqttE2eCodec.MAX_TS_SKEW_MS
        if (tsMs < cutoffMs || tsMs > nowMs + MqttE2eCodec.MAX_TS_SKEW_MS) return false
        if (tsMs < minAcceptedTsMs) return false

        val existingTs = seen[id]
        if (existingTs != null) {
            if (existingTs >= cutoffMs) return false
            seen.remove(id)
        }

        val needPrune = seen.isNotEmpty() && oldestSeenTsMs < cutoffMs &&
            (seen.size >= maxSize || lastPruneNowMs == Long.MIN_VALUE || nowMs - lastPruneNowMs >= 60_000L)
        if (needPrune) {
            var nextOldest = Long.MAX_VALUE
            val expIter = seen.entries.iterator()
            while (expIter.hasNext()) {
                val entryTs = expIter.next().value
                if (entryTs < cutoffMs) {
                    expIter.remove()
                } else if (entryTs < nextOldest) {
                    nextOldest = entryTs
                }
            }
            oldestSeenTsMs = nextOldest
            lastPruneNowMs = nowMs
        }

        seen[id] = tsMs
        if (tsMs < oldestSeenTsMs) oldestSeenTsMs = tsMs

        while (seen.size > maxSize) {
            var minKey: String? = null
            var minTs = Long.MAX_VALUE
            var secondMinTs = Long.MAX_VALUE
            for ((k, v) in seen) {
                if (minKey == null || v < minTs) {
                    if (minKey != null && minTs < secondMinTs) secondMinTs = minTs
                    minKey = k
                    minTs = v
                } else if (v < secondMinTs) {
                    secondMinTs = v
                }
            }
            if (minKey == null) break
            seen.remove(minKey)
            oldestSeenTsMs = secondMinTs
            val nextFloor = if (minTs < Long.MAX_VALUE) minTs + 1L else Long.MAX_VALUE
            if (nextFloor > minAcceptedTsMs) {
                minAcceptedTsMs = nextFloor
            }
        }
        return true
    }
}

object MqttCodec {
    fun encodeRemainingLength(length: Int): ByteArray {
        var x = length
        val out = ByteArrayOutputStream(4)
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
        return out.toByteArray()
    }

    fun encodeUtf8(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        val out = ByteArray(2 + b.size)
        out[0] = ((b.size shr 8) and 0xFF).toByte()
        out[1] = (b.size and 0xFF).toByte()
        System.arraycopy(b, 0, out, 2, b.size)
        return out
    }

    private fun frame(header: Int, body: ByteArray): ByteArray {
        val rem = encodeRemainingLength(body.size)
        val out = ByteArray(1 + rem.size + body.size)
        out[0] = header.toByte()
        System.arraycopy(rem, 0, out, 1, rem.size)
        System.arraycopy(body, 0, out, 1 + rem.size, body.size)
        return out
    }

    fun encodeConnect(clientId: String, keepAliveSec: Int = 60): ByteArray {
        val bos = ByteArrayOutputStream()
        bos.write(encodeUtf8("MQTT"))
        bos.write(0x04) // MQTT 3.1.1
        bos.write(0x02) // Clean Session
        bos.write((keepAliveSec shr 8) and 0xFF)
        bos.write(keepAliveSec and 0xFF)
        bos.write(encodeUtf8(clientId))
        return frame(0x10, bos.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topic: String): ByteArray {
        val bos = ByteArrayOutputStream()
        bos.write((packetId shr 8) and 0xFF)
        bos.write(packetId and 0xFF)
        bos.write(encodeUtf8(topic))
        bos.write(0x00) // QoS 0
        return frame(0x82, bos.toByteArray())
    }

    fun encodePublish(topic: String, payload: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        bos.write(encodeUtf8(topic))
        bos.write(payload)
        return frame(0x30, bos.toByteArray())
    }

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)
    fun encodeDisconnect(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00)

    data class Packet(val header: Int, val body: ByteArray, val consumed: Int)

    sealed class DecodeResult {
        data class Ok(val packet: Packet) : DecodeResult()
        object Incomplete : DecodeResult()
        object Malformed : DecodeResult()
    }

    fun decodeNextChecked(
        buffer: ByteArray,
        maxPayloadBytes: Int = MqttE2eClient.MAX_RX_BUF_BYTES
    ): DecodeResult {
        if (buffer.size < 2) return DecodeResult.Incomplete
        var multiplier = 1
        var value = 0
        var idx = 1
        while (true) {
            if (idx >= buffer.size) return DecodeResult.Incomplete
            val encoded = buffer[idx].toInt() and 0xFF
            value += (encoded and 127) * multiplier
            idx++
            if ((encoded and 128) == 0) break
            multiplier *= 128
            if (multiplier > 128 * 128 * 128) return DecodeResult.Malformed
        }
        if (value < 0 || value > maxPayloadBytes) return DecodeResult.Malformed
        val total = idx + value
        if (total < idx) return DecodeResult.Malformed
        if (buffer.size < total) return DecodeResult.Incomplete
        return DecodeResult.Ok(Packet(buffer[0].toInt() and 0xFF, buffer.copyOfRange(idx, total), total))
    }

    fun decodePublish(header: Int, body: ByteArray): Pair<String, ByteArray>? {
        if (body.size < 2) return null
        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        if (body.size < 2 + topicLen) return null
        val topic = String(body, 2, topicLen, Charsets.UTF_8)
        var pos = 2 + topicLen
        val qos = (header shr 1) and 0x03
        if (qos > 0) {
            if (body.size < pos + 2) return null
            pos += 2
        }
        return topic to body.copyOfRange(pos, body.size)
    }
}

class MqttE2eClient(
    private val role: String, // "server" or "client"
    private val secret: String,
    private val customBrokerUrl: String,
    private val onMessage: (type: String, payload: JSONObject) -> Unit,
    private val onStateChange: (connected: Boolean, detail: String) -> Unit,
    private val onLog: (String) -> Unit,
    private val rotateOnFirstOpenFailure: Boolean = false,
    initialBrokerIdx: Int = 0,
    private val onBrokerConfirmed: ((Int) -> Unit)? = null
) {
    companion object {
        const val MAX_RX_BUF_BYTES = 262_144
        const val MQTT_ROTATE_THRESHOLD_BYTES = 4_000L
        const val MAX_SOCKET_AGE_MS = 45_000L
        private const val FRAME_OVERHEAD_BYTES = 128L
        private const val MIN_ROTATE_INTERVAL_MS = 600L
        private const val ROTATE_FAIL_BACKOFF_MS = 5_000L
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val PING_INTERVAL_SEC = 10L
        private const val PING_TIMEOUT_MS = 28_000L
        val DEFAULT_BROKERS = listOf(
            "wss://broker.emqx.io:8084/mqtt",
            "wss://broker.hivemq.com:8884/mqtt"
        )

        internal fun shouldRotateSocket(
            currentBytes: Long,
            thresholdBytes: Long,
            lastAttemptMonoMs: Long,
            lastFailMonoMs: Long,
            nowMonoMs: Long,
            socketOpenedMonoMs: Long = 0L,
            maxAgeMs: Long = MAX_SOCKET_AGE_MS
        ): Boolean = SharedHelpers.shouldRotateRelaySocket(
            bytesOnSocket = currentBytes,
            socketAgeMs = if (socketOpenedMonoMs > 0L) nowMonoMs - socketOpenedMonoMs else 0L,
            sinceLastRotateMs = if (lastAttemptMonoMs > 0L) nowMonoMs - lastAttemptMonoMs else Long.MAX_VALUE,
            sinceLastFailMs = if (lastFailMonoMs > 0L) nowMonoMs - lastFailMonoMs else Long.MAX_VALUE,
            byteThreshold = thresholdBytes,
            ageThresholdMs = maxAgeMs,
            minIntervalMs = MIN_ROTATE_INTERVAL_MS,
            failBackoffMs = ROTATE_FAIL_BACKOFF_MS
        )

        /**
         * Selects the next broker index after a disconnect without causing client/server split-brain:
         * - Mid-session drops stay on the current broker so both peers stay on the same broker.
         * - Only after [failureThreshold] consecutive open failures do we rotate to the fallback broker.
         */
        fun nextBrokerAfterDisconnect(
            currentIdx: Int,
            brokerCount: Int,
            hadSessionOpen: Boolean,
            consecutiveOpenFailures: Int,
            failureThreshold: Int = 2
        ): Pair<Int, Int> {
            if (brokerCount <= 1) return 0 to 0
            if (hadSessionOpen) return (currentIdx % brokerCount) to 0
            val threshold = failureThreshold.coerceAtLeast(1)
            val nextFailures = consecutiveOpenFailures + 1
            return if (nextFailures >= threshold) {
                ((currentIdx + 1) % brokerCount) to 0
            } else {
                (currentIdx % brokerCount) to nextFailures
            }
        }

        /** Appends incoming bytes and decodes complete MQTT packets; returns null on buffer overflow or malformed packet. */
        fun appendRxChunk(rxBuf: ByteArray, chunk: ByteArray, maxBytes: Int = MAX_RX_BUF_BYTES): Pair<List<MqttCodec.Packet>, ByteArray>? {
            if (rxBuf.size.toLong() + chunk.size.toLong() > maxBytes.toLong()) return null
            val combined = ByteArray(rxBuf.size + chunk.size)
            System.arraycopy(rxBuf, 0, combined, 0, rxBuf.size)
            System.arraycopy(chunk, 0, combined, rxBuf.size, chunk.size)
            val packets = mutableListOf<MqttCodec.Packet>()
            var rem = combined
            while (true) {
                when (val res = MqttCodec.decodeNextChecked(rem, maxBytes)) {
                    is MqttCodec.DecodeResult.Ok -> {
                        packets.add(res.packet)
                        rem = rem.copyOfRange(res.packet.consumed, rem.size)
                    }
                    MqttCodec.DecodeResult.Incomplete -> break
                    MqttCodec.DecodeResult.Malformed -> return null
                }
            }
            return packets to rem
        }
    }

    private val brokers = customBrokerUrl.trim().takeIf { it.isNotBlank() }?.let {
        listOf(SharedHelpers.normalizeMqttBrokerUrl(it))
    } ?: DEFAULT_BROKERS
    private val topicRoot = "tone/${MqttE2eCodec.topicId(secret)}"
    private val pubDir = if (role == "server") "s2c" else "c2s"
    private val subDir = if (role == "server") "c2s" else "s2c"
    private val pubTopic = "$topicRoot/$pubDir"
    private val subTopic = "$topicRoot/$subDir"
    private val key = MqttE2eCodec.deriveKey(secret)
    private val replay = ReplayGuard()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val wsLock = Any()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var rotatingWs: WebSocket? = null
    @Volatile private var socketBytes: Long = 0L
    @Volatile private var socketOpenedMonoMs: Long = 0L
    @Volatile private var lastRotateAttemptMonoMs: Long = 0L
    @Volatile private var lastRotateFailMonoMs: Long = 0L
    @Volatile private var brokerIdx = if (brokers.isNotEmpty()) ((initialBrokerIdx % brokers.size) + brokers.size) % brokers.size else 0
    @Volatile private var hadSessionOpen = false
    @Volatile private var consecutiveOpenFailures = 0
    @Volatile private var closedByUser = false
    @Volatile private var disposed = false
    @Volatile var isConnected = false
        private set
    @Volatile private var lastPingRespMs = 0L
    private var pingFuture: ScheduledFuture<*>? = null
    private var handshakeFuture: ScheduledFuture<*>? = null
    private var rotateHandshakeFuture: ScheduledFuture<*>? = null

    private fun monoMs(): Long = SharedHelpers.monoMs()

    fun hasActiveSocket(): Boolean = synchronized(wsLock) { ws != null }

    private fun createMqttListener(url: String, isRotation: Boolean): WebSocketListener = object : WebSocketListener() {
        private val localRxLock = Any()
        private var localRxBuf = ByteArray(0)

        private fun isActiveOrRotating(socket: WebSocket): Boolean =
            synchronized(wsLock) { ws === socket || (isRotation && rotatingWs === socket) }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val proceed = synchronized(wsLock) {
                if (isRotation) {
                    if (rotatingWs !== webSocket || disposed || closedByUser) false
                    else {
                        scheduleRotateHandshakeTimeout(webSocket)
                        true
                    }
                } else {
                    if (ws !== webSocket || disposed) false
                    else {
                        scheduleHandshakeTimeout(webSocket)
                        true
                    }
                }
            }
            if (!proceed) {
                runCatching { webSocket.cancel() }
                return
            }
            val cid = "tone-$role-${UUID.randomUUID().toString().take(8)}"
            webSocket.send(MqttCodec.encodeConnect(cid).toByteString())
            if (!isRotation) onLog("MQTT WS opened ($url), authenticating...")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!isActiveOrRotating(webSocket)) return
            val raw = bytes.toByteArray()
            if (synchronized(wsLock) { ws === webSocket }) {
                accountBytes(raw.size.toLong() + FRAME_OVERHEAD_BYTES)
            }
            handleRawBytes(webSocket, raw, isRotation, localRxLock, { localRxBuf }, { localRxBuf = it })
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(code, reason) }
            if (handleRotationDisconnect(webSocket, "MQTT rotate closing ($code): $reason")) return
            handleDisconnect(webSocket, "MQTT closing ($code): $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (handleRotationDisconnect(webSocket, "MQTT rotate closed ($code): $reason")) return
            handleDisconnect(webSocket, "MQTT closed ($code): $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (handleRotationDisconnect(webSocket, "MQTT rotate error ($url): ${t.message}")) return
            handleDisconnect(webSocket, "MQTT error ($url): ${t.message}")
        }
    }

    private fun handleRotationDisconnect(socket: WebSocket, detail: String): Boolean {
        val wasRotating = synchronized(wsLock) {
            if (rotatingWs !== socket) false
            else {
                rotatingWs = null
                cancelRotateHandshakeTimeout()
                lastRotateFailMonoMs = monoMs()
                true
            }
        }
        if (wasRotating) onLog(detail)
        return wasRotating
    }

    private fun accountBytes(delta: Long) {
        if (delta <= 0L) return
        val total = synchronized(wsLock) {
            socketBytes += delta
            socketBytes
        }
        if (total >= MQTT_ROTATE_THRESHOLD_BYTES) {
            maybeStartRotation()
        }
    }

    /** Steps to the next fallback broker (if multiple brokers exist) to recover from EMQX/HiveMQ split-brain. */
    fun stepFallbackBroker(): Boolean {
        if (brokers.size <= 1) return false
        val nextUrl = synchronized(wsLock) {
            if (disposed || closedByUser) return false
            brokerIdx = (brokerIdx + 1) % brokers.size
            consecutiveOpenFailures = 0
            brokers[brokerIdx % brokers.size]
        }
        onLog("MQTT stepping to fallback broker ($nextUrl)...")
        connect()
        return true
    }

    private fun maybeStartRotation() {
        val now = monoMs()
        val url = synchronized(wsLock) {
            if (disposed || closedByUser || !isConnected || ws == null || rotatingWs != null) return
            if (!shouldRotateSocket(socketBytes, MQTT_ROTATE_THRESHOLD_BYTES, lastRotateAttemptMonoMs, lastRotateFailMonoMs, now, socketOpenedMonoMs)) {
                return
            }
            lastRotateAttemptMonoMs = now
            brokers[brokerIdx % brokers.size]
        }
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("Sec-WebSocket-Protocol", "mqtt")
                .build()
        }.getOrNull() ?: return
        var openError: Throwable? = null
        synchronized(wsLock) {
            if (disposed || closedByUser || !isConnected || ws == null || rotatingWs != null) return
            runCatching {
                val next = http.newWebSocket(req, createMqttListener(url, isRotation = true))
                rotatingWs = next
                scheduleRotateHandshakeTimeout(next)
            }.onFailure { err ->
                lastRotateFailMonoMs = monoMs()
                openError = err
            }
        }
        openError?.let { onLog("MQTT rotate start err: ${it.message}") }
    }

    fun connect() {
        val url = synchronized(wsLock) {
            if (disposed) return
            closedByUser = false
            brokers[brokerIdx % brokers.size]
        }
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("Sec-WebSocket-Protocol", "mqtt")
                .build()
        }.getOrElse { e ->
            onLog("MQTT invalid broker URL ($url): ${e.message}")
            onStateChange(false, "invalid broker URL")
            return
        }
        var prev: WebSocket? = null
        var prevRot: WebSocket? = null
        var openError: Throwable? = null
        synchronized(wsLock) {
            if (disposed) return
            prev = ws
            prevRot = rotatingWs
            rotatingWs = null
            socketBytes = 0L
            isConnected = false
            hadSessionOpen = false
            stopPingLoop()
            cancelHandshakeTimeout()
            cancelRotateHandshakeTimeout()
            ws = runCatching {
                http.newWebSocket(req, createMqttListener(url, isRotation = false))
            }.getOrElse { e ->
                openError = e
                null
            }
            ws?.let { scheduleHandshakeTimeout(it) }
        }
        prev?.cancel()
        prevRot?.cancel()
        openError?.let { e ->
            onLog("MQTT failed to open WebSocket ($url): ${e.message}")
            onStateChange(false, "invalid broker URL")
        }
    }

    private fun handleDisconnect(socket: WebSocket, detail: String) {
        val orphanRot: WebSocket?
        synchronized(wsLock) {
            if (ws !== socket) return
            ws = null
            orphanRot = rotatingWs
            rotatingWs = null
            cancelHandshakeTimeout()
            cancelRotateHandshakeTimeout()
            stopPingLoop()
            isConnected = false
            val wasSessionOpen = hadSessionOpen
            hadSessionOpen = false
            if (!closedByUser && brokers.size > 1) {
                val (nextIdx, nextFails) = nextBrokerAfterDisconnect(
                    currentIdx = brokerIdx,
                    brokerCount = brokers.size,
                    hadSessionOpen = wasSessionOpen,
                    consecutiveOpenFailures = consecutiveOpenFailures,
                    failureThreshold = if (rotateOnFirstOpenFailure) 1 else 2
                )
                brokerIdx = nextIdx
                consecutiveOpenFailures = nextFails
            }
        }
        runCatching { orphanRot?.cancel() }
        onStateChange(false, detail)
    }

    private fun handleRawBytes(
        socket: WebSocket,
        chunk: ByteArray,
        isRotation: Boolean,
        localRxLock: Any,
        getBuf: () -> ByteArray,
        setBuf: (ByteArray) -> Unit
    ) {
        val decoded = synchronized(localRxLock) {
            appendRxChunk(getBuf(), chunk)?.also { setBuf(it.second) }
                ?: run { setBuf(ByteArray(0)); null }
        }
        if (decoded == null) {
            onLog("MQTT: rx buffer overflow or malformed packet (> $MAX_RX_BUF_BYTES B), reconnecting")
            socket.cancel()
            return
        }
        val packets = decoded.first
        for (pkt in packets) {
            when (pkt.header and 0xF0) {
                0x20 -> { // CONNACK
                    if (pkt.body.size >= 2 && pkt.body[1].toInt() == 0) {
                        socket.send(MqttCodec.encodeSubscribe(1, subTopic).toByteString())
                    } else {
                        onLog("MQTT CONNACK rejected")
                        socket.close(1002, "connack error")
                    }
                }
                0x90 -> { // SUBACK
                    if (pkt.body.size >= 3 && (pkt.body[2].toInt() and 0xFF) != 0x80) {
                        var becameConnected = false
                        var activeIdx = 0
                        var rotatedOld: WebSocket? = null
                        var rotatedOk = false
                        var staleRotation = false
                        synchronized(wsLock) {
                            if (isRotation && rotatingWs === socket && !disposed && !closedByUser && ws != null && isConnected) {
                                rotatedOld = ws
                                ws = socket
                                rotatingWs = null
                                cancelRotateHandshakeTimeout()
                                socketBytes = 0L
                                socketOpenedMonoMs = monoMs()
                                isConnected = true
                                hadSessionOpen = true
                                lastPingRespMs = monoMs()
                                rotatedOk = true
                            } else if (isRotation && rotatingWs === socket) {
                                rotatingWs = null
                                cancelRotateHandshakeTimeout()
                                staleRotation = true
                            } else if (!isRotation && ws === socket && !disposed) {
                                cancelHandshakeTimeout()
                                socketBytes = 0L
                                socketOpenedMonoMs = monoMs()
                                isConnected = true
                                hadSessionOpen = true
                                consecutiveOpenFailures = 0
                                lastPingRespMs = monoMs()
                                activeIdx = brokerIdx % brokers.size
                                startPingLoop()
                                becameConnected = true
                            }
                        }
                        if (rotatedOk) {
                            onLog("MQTT WSS rotated seamlessly")
                            runCatching {
                                rotatedOld?.send(MqttCodec.encodeDisconnect().toByteString())
                                rotatedOld?.close(1000, "rotated")
                            }
                        } else if (staleRotation) {
                            runCatching { socket.cancel() }
                        } else if (becameConnected) {
                            onBrokerConfirmed?.invoke(activeIdx)
                            onStateChange(true, "MQTT+E2E online (${brokers[activeIdx]})")
                        }
                    } else {
                        onLog("MQTT SUBACK rejected")
                        socket.close(1002, "suback error")
                    }
                }
                0xD0 -> {
                    if (synchronized(wsLock) { ws === socket }) lastPingRespMs = monoMs()
                }
                0x30 -> { // PUBLISH
                    val (_, payload) = MqttCodec.decodePublish(pkt.header, pkt.body) ?: continue
                    val (type, body) = MqttE2eCodec.openEnvelope(key, subDir, replay, payload) ?: continue
                    onMessage(type, body)
                }
            }
        }
    }

    fun send(type: String, payload: JSONObject): Boolean {
        if (!isConnected || disposed) return false
        val encrypted = MqttE2eCodec.sealEnvelope(key, pubDir, type, payload)
        if (encrypted.size > MqttE2eCodec.MAX_ENCRYPTED_BYTES) {
            onLog("MQTT: skipped $type (${encrypted.size} B > limit ${MqttE2eCodec.MAX_ENCRYPTED_BYTES} B)")
            return false
        }
        val frame = MqttCodec.encodePublish(pubTopic, encrypted)
        val wire = frame.toByteString()
        val socket = synchronized(wsLock) { if (isConnected && !disposed) ws else null } ?: return false
        var ok = socket.send(wire)
        if (!ok) {
            val rotated = synchronized(wsLock) {
                if (isConnected && !disposed && ws != null && ws !== socket) ws else null
            }
            if (rotated != null) {
                ok = rotated.send(wire)
            }
        }
        if (ok) accountBytes(frame.size.toLong() + FRAME_OVERHEAD_BYTES)
        return ok
    }

    private fun scheduleRotateHandshakeTimeout(socket: WebSocket) {
        cancelRotateHandshakeTimeout()
        if (disposed || scheduler.isShutdown) return
        runCatching {
            rotateHandshakeFuture = scheduler.schedule({
                val shouldCancel = synchronized(wsLock) {
                    if (rotatingWs === socket && !disposed) {
                        rotatingWs = null
                        rotateHandshakeFuture = null
                        lastRotateFailMonoMs = monoMs()
                        true
                    } else {
                        false
                    }
                }
                if (shouldCancel) {
                    onLog("MQTT rotate handshake timeout — keeping active socket")
                    socket.cancel()
                }
            }, 10_000L, TimeUnit.MILLISECONDS)
        }
    }

    private fun cancelRotateHandshakeTimeout() {
        rotateHandshakeFuture?.cancel(false)
        rotateHandshakeFuture = null
    }

    private fun scheduleHandshakeTimeout(socket: WebSocket) {
        cancelHandshakeTimeout()
        if (disposed || scheduler.isShutdown) return
        runCatching {
            handshakeFuture = scheduler.schedule({
                val shouldCancel = synchronized(wsLock) { ws === socket && !isConnected && !disposed }
                if (shouldCancel) {
                    onLog("MQTT handshake timeout (${HANDSHAKE_TIMEOUT_MS / 1000}s) — reconnecting")
                    socket.cancel()
                }
            }, HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun cancelHandshakeTimeout() {
        handshakeFuture?.cancel(false)
        handshakeFuture = null
    }

    private fun startPingLoop() {
        stopPingLoop()
        if (disposed || scheduler.isShutdown) return
        runCatching {
            pingFuture = scheduler.scheduleAtFixedRate({
                val socket = synchronized(wsLock) { ws } ?: return@scheduleAtFixedRate
                if (!isConnected || disposed) return@scheduleAtFixedRate
                if (monoMs() - lastPingRespMs > PING_TIMEOUT_MS) {
                    onLog("MQTT ping timeout — reconnecting")
                    socket.cancel()
                    return@scheduleAtFixedRate
                }
                if (!socket.send(MqttCodec.encodePingReq().toByteString())) {
                    onLog("MQTT ping send failed — reconnecting")
                    socket.cancel()
                } else {
                    maybeStartRotation()
                }
            }, PING_INTERVAL_SEC, PING_INTERVAL_SEC, TimeUnit.SECONDS)
        }
    }

    private fun stopPingLoop() {
        pingFuture?.cancel(false)
        pingFuture = null
    }

    fun disconnect() {
        closedByUser = true
        disposed = true
        val wasConnected: Boolean
        val prev: WebSocket?
        val prevRot: WebSocket?
        synchronized(wsLock) {
            wasConnected = isConnected
            isConnected = false
            hadSessionOpen = false
            cancelHandshakeTimeout()
            cancelRotateHandshakeTimeout()
            stopPingLoop()
            prev = ws
            prevRot = rotatingWs
            ws = null
            rotatingWs = null
        }
        runCatching {
            if (prev != null) {
                prev.send(MqttCodec.encodeDisconnect().toByteString())
                prev.close(1000, "bye")
                if (!wasConnected) prev.cancel()
            }
        }
        runCatching { prevRot?.cancel() }
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

data class MqttBrokerProbeResult(
    val ok: Boolean,
    val rttMs: Long,
    val broker: String,
    val detail: String
)

/**
 * Lightweight, non-disruptive TLS WebSocket + MQTT CONNECT/CONNACK reachability probe.
 * Uses an ephemeral client ID so it never collides with or kicks active Tone Relay sessions.
 */
object MqttBrokerProbe {
    fun probe(customBrokerUrl: String = "", timeoutMs: Long = 6_000L): MqttBrokerProbeResult {
        val candidates = if (customBrokerUrl.isNotBlank()) {
            listOf(SharedHelpers.normalizeMqttBrokerUrl(customBrokerUrl))
        } else {
            MqttE2eClient.DEFAULT_BROKERS
        }
        var lastErr = "unreachable"
        var lastBroker = candidates.first()
        for (url in candidates) {
            lastBroker = url
            val res = probeSingle(url, timeoutMs)
            if (res.ok) return res
            lastErr = res.detail
        }
        return MqttBrokerProbeResult(ok = false, rttMs = -1L, broker = lastBroker, detail = lastErr)
    }

    private fun probeSingle(url: String, timeoutMs: Long): MqttBrokerProbeResult {
        val http = OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val latch = java.util.concurrent.CountDownLatch(1)
        val resultRef = java.util.concurrent.atomic.AtomicReference<MqttBrokerProbeResult?>(null)
        val startMs = System.nanoTime() / 1_000_000L
        val clientId = "tone-probe-${UUID.randomUUID().toString().take(8)}"
        var ws: WebSocket? = null
        try {
            val req = Request.Builder()
                .url(url)
                .header("Sec-WebSocket-Protocol", "mqtt")
                .build()
            ws = http.newWebSocket(req, object : WebSocketListener() {
                private var rxBuf = ByteArray(0)

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(MqttCodec.encodeConnect(clientId, keepAliveSec = 15).toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val decoded = MqttE2eClient.appendRxChunk(rxBuf, bytes.toByteArray(), maxBytes = 4096)
                    if (decoded == null) {
                        resultRef.compareAndSet(null, MqttBrokerProbeResult(false, -1L, url, "malformed_packet"))
                        runCatching { webSocket.cancel() }
                        latch.countDown()
                        return
                    }
                    rxBuf = decoded.second
                    for (pkt in decoded.first) {
                        if ((pkt.header and 0xF0) == 0x20) {
                            val rtt = ((System.nanoTime() / 1_000_000L) - startMs).coerceAtLeast(1L)
                            val r = if (pkt.body.size >= 2) {
                                val rc = pkt.body[1].toInt() and 0xFF
                                if (rc == 0) {
                                    MqttBrokerProbeResult(true, rtt, url, "ok")
                                } else {
                                    MqttBrokerProbeResult(false, rtt, url, "connack_rc_$rc")
                                }
                            } else {
                                MqttBrokerProbeResult(false, rtt, url, "malformed_connack")
                            }
                            resultRef.compareAndSet(null, r)
                            runCatching {
                                webSocket.send(MqttCodec.encodeDisconnect().toByteString())
                                webSocket.close(1000, "probe_done")
                            }
                            latch.countDown()
                            return
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    resultRef.compareAndSet(
                        null,
                        MqttBrokerProbeResult(false, -1L, url, "closed_$code")
                    )
                    runCatching { webSocket.close(code, reason) }
                    latch.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    resultRef.compareAndSet(
                        null,
                        MqttBrokerProbeResult(false, -1L, url, "closed_$code")
                    )
                    latch.countDown()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    resultRef.compareAndSet(
                        null,
                        MqttBrokerProbeResult(false, -1L, url, t.message?.take(60) ?: "ws_fail")
                    )
                    latch.countDown()
                }
            })
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return resultRef.get() ?: MqttBrokerProbeResult(false, -1L, url, "timeout")
        } catch (t: Throwable) {
            return MqttBrokerProbeResult(false, -1L, url, t.message?.take(60) ?: "err")
        } finally {
            runCatching { ws?.cancel() }
            runCatching { http.dispatcher.executorService.shutdown() }
            runCatching { http.connectionPool.evictAll() }
        }
    }
}
