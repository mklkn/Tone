package ru.gsmbridge.shared

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class TurnProbeResult(
    val ok: Boolean,
    val rttMs: Long,
    val detail: String,
    val transport: String = ""
)

/**
 * Lightweight RFC 5766 STUN/TURN Allocate probe supporting `turn:` (UDP / TCP) and `turns:` (TLS).
 * Verifies real server reachability AND long-term credentials (401 challenge -> HMAC-SHA1 MESSAGE-INTEGRITY -> 0x0103),
 * then immediately releases the temporary relay allocation via Refresh(lifetime=0).
 */
object TurnProbe {
    private const val STUN_MAGIC_COOKIE = 0x2112A442
    private const val MSG_ALLOCATE_REQUEST = 0x0003
    private const val MSG_ALLOCATE_SUCCESS = 0x0103
    private const val MSG_ALLOCATE_ERROR = 0x0113
    private const val MSG_REFRESH_REQUEST = 0x0004

    private const val ATTR_USERNAME = 0x0006
    private const val ATTR_MESSAGE_INTEGRITY = 0x0008
    private const val ATTR_ERROR_CODE = 0x0009
    private const val ATTR_LIFETIME = 0x000D
    private const val ATTR_REALM = 0x0014
    private const val ATTR_NONCE = 0x0015
    private const val ATTR_REQUESTED_TRANSPORT = 0x0019

    private const val PROTO_UDP: Byte = 17
    private const val DEFAULT_TIMEOUT_MS = 3_500
    private val rng = SecureRandom()

    internal data class ParsedTurnEndpoint(
        val scheme: String, // "turn" | "turns"
        val host: String,
        val port: Int,
        val transport: String // "udp" | "tcp" | "tls" | "auto"
    )

    internal fun parseTurnUrl(rawUrl: String): ParsedTurnEndpoint? {
        val clean = SharedHelpers.sanitizeTurnUrl(rawUrl) ?: return null
        val lower = clean.lowercase(Locale.ROOT)
        val scheme = when {
            lower.startsWith("turns:") -> "turns"
            lower.startsWith("turn:") -> "turn"
            else -> return null
        }
        val query = clean.substringAfter('?', "")
        val hostPortPart = clean.substringAfter(':').substringBefore('?').trim()
        val rawPortStr = when {
            hostPortPart.startsWith("[") -> {
                val close = hostPortPart.indexOf(']')
                if (close <= 1) return null
                val tail = hostPortPart.substring(close + 1)
                when {
                    tail.isEmpty() -> null
                    tail.startsWith(":") -> tail.substring(1)
                    else -> return null
                }
            }
            ':' in hostPortPart -> hostPortPart.substringAfter(':')
            else -> null
        }
        if (rawPortStr != null) {
            val parsedRawPort = rawPortStr.toIntOrNull()
            if (parsedRawPort == null || parsedRawPort !in 1..65535) return null
        }
        val uri = runCatching { URI("https://$hostPortPart") }.getOrNull() ?: return null
        val host = uri.host?.trim('[', ']')?.takeIf { it.isNotBlank() } ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val defaultPort = if (scheme == "turns") 5349 else 3478
        val port = if (uri.port != -1) uri.port else defaultPort
        val qTransport = query.split('&')
            .mapNotNull { kv ->
                val parts = kv.split('=', limit = 2)
                if (parts.size == 2 && parts[0].equals("transport", ignoreCase = true)) {
                    parts[1].trim().lowercase(Locale.ROOT)
                } else null
            }.firstOrNull()
        val transport = when {
            scheme == "turns" -> "tls"
            qTransport == "tcp" -> "tcp"
            qTransport == "udp" -> "udp"
            else -> "auto"
        }
        return ParsedTurnEndpoint(scheme, host, port, transport)
    }

    /** Probes [rawUrl] with optional [user]/[pass]. Never throws. */
    fun probe(
        rawUrl: String,
        user: String = "",
        pass: String = "",
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): TurnProbeResult {
        val ep = parseTurnUrl(rawUrl)
            ?: return TurnProbeResult(false, -1L, "invalid_url")
        val resolvedAddr = try {
            InetAddress.getByName(ep.host)
        } catch (_: UnknownHostException) {
            return TurnProbeResult(false, -1L, "dns_error")
        } catch (t: Throwable) {
            return TurnProbeResult(false, -1L, "dns_${t.javaClass.simpleName}")
        }
        val safeTimeout = timeoutMs.coerceIn(800, 10_000)
        return when (ep.transport) {
            "tls" -> probeStream(resolvedAddr, ep.host, ep.port, user.trim(), pass.trim(), tls = true, timeoutMs = safeTimeout)
            "tcp" -> probeStream(resolvedAddr, ep.host, ep.port, user.trim(), pass.trim(), tls = false, timeoutMs = safeTimeout)
            "udp" -> probeUdp(resolvedAddr, ep.port, user.trim(), pass.trim(), timeoutMs = safeTimeout)
            else -> {
                val udpRes = probeUdp(resolvedAddr, ep.port, user.trim(), pass.trim(), timeoutMs = (safeTimeout * 0.65).toInt().coerceAtLeast(1_200))
                if (udpRes.ok || udpRes.detail.startsWith("auth_") || udpRes.detail.startsWith("turn_err_")) {
                    udpRes
                } else {
                    val tcpRes = probeStream(resolvedAddr, ep.host, ep.port, user.trim(), pass.trim(), tls = false, timeoutMs = (safeTimeout * 0.65).toInt().coerceAtLeast(1_200))
                    if (tcpRes.ok || tcpRes.detail.startsWith("auth_") || tcpRes.detail.startsWith("turn_err_")) tcpRes else udpRes
                }
            }
        }
    }

    private fun probeUdp(
        addr: InetAddress,
        port: Int,
        user: String,
        pass: String,
        timeoutMs: Int
    ): TurnProbeResult {
        val started = System.nanoTime()
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                sock.connect(addr, port)
                runAllocateExchange(
                    transportName = "udp",
                    user = user,
                    pass = pass,
                    startedNs = started,
                    sendAndRecv = { req ->
                        sock.send(DatagramPacket(req, req.size))
                        val buf = ByteArray(2048)
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        buf.copyOf(pkt.length)
                    },
                    sendBestEffort = { req ->
                        runCatching { sock.send(DatagramPacket(req, req.size)) }
                    }
                )
            }
        } catch (_: SocketTimeoutException) {
            TurnProbeResult(false, -1L, "timeout", "udp")
        } catch (t: Throwable) {
            TurnProbeResult(false, -1L, t.message?.take(48) ?: t.javaClass.simpleName, "udp")
        }
    }

    private fun probeStream(
        addr: InetAddress,
        host: String,
        port: Int,
        user: String,
        pass: String,
        tls: Boolean,
        timeoutMs: Int
    ): TurnProbeResult {
        val started = System.nanoTime()
        val transportName = if (tls) "tls" else "tcp"
        var socket: Socket? = null
        return try {
            val raw = Socket()
            socket = raw
            raw.connect(InetSocketAddress(addr, port), timeoutMs)
            raw.soTimeout = timeoutMs
            val active = if (tls) {
                val sf = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = sf.createSocket(raw, host, port, true) as SSLSocket
                socket = ssl
                ssl.soTimeout = timeoutMs
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                ssl
            } else raw
            val out = active.getOutputStream()
            val inp = DataInputStream(active.getInputStream())
            runAllocateExchange(
                transportName = transportName,
                user = user,
                pass = pass,
                startedNs = started,
                sendAndRecv = { req ->
                    out.write(req)
                    out.flush()
                    val header = ByteArray(20)
                    inp.readFully(header)
                    val payloadLen = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    if (payloadLen > 4096) throw IllegalStateException("oversized_stun")
                    val body = ByteArray(payloadLen)
                    if (payloadLen > 0) inp.readFully(body)
                    header + body
                },
                sendBestEffort = { req ->
                    runCatching {
                        out.write(req)
                        out.flush()
                    }
                }
            )
        } catch (_: SocketTimeoutException) {
            TurnProbeResult(false, -1L, "timeout", transportName)
        } catch (t: Throwable) {
            TurnProbeResult(false, -1L, t.message?.take(48) ?: t.javaClass.simpleName, transportName)
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun runAllocateExchange(
        transportName: String,
        user: String,
        pass: String,
        startedNs: Long,
        sendAndRecv: (ByteArray) -> ByteArray,
        sendBestEffort: (ByteArray) -> Unit
    ): TurnProbeResult {
        val tx1 = randomTxId()
        val req1 = buildAllocateRequest(tx1, user = null, realm = null, nonce = null, pass = null)
        val resp1Bytes = sendAndRecv(req1)
        val resp1 = parseStunMessage(resp1Bytes)
            ?: return TurnProbeResult(false, elapsedMs(startedNs), "invalid_response", transportName)
        if (!resp1.txId.contentEquals(tx1)) {
            return TurnProbeResult(false, elapsedMs(startedNs), "tx_mismatch", transportName)
        }
        if (resp1.type == MSG_ALLOCATE_SUCCESS) {
            sendBestEffort(buildRefreshZero(randomTxId(), null, null, null, null))
            return TurnProbeResult(true, elapsedMs(startedNs), "ok", transportName)
        }
        if (resp1.type != MSG_ALLOCATE_ERROR) {
            return TurnProbeResult(false, elapsedMs(startedNs), "unexpected_0x${resp1.type.toString(16)}", transportName)
        }
        val errCode1 = resp1.errorCode
        if (errCode1 == 401 || errCode1 == 438) {
            if (user.isBlank() || pass.isBlank()) {
                return TurnProbeResult(false, elapsedMs(startedNs), "auth_required_401", transportName)
            }
            val realm = resp1.realm.orEmpty()
            val nonce = resp1.nonce.orEmpty()
            if (realm.isBlank() || nonce.isBlank()) {
                return TurnProbeResult(false, elapsedMs(startedNs), "missing_challenge", transportName)
            }
            val tx2 = randomTxId()
            val req2 = buildAllocateRequest(tx2, user = user, realm = realm, nonce = nonce, pass = pass)
            val resp2Bytes = sendAndRecv(req2)
            val resp2 = parseStunMessage(resp2Bytes)
                ?: return TurnProbeResult(false, elapsedMs(startedNs), "invalid_response", transportName)
            if (!resp2.txId.contentEquals(tx2)) {
                return TurnProbeResult(false, elapsedMs(startedNs), "tx_mismatch", transportName)
            }
            if (resp2.type == MSG_ALLOCATE_SUCCESS) {
                sendBestEffort(buildRefreshZero(randomTxId(), user, realm, nonce, pass))
                return TurnProbeResult(true, elapsedMs(startedNs), "ok", transportName)
            }
            val errCode2 = resp2.errorCode
            val detail = if (errCode2 == 401) "auth_failed_401" else "turn_err_$errCode2"
            return TurnProbeResult(false, elapsedMs(startedNs), detail, transportName)
        }
        return TurnProbeResult(false, elapsedMs(startedNs), "turn_err_$errCode1", transportName)
    }

    private fun elapsedMs(startedNs: Long): Long =
        ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)

    private fun randomTxId(): ByteArray = ByteArray(12).also { rng.nextBytes(it) }

    internal fun buildAllocateRequest(
        txId: ByteArray,
        user: String?,
        realm: String?,
        nonce: String?,
        pass: String?
    ): ByteArray {
        val attrs = ByteArrayOutputStream()
        writeAttr(attrs, ATTR_REQUESTED_TRANSPORT, byteArrayOf(PROTO_UDP, 0, 0, 0))
        return buildStunMessage(MSG_ALLOCATE_REQUEST, txId, attrs, user, realm, nonce, pass)
    }

    private fun buildRefreshZero(
        txId: ByteArray,
        user: String?,
        realm: String?,
        nonce: String?,
        pass: String?
    ): ByteArray {
        val attrs = ByteArrayOutputStream()
        writeAttr(attrs, ATTR_LIFETIME, byteArrayOf(0, 0, 0, 0))
        return buildStunMessage(MSG_REFRESH_REQUEST, txId, attrs, user, realm, nonce, pass)
    }

    private fun buildStunMessage(
        msgType: Int,
        txId: ByteArray,
        attrs: ByteArrayOutputStream,
        user: String?,
        realm: String?,
        nonce: String?,
        pass: String?
    ): ByteArray {
        val sign = !user.isNullOrBlank() && !realm.isNullOrBlank() && !nonce.isNullOrBlank() && !pass.isNullOrBlank()
        if (sign) {
            writeAttr(attrs, ATTR_USERNAME, user!!.toByteArray(Charsets.UTF_8))
            writeAttr(attrs, ATTR_REALM, realm!!.toByteArray(Charsets.UTF_8))
            writeAttr(attrs, ATTR_NONCE, nonce!!.toByteArray(Charsets.UTF_8))
        }
        val bodyBeforeIntegrity = attrs.toByteArray()
        val finalLen = bodyBeforeIntegrity.size + if (sign) 24 else 0
        val header = ByteBuffer.allocate(20).apply {
            putShort(msgType.toShort())
            putShort(finalLen.toShort())
            putInt(STUN_MAGIC_COOKIE)
            put(txId, 0, 12)
        }.array()
        if (!sign) return header + bodyBeforeIntegrity
        val key = computeLongTermKey(user!!, realm!!, pass!!)
        val hmac = computeHmacSha1(key, header + bodyBeforeIntegrity)
        val out = ByteArrayOutputStream(20 + finalLen)
        out.write(header)
        out.write(bodyBeforeIntegrity)
        writeAttr(out, ATTR_MESSAGE_INTEGRITY, hmac)
        return out.toByteArray()
    }

    internal fun computeLongTermKey(user: String, realm: String, pass: String): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        return md.digest("$user:$realm:$pass".toByteArray(Charsets.UTF_8))
    }

    internal fun computeHmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    internal fun writeAttr(out: ByteArrayOutputStream, type: Int, value: ByteArray) {
        out.write((type ushr 8) and 0xFF)
        out.write(type and 0xFF)
        out.write((value.size ushr 8) and 0xFF)
        out.write(value.size and 0xFF)
        out.write(value)
        val pad = (4 - (value.size % 4)) % 4
        for (i in 0 until pad) out.write(0)
    }

    internal data class StunParsed(
        val type: Int,
        val txId: ByteArray,
        val errorCode: Int,
        val realm: String?,
        val nonce: String?
    )

    internal fun parseStunMessage(bytes: ByteArray): StunParsed? {
        if (bytes.size < 20) return null
        val buf = ByteBuffer.wrap(bytes)
        val type = buf.short.toInt() and 0xFFFF
        val len = buf.short.toInt() and 0xFFFF
        val cookie = buf.int
        if (cookie != STUN_MAGIC_COOKIE) return null
        if (20 + len > bytes.size) return null
        val txId = ByteArray(12)
        buf.get(txId)
        var pos = 20
        val end = 20 + len
        var errorCode = 0
        var realm: String? = null
        var nonce: String? = null
        while (pos + 4 <= end) {
            val aType = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            val aLen = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + aLen > end) break
            when (aType) {
                ATTR_ERROR_CODE -> if (aLen >= 4) {
                    val cls = bytes[pos + 2].toInt() and 0x07
                    val num = bytes[pos + 3].toInt() and 0xFF
                    errorCode = cls * 100 + num
                }
                ATTR_REALM -> realm = String(bytes, pos, aLen, Charsets.UTF_8)
                ATTR_NONCE -> nonce = String(bytes, pos, aLen, Charsets.UTF_8)
            }
            val padded = (aLen + 3) and 0xFFFC
            pos += padded
        }
        return StunParsed(type, txId, errorCode, realm, nonce)
    }
}
