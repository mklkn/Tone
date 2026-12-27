package ru.gsmbridge.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Blind E2E WebSocket client for Cloudflare Workers and self-hosted VPS relays. */
class CfE2eWsClient(
    private val config: BridgeConfig,
    private val onControl: (type: String, payload: JSONObject) -> Unit,
    private val onMessage: (type: String, payload: JSONObject) -> Unit,
    private val onStateChange: (connected: Boolean, detail: String) -> Unit,
    private val mode: String = config.mode,
    private val onLog: ((String) -> Unit)? = null,
    private val profile: TransportProfile? = null
) {
    private val effectiveMode = profile?.type?.ifBlank { null } ?: mode
    private val isVps = effectiveMode == "vps"
    private val label = if (isVps) "VPS" else "Cloudflare"
    private val rotateThresholdBytes = if (isVps) 0L else CF_ROTATE_THRESHOLD_BYTES
    private val e2eKey = MqttE2eCodec.deriveKey(profile?.e2eKey?.ifBlank { null } ?: config.bearerToken)
    private val replay = ReplayGuard()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(if (isVps) 20L else 10L, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val wsLock = Any()
    private val handoffScheduler = Executors.newSingleThreadScheduledExecutor()
    private var handoffTimeoutFuture: ScheduledFuture<*>? = null
    private var ageRotateFuture: ScheduledFuture<*>? = null
    private data class QueuedFrame(val text: String, val priority: Boolean)
    private val handoffQueue = ArrayDeque<QueuedFrame>()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var rotatingWs: WebSocket? = null
    @Volatile private var drainingWs: WebSocket? = null
    @Volatile private var socketBytes: Long = 0L
    @Volatile private var socketOpenedMonoMs: Long = 0L
    @Volatile private var freezeRotationUntilMonoMs: Long = 0L
    @Volatile private var lastRotateAttemptMonoMs: Long = 0L
    @Volatile private var lastRotateFailMonoMs: Long = 0L
    @Volatile private var cachedReq: Request? = null
    @Volatile private var cachedRotateReq: Request? = null
    @Volatile private var closedByUser = false
    @Volatile private var disposed = false
    @Volatile var isConnected: Boolean = false
        private set

    private fun monoMs(): Long = SharedHelpers.monoMs()

    private fun ensureAgeWatcherStarted() {
        if (rotateThresholdBytes <= 0L || ageRotateFuture != null || disposed || handoffScheduler.isShutdown) return
        runCatching {
            ageRotateFuture = handoffScheduler.scheduleAtFixedRate({
                if (!disposed && !closedByUser && isConnected) {
                    maybeStartRotation(rotateThresholdBytes)
                }
            }, 10L, 10L, TimeUnit.SECONDS)
        }
    }

    private fun cancelHandoffTimeoutLocked() {
        handoffTimeoutFuture?.cancel(false)
        handoffTimeoutFuture = null
    }

    private fun scheduleHandoffTimeoutLocked() {
        cancelHandoffTimeoutLocked()
        if (disposed || handoffScheduler.isShutdown) return
        runCatching {
            handoffTimeoutFuture = handoffScheduler.schedule({
                val lost = synchronized(wsLock) {
                    if (disposed || closedByUser || ws != null) false
                    else {
                        rotatingWs?.cancel()
                        rotatingWs = null
                        handoffQueue.clear()
                        isConnected = false
                        true
                    }
                }
                if (lost) onStateChange(false, "$label rotation handoff timeout")
            }, 4_000L, TimeUnit.MILLISECONDS)
        }
    }

    private fun createListener(isRotation: Boolean): WebSocketListener = object : WebSocketListener() {
        private var welcomeSeen = false
        private fun isInboundAllowed(socket: WebSocket): Boolean =
            synchronized(wsLock) { ws === socket || drainingWs === socket }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (isRotation) {
                var replaced: WebSocket? = null
                var flushedBytes = 0L
                val promoted = synchronized(wsLock) {
                    if (rotatingWs !== webSocket || disposed || closedByUser) {
                        if (rotatingWs === webSocket) rotatingWs = null
                        false
                    } else {
                        replaced = ws
                        if (replaced != null) drainingWs = replaced
                        ws = webSocket
                        rotatingWs = null
                        cancelHandoffTimeoutLocked()
                        socketBytes = 0L
                        socketOpenedMonoMs = monoMs()
                        isConnected = true
                        while (handoffQueue.isNotEmpty()) {
                            val frame = handoffQueue.removeFirst()
                            if (webSocket.send(frame.text)) {
                                flushedBytes += frame.text.length.toLong() + FRAME_OVERHEAD_BYTES
                            }
                        }
                        true
                    }
                }
                if (!promoted) {
                    runCatching { webSocket.cancel() }
                    return
                }
                onLog?.invoke("$label WSS rotated seamlessly")
                if (flushedBytes > 0L) accountBytes(flushedBytes)
                runCatching { replaced?.close(1000, "rotated") }
                return
            }
            val opened = synchronized(wsLock) {
                if (ws !== webSocket || disposed) false
                else {
                    cancelHandoffTimeoutLocked()
                    handoffQueue.clear()
                    drainingWs = null
                    isConnected = true
                    socketBytes = 0L
                    socketOpenedMonoMs = monoMs()
                    true
                }
            }
            if (opened) {
                ensureAgeWatcherStarted()
                onStateChange(true, "$label WSS+E2E online")
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isInboundAllowed(webSocket)) return
            val isPrimary = synchronized(wsLock) { ws === webSocket }
            try {
                val ctrl = SharedHelpers.parseRelayControl(text)
                if (ctrl != null) {
                    if (ctrl.first == "relay.welcome") {
                        if (welcomeSeen) return
                        welcomeSeen = true
                    }
                    onControl(ctrl.first, ctrl.second)
                    return
                }
                val opened = MqttE2eCodec.openEnvelope(
                    e2eKey, "c2s", replay, text.toByteArray(Charsets.UTF_8)
                )
                if (opened == null) {
                    onLog?.invoke("$label WebRTC/E2E decrypt or replay drop (${text.length}B)")
                    return
                }
                onMessage(opened.first, opened.second)
            } finally {
                if (isPrimary) accountBytes(text.length.toLong() + FRAME_OVERHEAD_BYTES)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            var shouldLog = false
            synchronized(wsLock) {
                if (ws === webSocket) {
                    val replacedByOwnRotation = isReplacedByActiveRotation(
                        code, reason, rotatingWs != null, disposed || closedByUser
                    )
                    if (replacedByOwnRotation) {
                        // Move socket out of `ws` immediately so outbound frames queue into handoffQueue
                        // instead of failing send() while the peer-side close completes.
                        ws = null
                        drainingWs = webSocket
                        scheduleHandoffTimeoutLocked()
                    } else {
                        shouldLog = true
                    }
                }
            }
            if (shouldLog) {
                onLog?.invoke("$label closing ($code): $reason")
            }
            runCatching { webSocket.close(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            var notifyDownDetail: String? = null
            var rotateLog: String? = null
            synchronized(wsLock) {
                if (drainingWs === webSocket) {
                    drainingWs = null
                }
                if (rotatingWs === webSocket) {
                    rotatingWs = null
                    lastRotateFailMonoMs = monoMs()
                    if (ws == null) {
                        cancelHandoffTimeoutLocked()
                        handoffQueue.clear()
                        isConnected = false
                        notifyDownDetail = "$label rotate closed ($code): $reason"
                    } else {
                        rotateLog = "$label WSS rotate closed ($code): $reason"
                    }
                } else if (ws === webSocket) {
                    ws = null
                    if (isReplacedByActiveRotation(code, reason, rotatingWs != null, disposed || closedByUser)) {
                        // Cloudflare DO closed old socket milliseconds before new socket's 101 arrived: keep session live.
                        scheduleHandoffTimeoutLocked()
                    } else {
                        cancelHandoffTimeoutLocked()
                        handoffQueue.clear()
                        isConnected = false
                        notifyDownDetail = "$label closed ($code): $reason"
                    }
                }
            }
            rotateLog?.let { onLog?.invoke(it) }
            notifyDownDetail?.let { onStateChange(false, it) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val httpSuffix = response?.let { " HTTP ${it.code}" }.orEmpty()
            var notifyDownDetail: String? = null
            var rotateLog: String? = null
            synchronized(wsLock) {
                if (drainingWs === webSocket) {
                    drainingWs = null
                }
                if (rotatingWs === webSocket) {
                    rotatingWs = null
                    lastRotateFailMonoMs = monoMs()
                    if (ws == null) {
                        cancelHandoffTimeoutLocked()
                        handoffQueue.clear()
                        isConnected = false
                        notifyDownDetail = "$label rotate error$httpSuffix: ${t.message}"
                    } else {
                        rotateLog = "$label WSS rotate failed$httpSuffix: ${t.message}"
                    }
                } else if (ws === webSocket) {
                    ws = null
                    if (rotatingWs != null && !disposed && !closedByUser) {
                        scheduleHandoffTimeoutLocked()
                    } else {
                        cancelHandoffTimeoutLocked()
                        handoffQueue.clear()
                        isConnected = false
                        notifyDownDetail = "$label error$httpSuffix: ${t.message}"
                    }
                }
            }
            rotateLog?.let { onLog?.invoke(it) }
            notifyDownDetail?.let { onStateChange(false, it) }
        }
    }

    private fun accountBytes(delta: Long) {
        if (delta <= 0L || rotateThresholdBytes <= 0L) return
        val total = synchronized(wsLock) {
            socketBytes += delta
            socketBytes
        }
        if (total >= rotateThresholdBytes) {
            maybeStartRotation(rotateThresholdBytes)
        }
    }

    /** Proactively rotates Cloudflare WS if at least [minBytes] were transferred on the current socket. */
    fun rotateIfBytesAtLeast(minBytes: Long) {
        if (rotateThresholdBytes <= 0L) return
        maybeStartRotation(minBytes.coerceAtLeast(1L))
    }

    /** Pauses routine Cloudflare WS rotation during WebRTC call setup while enforcing a hard 12 KB cap. */
    fun freezeRotationForMs(durationMs: Long) {
        if (rotateThresholdBytes <= 0L) return
        val until = monoMs() + durationMs.coerceIn(0L, 20_000L)
        synchronized(wsLock) {
            if (until > freezeRotationUntilMonoMs) freezeRotationUntilMonoMs = until
        }
    }

    private fun maybeStartRotation(minBytes: Long) {
        val now = monoMs()
        var startErr: Throwable? = null
        synchronized(wsLock) {
            if (disposed || closedByUser || !isConnected || ws == null || rotatingWs != null) return
            if (!shouldRotateSocket(
                    thresholdBytes = rotateThresholdBytes,
                    currentBytes = socketBytes,
                    minBytes = minBytes,
                    lastAttemptMonoMs = lastRotateAttemptMonoMs,
                    lastFailMonoMs = lastRotateFailMonoMs,
                    nowMonoMs = now,
                    socketOpenedMonoMs = socketOpenedMonoMs,
                    freezeUntilMonoMs = freezeRotationUntilMonoMs
                )
            ) {
                return
            }
            val r = cachedRotateReq ?: cachedReq ?: return
            lastRotateAttemptMonoMs = now
            runCatching {
                rotatingWs = client.newWebSocket(r, createListener(isRotation = true))
            }.onFailure { err ->
                rotatingWs = null
                lastRotateFailMonoMs = monoMs()
                startErr = err
            }
        }
        startErr?.let { err ->
            onLog?.invoke("$label WSS rotate start err: ${err.message}")
        }
    }

    internal fun resolveEndpoint(): Pair<String, String> {
        val baseUrl = profile?.addr?.ifBlank { null }
            ?: if (isVps) config.serverBaseUrl else config.cfWorkerUrl
        val wsUrl = SharedHelpers.buildRelayWsUrl(baseUrl, "/ws/bridge/phone")
        val phoneToken = profile?.relayPhoneToken?.ifBlank { null }
            ?: if (isVps) config.vpsPhoneToken else config.cfPhoneToken
        return wsUrl to phoneToken
    }

    fun connect() {
        if (disposed) return
        closedByUser = false
        val (wsUrl, phoneToken) = resolveEndpoint()
        if (wsUrl.isBlank() || phoneToken.isBlank()) {
            onLog?.invoke("$label invalid URL or token")
            onStateChange(false, "$label URL or token not set")
            return
        }
        val req = runCatching {
            Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer $phoneToken")
                .build()
        }.getOrElse { err ->
            onLog?.invoke("$label invalid URL or token: ${err.message}")
            onStateChange(false, "invalid URL or token")
            return
        }
        val rotUrl = if ('?' in wsUrl) "$wsUrl&rotate=1" else "$wsUrl?rotate=1"
        val rotReq = runCatching {
            Request.Builder()
                .url(rotUrl)
                .header("Authorization", "Bearer $phoneToken")
                .build()
        }.getOrNull() ?: req
        cachedReq = req
        cachedRotateReq = rotReq
        var prev: WebSocket? = null
        var prevRot: WebSocket? = null
        var prevDrain: WebSocket? = null
        val created = runCatching {
            synchronized(wsLock) {
                if (disposed) return
                prev = ws
                prevRot = rotatingWs
                prevDrain = drainingWs
                ws = null
                rotatingWs = null
                drainingWs = null
                socketBytes = 0L
                isConnected = false
                ws = client.newWebSocket(req, createListener(isRotation = false))
            }
        }
        prev?.cancel()
        prevRot?.cancel()
        prevDrain?.cancel()
        created.onFailure { err ->
            isConnected = false
            onLog?.invoke("$label connect failed: ${err.message}")
            onStateChange(false, "invalid URL or token")
        }
    }

    private fun enqueueHandoffLocked(text: String, priority: Boolean) {
        if (handoffQueue.size >= MAX_HANDOFF_QUEUE) {
            // Preserve critical signaling frames (answer/offer/relay/sms); evict oldest low-priority ICE first.
            val dropIdx = handoffQueue.indexOfFirst { !it.priority }
            if (dropIdx >= 0) {
                handoffQueue.removeAt(dropIdx)
            } else if (!priority) {
                return
            } else {
                handoffQueue.removeFirst()
            }
        }
        handoffQueue.addLast(QueuedFrame(text, priority))
    }

    private fun sendRawFrame(text: String, priority: Boolean = true): Boolean {
        if (!isConnected || disposed) return false
        val socket = synchronized(wsLock) {
            val cur = ws
            if (cur != null) {
                cur
            } else if (rotatingWs != null && !closedByUser) {
                enqueueHandoffLocked(text, priority)
                return true
            } else {
                null
            }
        } ?: return false
        val ok = socket.send(text)
        if (ok) accountBytes(text.length.toLong() + FRAME_OVERHEAD_BYTES)
        return ok
    }

    fun send(type: String, payload: JSONObject): Boolean {
        val sealed = MqttE2eCodec.sealEnvelope(e2eKey, "s2c", type, payload)
        val isHighPrio = type != "webrtc.ice" ||
            payload.optString("candidate").contains("typ relay", ignoreCase = true)
        return sendRawFrame(String(sealed, Charsets.UTF_8), priority = isHighPrio)
    }

    fun sendControl(type: String): Boolean =
        sendRawFrame(JSONObject().put("type", type).toString(), priority = true)

    fun requestIceRefresh(): Boolean = sendControl("relay.ice_request")

    fun hasActiveSocket(): Boolean = synchronized(wsLock) { ws != null || rotatingWs != null }

    fun disconnect() {
        closedByUser = true
        disposed = true
        val wasConnected: Boolean
        val prev: WebSocket?
        val prevRot: WebSocket?
        val prevDrain: WebSocket?
        synchronized(wsLock) {
            wasConnected = isConnected
            isConnected = false
            cancelHandoffTimeoutLocked()
            ageRotateFuture?.cancel(false)
            ageRotateFuture = null
            handoffQueue.clear()
            prev = ws
            prevRot = rotatingWs
            prevDrain = drainingWs
            ws = null
            rotatingWs = null
            drainingWs = null
        }
        if (!wasConnected) prev?.cancel() else prev?.close(1000, "stopped")
        prevRot?.cancel()
        prevDrain?.cancel()
        handoffScheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    fun shouldReconnect(): Boolean = !closedByUser && !disposed

    companion object {
        const val CF_ROTATE_THRESHOLD_BYTES = 4_000L
        const val CF_ROTATE_PRECALL_BYTES = 2_000L
        const val CF_ROTATE_HARD_CAP_BYTES = 12_000L
        const val MAX_SOCKET_AGE_MS = 45_000L
        private const val FRAME_OVERHEAD_BYTES = 128L
        private const val MAX_HANDOFF_QUEUE = 64
        private const val MIN_ROTATE_INTERVAL_MS = 600L
        private const val ROTATE_FAIL_BACKOFF_MS = 5_000L

        internal fun isReplacedByActiveRotation(
            code: Int,
            reason: String,
            hasRotatingSocket: Boolean,
            stopping: Boolean
        ): Boolean = !stopping && hasRotatingSocket && code == 4000 && reason == "replaced"

        internal fun shouldRotateSocket(
            thresholdBytes: Long,
            currentBytes: Long,
            minBytes: Long,
            lastAttemptMonoMs: Long,
            lastFailMonoMs: Long,
            nowMonoMs: Long,
            socketOpenedMonoMs: Long = 0L,
            maxAgeMs: Long = MAX_SOCKET_AGE_MS,
            freezeUntilMonoMs: Long = 0L
        ): Boolean {
            if (thresholdBytes <= 0L) return false
            val sinceAttempt = if (lastAttemptMonoMs > 0L) nowMonoMs - lastAttemptMonoMs else Long.MAX_VALUE
            val sinceFail = if (lastFailMonoMs > 0L) nowMonoMs - lastFailMonoMs else Long.MAX_VALUE
            val ageMs = if (socketOpenedMonoMs > 0L) nowMonoMs - socketOpenedMonoMs else 0L
            return SharedHelpers.shouldRotateRelaySocket(
                bytesOnSocket = currentBytes,
                socketAgeMs = ageMs,
                sinceLastRotateMs = sinceAttempt,
                sinceLastFailMs = sinceFail,
                nowMonoMs = nowMonoMs,
                freezeUntilMonoMs = freezeUntilMonoMs,
                byteThreshold = minBytes.coerceAtLeast(1L),
                hardByteCap = CF_ROTATE_HARD_CAP_BYTES,
                ageThresholdMs = if (socketOpenedMonoMs > 0L) maxAgeMs else 0L,
                minIntervalMs = MIN_ROTATE_INTERVAL_MS,
                failBackoffMs = ROTATE_FAIL_BACKOFF_MS
            )
        }
        /**
         * One-shot non-disruptive relay verification: connects to /ws/bridge/phone with [phoneToken],
         * waits for relay.welcome, extracts client_token, and immediately closes the probe socket.
         */
        fun probeRelayWelcome(
            mode: String,
            baseUrl: String,
            phoneToken: String,
            timeoutMs: Long = 10_000L
        ): Pair<String?, String> {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val cleanTok = phoneToken.trim()
            if (cleanUrl.isBlank() || cleanTok.isBlank()) return null to "empty_url_or_token"
            val wsUrl = SharedHelpers.buildRelayWsUrl(cleanUrl, "/ws/bridge/phone")
            if (wsUrl.isBlank()) return null to "invalid_url"
            val req = runCatching {
                Request.Builder()
                    .url(wsUrl)
                    .header("Authorization", "Bearer $cleanTok")
                    .build()
            }.getOrElse { return null to "invalid_url" }

            val http = OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val latch = java.util.concurrent.CountDownLatch(1)
            val resultRef = java.util.concurrent.atomic.AtomicReference<Pair<String?, String>?>(null)
            var probeWs: WebSocket? = null
            try {
                probeWs = http.newWebSocket(req, object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val ctrl = SharedHelpers.parseRelayControl(text) ?: return
                        if (ctrl.first == "relay.welcome") {
                            val ct = ctrl.second.optString("client_token").trim()
                            val res = if (ct.isNotBlank()) ct to "ok" else null to "missing_client_token"
                            resultRef.compareAndSet(null, res)
                            runCatching { webSocket.close(1000, "probe_done") }
                            latch.countDown()
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        resultRef.compareAndSet(null, null to "closed_${code}${if (reason.isNotBlank()) ":$reason" else ""}")
                        runCatching { webSocket.close(code, reason) }
                        latch.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        resultRef.compareAndSet(null, null to "closed_${code}${if (reason.isNotBlank()) ":$reason" else ""}")
                        latch.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val detail = if (response != null) "http_${response.code}" else (t.message?.take(60) ?: "connect_error")
                        resultRef.compareAndSet(null, null to detail)
                        latch.countDown()
                    }
                })
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                return resultRef.get() ?: (null to "timeout")
            } catch (t: Throwable) {
                return null to (t.message?.take(60) ?: "probe_error")
            } finally {
                runCatching { probeWs?.cancel() }
                runCatching { http.dispatcher.executorService.shutdown() }
                runCatching { http.connectionPool.evictAll() }
            }
        }
    }
}
