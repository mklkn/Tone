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
import java.util.LinkedHashSet
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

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

class ReplayGuard(private val maxSize: Int = 128) {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun accept(id: String, tsMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (id.isBlank() || abs(nowMs - tsMs) > MqttE2eCodec.MAX_TS_SKEW_MS) return false
        if (!seen.add(id)) return false
        while (seen.size > maxSize) {
            val it = seen.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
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

    fun encodeConnect(clientId: String, keepAliveSec: Int = 30): ByteArray {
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

    fun decodeNext(buffer: ByteArray): Packet? {
        if (buffer.size < 2) return null
        var multiplier = 1
        var value = 0
        var idx = 1
        while (true) {
            if (idx >= buffer.size) return null
            val encoded = buffer[idx].toInt() and 0xFF
            value += (encoded and 127) * multiplier
            idx++
            if ((encoded and 128) == 0) break
            multiplier *= 128
            if (multiplier > 128 * 128 * 128) return null
        }
        val total = idx + value
        if (buffer.size < total) return null
        return Packet(buffer[0].toInt() and 0xFF, buffer.copyOfRange(idx, total), total)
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
    private val onLog: (String) -> Unit
) {
    companion object {
        const val MAX_RX_BUF_BYTES = 262_144
        val DEFAULT_BROKERS = listOf(
            "wss://broker.emqx.io:8084/mqtt",
            "wss://broker.hivemq.com:8884/mqtt"
        )

        /** Appends incoming bytes and decodes complete MQTT packets; returns null on buffer overflow. */
        fun appendRxChunk(rxBuf: ByteArray, chunk: ByteArray, maxBytes: Int = MAX_RX_BUF_BYTES): Pair<List<MqttCodec.Packet>, ByteArray>? {
            if (rxBuf.size + chunk.size > maxBytes) return null
            val combined = ByteArray(rxBuf.size + chunk.size)
            System.arraycopy(rxBuf, 0, combined, 0, rxBuf.size)
            System.arraycopy(chunk, 0, combined, rxBuf.size, chunk.size)
            val packets = mutableListOf<MqttCodec.Packet>()
            var rem = combined
            while (true) {
                val pkt = MqttCodec.decodeNext(rem) ?: break
                packets.add(pkt)
                rem = rem.copyOfRange(pkt.consumed, rem.size)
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
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val wsLock = Any()
    private val rxLock = Any()
    private var rxBuf = ByteArray(0)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var brokerIdx = 0
    @Volatile private var closedByUser = false
    @Volatile private var disposed = false
    @Volatile var isConnected = false
        private set
    @Volatile private var lastPingRespMs = 0L
    private var pingFuture: ScheduledFuture<*>? = null

    fun hasActiveSocket(): Boolean = synchronized(wsLock) { ws != null }

    fun connect() {
        if (disposed) return
        closedByUser = false
        val url = brokers[brokerIdx % brokers.size]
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
        var openError: Throwable? = null
        synchronized(wsLock) {
            if (disposed) return
            prev = ws
            synchronized(rxLock) { rxBuf = ByteArray(0) }
            ws = runCatching {
                http.newWebSocket(req, object : WebSocketListener() {
                    private fun isCurrent(socket: WebSocket): Boolean = synchronized(wsLock) { ws === socket }

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!isCurrent(webSocket)) return
                        val cid = "tone-$role-${UUID.randomUUID().toString().take(8)}"
                        webSocket.send(MqttCodec.encodeConnect(cid).toByteString())
                        onLog("MQTT WS opened ($url), authenticating...")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (!isCurrent(webSocket)) return
                        handleRawBytes(webSocket, bytes.toByteArray())
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        handleDisconnect(webSocket, "MQTT closed ($code): $reason")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        handleDisconnect(webSocket, "MQTT error ($url): ${t.message}")
                    }
                })
            }.getOrElse { e ->
                openError = e
                null
            }
        }
        prev?.cancel()
        openError?.let { e ->
            onLog("MQTT failed to open WebSocket ($url): ${e.message}")
            onStateChange(false, "invalid broker URL")
        }
    }

    private fun handleDisconnect(socket: WebSocket, detail: String) {
        synchronized(wsLock) {
            if (ws !== socket) return
            ws = null
        }
        stopPingLoop()
        isConnected = false
        if (!closedByUser && brokers.size > 1) {
            brokerIdx = (brokerIdx + 1) % brokers.size
        }
        onStateChange(false, detail)
    }

    private fun handleRawBytes(socket: WebSocket, chunk: ByteArray) {
        val decoded = synchronized(rxLock) {
            appendRxChunk(rxBuf, chunk)?.also { rxBuf = it.second }
                ?: run { rxBuf = ByteArray(0); null }
        }
        if (decoded == null) {
            onLog("MQTT: rx buffer overflow (> $MAX_RX_BUF_BYTES B), reconnecting")
            socket.close(1009, "rx_overflow")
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
                        isConnected = true
                        lastPingRespMs = System.currentTimeMillis()
                        startPingLoop()
                        onStateChange(true, "MQTT+E2E online (${brokers[brokerIdx % brokers.size]})")
                    } else {
                        onLog("MQTT SUBACK rejected")
                        socket.close(1002, "suback error")
                    }
                }
                0xD0 -> lastPingRespMs = System.currentTimeMillis()
                0x30 -> { // PUBLISH
                    val (_, payload) = MqttCodec.decodePublish(pkt.header, pkt.body) ?: continue
                    val (type, body) = MqttE2eCodec.openEnvelope(key, subDir, replay, payload) ?: continue
                    onMessage(type, body)
                }
            }
        }
    }

    fun send(type: String, payload: JSONObject): Boolean {
        val socket = synchronized(wsLock) { ws } ?: return false
        if (!isConnected || disposed) return false
        val encrypted = MqttE2eCodec.sealEnvelope(key, pubDir, type, payload)
        if (encrypted.size > MqttE2eCodec.MAX_ENCRYPTED_BYTES) {
            onLog("MQTT: skipped $type (${encrypted.size} B > limit ${MqttE2eCodec.MAX_ENCRYPTED_BYTES} B)")
            return false
        }
        return socket.send(MqttCodec.encodePublish(pubTopic, encrypted).toByteString())
    }

    private fun startPingLoop() {
        stopPingLoop()
        if (disposed || scheduler.isShutdown) return
        runCatching {
            pingFuture = scheduler.scheduleAtFixedRate({
                val socket = synchronized(wsLock) { ws } ?: return@scheduleAtFixedRate
                if (!isConnected || disposed) return@scheduleAtFixedRate
                if (System.currentTimeMillis() - lastPingRespMs > 60_000L) {
                    onLog("MQTT ping timeout — reconnecting")
                    socket.cancel()
                    return@scheduleAtFixedRate
                }
                socket.send(MqttCodec.encodePingReq().toByteString())
            }, 25, 25, TimeUnit.SECONDS)
        }
    }

    private fun stopPingLoop() {
        pingFuture?.cancel(false)
        pingFuture = null
    }

    fun disconnect() {
        closedByUser = true
        disposed = true
        isConnected = false
        stopPingLoop()
        val prev = synchronized(wsLock) { ws.also { ws = null } }
        runCatching {
            prev?.send(MqttCodec.encodeDisconnect().toByteString())
            prev?.close(1000, "bye")
        }
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
