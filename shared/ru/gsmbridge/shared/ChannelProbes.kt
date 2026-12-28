package ru.gsmbridge.shared

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

data class ChannelProbeResult(
    val ok: Boolean,
    val rttMs: Long,
    val detail: String,
    val checkedAtMonoMs: Long = SharedHelpers.monoMs(),
    val authOk: Boolean? = null,
    val phoneOnline: Boolean? = null,
    val serverListening: Boolean? = null
)

/**
 * Lightweight, non-disruptive reachability & latency probes for backup channels:
 * - Cloudflare / VPS: HTTPS GET /healthz
 * - Tone Relay (MQTT): MqttBrokerProbe (WSS CONNECT/CONNACK)
 * - Tailscale (P2P): TCP connect RTT to Tailscale IP (both connect and instant peer ECONNREFUSED prove live WireGuard tunnel)
 */
object ChannelProbes {

    fun probeHttpHealth(baseUrl: String, timeoutMs: Long = 5_000L): ChannelProbeResult {
        val wsUrl = SharedHelpers.buildRelayWsUrl(baseUrl, "/healthz")
        if (wsUrl.isBlank()) return ChannelProbeResult(false, -1L, "empty_url")
        val target = when {
            wsUrl.startsWith("wss://", ignoreCase = true) -> "https://" + wsUrl.substring(6)
            wsUrl.startsWith("ws://", ignoreCase = true) -> "http://" + wsUrl.substring(5)
            else -> wsUrl
        }
        val http = OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return try {
            var lastRes: ChannelProbeResult? = null
            for (attempt in 1..2) {
                val attemptStart = SharedHelpers.monoMs()
                val res = try {
                    val req = Request.Builder()
                        .url(target)
                        .header("User-Agent", "Tone-Probe")
                        .get()
                        .build()
                    http.newCall(req).execute().use { resp ->
                        val rtt = (SharedHelpers.monoMs() - attemptStart).coerceAtLeast(1L)
                        if (resp.isSuccessful) {
                            val bodyStr = runCatching { resp.peekBody(4096L).string() }.getOrDefault("")
                            val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                            if (json?.optBoolean("ok", false) == true) {
                                ChannelProbeResult(true, rtt, "ok")
                            } else {
                                ChannelProbeResult(false, rtt, "invalid_health_body")
                            }
                        } else {
                            ChannelProbeResult(false, rtt, "http_${resp.code}")
                        }
                    }
                } catch (t: Throwable) {
                    ChannelProbeResult(false, -1L, t.message?.take(48) ?: t.javaClass.simpleName)
                }
                lastRes = res
                if (res.ok) return res
                if (attempt == 1) runCatching { Thread.sleep(350L) }
            }
            lastRes ?: ChannelProbeResult(false, -1L, "probe_failed")
        } finally {
            runCatching { http.dispatcher.executorService.shutdown() }
            runCatching { http.connectionPool.evictAll() }
        }
    }

    /**
     * Authenticated Cloudflare / VPS relay probe: queries GET /status with client token to verify
     * both authorization and Durable Object reachability (+ live server presence). Gracefully falls back
     * to GET /healthz when talking to an older Worker or VPS relay that returns 404/405/426.
     */
    fun probeRelayStatus(
        baseUrl: String,
        clientToken: String,
        timeoutMs: Long = 5_000L
    ): ChannelProbeResult {
        val cleanToken = clientToken.trim()
        if (cleanToken.isEmpty()) return probeHttpHealth(baseUrl, timeoutMs)
        val wsUrl = SharedHelpers.buildRelayWsUrl(baseUrl, "/status")
        if (wsUrl.isBlank()) return ChannelProbeResult(false, -1L, "empty_url")
        val target = when {
            wsUrl.startsWith("wss://", ignoreCase = true) -> "https://" + wsUrl.substring(6)
            wsUrl.startsWith("ws://", ignoreCase = true) -> "http://" + wsUrl.substring(5)
            else -> wsUrl
        }
        val http = OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var fallbackToHealthz = false
        val result = try {
            var lastRes: ChannelProbeResult? = null
            for (attempt in 1..2) {
                val attemptStart = SharedHelpers.monoMs()
                val res = try {
                    val req = Request.Builder()
                        .url(target)
                        .header("User-Agent", "Tone-Probe")
                        .header("Authorization", "Bearer $cleanToken")
                        .header("X-Web-Token", cleanToken)
                        .get()
                        .build()
                    http.newCall(req).execute().use { resp ->
                        val rtt = (SharedHelpers.monoMs() - attemptStart).coerceAtLeast(1L)
                        when {
                            resp.isSuccessful -> {
                                val bodyStr = runCatching { resp.peekBody(4096L).string() }.getOrDefault("")
                                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                                if (json == null) {
                                    fallbackToHealthz = true
                                    null
                                } else {
                                    val ok = json.optBoolean("ok", false)
                                    val authOk = if (json.has("auth")) json.optBoolean("auth", true) else true
                                    val phoneOnline = if (json.has("phone_online")) json.optBoolean("phone_online") else null
                                    val detail = when {
                                        !ok -> "status_not_ok"
                                        phoneOnline == true -> "status_online"
                                        phoneOnline == false -> "status_waiting"
                                        else -> "status_ok"
                                    }
                                    ChannelProbeResult(
                                        ok = ok,
                                        rttMs = rtt,
                                        detail = detail,
                                        authOk = authOk,
                                        phoneOnline = phoneOnline,
                                        serverListening = phoneOnline
                                    )
                                }
                            }
                            resp.code == 401 || resp.code == 403 -> {
                                return ChannelProbeResult(
                                    ok = false,
                                    rttMs = rtt,
                                    detail = "auth_${resp.code}",
                                    authOk = false,
                                    phoneOnline = null,
                                    serverListening = false
                                )
                            }
                            resp.code == 404 || resp.code == 405 || resp.code == 426 -> {
                                fallbackToHealthz = true
                                null
                            }
                            else -> ChannelProbeResult(false, rtt, "http_${resp.code}")
                        }
                    }
                } catch (t: Throwable) {
                    ChannelProbeResult(false, -1L, t.message?.take(48) ?: t.javaClass.simpleName)
                }
                if (fallbackToHealthz) break
                lastRes = res
                if (res != null && res.ok) return res
                if (attempt == 1) runCatching { Thread.sleep(350L) }
            }
            lastRes ?: ChannelProbeResult(false, -1L, "probe_failed")
        } finally {
            runCatching { http.dispatcher.executorService.shutdown() }
            runCatching { http.connectionPool.evictAll() }
        }
        return if (fallbackToHealthz) probeHttpHealth(baseUrl, timeoutMs) else result
    }

    /**
     * Probes Tailscale P2P reachability & WireGuard RTT without disrupting the active server transport.
     * When the server is currently on another transport, port [port] is closed, so the peer kernel replies
     * immediately with TCP RST (ConnectException / ECONNREFUSED) — proving the WireGuard tunnel is live
     * and measuring real RTT.
     */
    fun probeTailscaleTcp(addr: String, defaultPort: Int = 8765, timeoutMs: Int = 2_500): ChannelProbeResult {
        val parsed = SharedHelpers.normalizeP2pHostPort(addr, defaultPort)
            ?: return ChannelProbeResult(false, -1L, "invalid_addr")
        val host = parsed.first.trim('[', ']')
        val port = parsed.second
        val start = SharedHelpers.monoMs()
        val sock = Socket()
        return try {
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            val rtt = (SharedHelpers.monoMs() - start).coerceAtLeast(1L)
            ChannelProbeResult(true, rtt, "open", serverListening = true)
        } catch (ce: ConnectException) {
            val rtt = (SharedHelpers.monoMs() - start).coerceAtLeast(1L)
            classifyTailscaleConnectException(ce.message, rtt)
        } catch (t: Throwable) {
            ChannelProbeResult(false, -1L, t.message?.take(48) ?: t.javaClass.simpleName)
        } finally {
            runCatching { sock.close() }
        }
    }

    internal fun classifyTailscaleConnectException(message: String?, rttMs: Long): ChannelProbeResult {
        val msg = message.orEmpty().lowercase()
        val refusedByPeer = msg.contains("refused") || msg.contains("econnrefused")
        return if (refusedByPeer) {
            ChannelProbeResult(true, rttMs.coerceAtLeast(1L), "peer_rst", serverListening = false)
        } else {
            ChannelProbeResult(false, -1L, message?.take(48) ?: "connect_error", serverListening = false)
        }
    }
}
