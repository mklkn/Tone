package ru.gsmbridge.app

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.gsmbridge.shared.ApkDeltaCodec
import ru.gsmbridge.shared.SharedHelpers
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Tailscale-only HTTP server (p2pPort + 1) accepting signed self-updates for ru.gsmbridge.app.
 * Verifies: Tailscale IP, Bearer token, SHA-256, packageName, and installed signing cert match.
 */
class BridgeUpdateServer(
    private val context: Context?,
    private val port: Int,
    private val expectedToken: String,
    private val baseApkProvider: () -> File? = {
        context?.let { runCatching { File(it.applicationInfo.sourceDir) }.getOrNull() }
    },
    private val otaDirProvider: () -> File? = {
        context?.let { File(it.cacheDir, "ota") }
    },
    private val verifyApk: (File) -> String? = { apkFile ->
        if (context != null) verifyPackageAndSignature(context, apkFile) else "server_error"
    },
    private val installApk: ((apkFile: File, onFinished: () -> Unit) -> Unit)? = null,
    private val notifyProgress: (text: String, progress: Int?, ongoing: Boolean) -> Unit = { text, progress, ongoing ->
        context?.let { showOtaNotification(it, text, progress, ongoing) }
    },
    private val onLog: (String) -> Unit
) {
    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null
    private var clientPool: ExecutorService? = null
    @Volatile private var cachedManifest: Pair<String, ApkDeltaCodec.Manifest>? = null
    @Volatile private var cachedManifestJson: Pair<String, String>? = null

    fun start() {
        if (running) return
        running = true
        val pool = Executors.newFixedThreadPool(2)
        clientPool = pool
        Thread {
            var ss: ServerSocket? = null
            try {
                runCatching {
                    ss = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", port), 4)
                    }
                    if (!running) return@runCatching
                    serverSocket = ss
                    onLog("OTA HTTP listening on port $port (Tailscale only)")
                    // Pre-warm FastCDC manifest cache in background so GET /update/manifest responds in <10 ms.
                    if (context != null) {
                        runCatching {
                            pool.execute {
                                runCatching { Thread.sleep(5_000L) }
                                if (running) loadInstalledManifest()
                            }
                        }
                    }
                    while (running) {
                        val sock = runCatching { ss!!.accept() }.getOrNull() ?: break
                        val remoteIp = sock.inetAddress?.hostAddress ?: ""
                        if (!P2pWsServer.isTailscaleOrLoopback(remoteIp) || !P2pWsServer.isAllowedLocalAddress(sock.localAddress)) {
                            runCatching { sock.close() }
                            continue
                        }
                        runCatching { pool.execute { handleClient(sock) } }.onFailure { runCatching { sock.close() } }
                    }
                }.onFailure { if (running) onLog("OTA server err: ${it.message}") }
            } finally {
                runCatching { ss?.close() }
                if (serverSocket === ss) serverSocket = null
            }
        }.start()
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { clientPool?.shutdownNow() }
        clientPool = null
    }

    private fun handleClient(sock: Socket) {
        sock.soTimeout = 20_000
        sock.use { s ->
            val remoteIp = s.inetAddress?.hostAddress ?: ""
            if (!P2pWsServer.isTailscaleOrLoopback(remoteIp) || !P2pWsServer.isAllowedLocalAddress(s.localAddress)) {
                writeJson(s, 403, """{"ok":false,"detail":"tailscale_only"}""")
                return
            }
            val bis = BufferedInputStream(s.getInputStream())
            val headerBlock = readHeaders(bis) ?: run {
                writeJson(s, 400, """{"ok":false,"detail":"bad_request"}""")
                return
            }
            val lines = headerBlock.split("\r\n")
            val reqParts = lines.firstOrNull()?.split(" ") ?: emptyList()
            val method = reqParts.getOrNull(0).orEmpty()
            val path = reqParts.getOrNull(1)?.substringBefore("?").orEmpty()
            val isManifest = method == "GET" && path == "/update/manifest"
            val isUpload = method == "POST" && path == "/update"
            if (!isManifest && !isUpload) {
                writeJson(s, 404, """{"ok":false,"detail":"not_found"}""")
                return
            }
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val auth = headers["authorization"].orEmpty()
            val bearer = if (auth.startsWith("Bearer ")) auth.removePrefix("Bearer ").trim() else ""
            if (!P2pWsServer.constantTimeEquals(bearer, expectedToken)) {
                writeJson(s, 401, """{"ok":false,"detail":"unauthorized"}""")
                return
            }
            if (isManifest) {
                if (context == null && baseApkProvider() == null) {
                    writeJson(s, 500, """{"ok":false,"detail":"server_error"}""")
                    return
                }
                handleManifest(s)
                return
            }
            val otaDir = otaDirProvider() ?: run {
                writeJson(s, 500, """{"ok":false,"detail":"server_error"}""")
                return
            }

            val expectedSha = headers["x-apk-sha256"].orEmpty().lowercase()
            val len = headers["content-length"]?.toLongOrNull() ?: -1L
            if (!SHA256_REGEX.matches(expectedSha) || len <= 0L || len > MAX_APK_BYTES) {
                writeJson(s, 400, """{"ok":false,"detail":"invalid_sha256_or_size"}""")
                return
            }
            val deltaMode = headers["x-tone-delta"].orEmpty().trim().lowercase()
            val contentEncoding = headers["content-encoding"].orEmpty().trim().lowercase()
            if (deltaMode.isNotEmpty() && deltaMode != ApkDeltaCodec.PROTOCOL_HEADER) {
                writeJson(s, 400, """{"ok":false,"detail":"unsupported_delta"}""")
                return
            }
            if (contentEncoding.isNotEmpty() && contentEncoding != "gzip") {
                writeJson(s, 400, """{"ok":false,"detail":"unsupported_encoding"}""")
                return
            }
            val baseApk = if (deltaMode == ApkDeltaCodec.PROTOCOL_HEADER) {
                val src = baseApkProvider()
                if (src == null || !src.isFile || !src.canRead()) {
                    writeJson(s, 409, """{"ok":false,"detail":"base_unavailable"}""")
                    return
                }
                val reqBaseSha = headers["x-base-sha256"].orEmpty().trim().lowercase()
                if (reqBaseSha.isNotEmpty()) {
                    val curManifest = loadInstalledManifest()?.first
                    if (curManifest == null || curManifest.baseSha256 != reqBaseSha) {
                        writeJson(s, 409, """{"ok":false,"detail":"base_changed"}""")
                        return
                    }
                }
                src
            } else {
                null
            }

            if (!installing.compareAndSet(false, true)) {
                writeJson(s, 409, """{"ok":false,"detail":"update_in_progress"}""")
                return
            }
            updateOtaStatus("")
            var handedOffToInstaller = false
            val apkFile = File(otaDir.apply { mkdirs() }, "bridge_update_${System.currentTimeMillis()}.apk")
            try {
                runCatching {
                    if (apkFile.exists()) apkFile.delete()
                    val startMs = System.currentTimeMillis()
                    val modeTag = when {
                        baseApk != null -> "delta+gzip"
                        contentEncoding == "gzip" -> "gzip"
                        else -> "raw"
                    }
                    onLog("OTA receiving ${len / 1024} KB ($modeTag) from $remoteIp...")
                    notifyProgress("Receiving update: 0%", 0, true)
                    val md = MessageDigest.getInstance("SHA-256")
                    var lastPct = 0
                    val bounded = BoundedProgressInputStream(bis, len) { pct ->
                        if (pct == 100 || pct - lastPct >= 5) {
                            lastPct = pct
                            notifyProgress("Receiving update: $pct%", pct, true)
                        }
                    }
                    val outBytes = when {
                        baseApk != null -> ApkDeltaCodec.applyDelta(
                            baseFile = baseApk,
                            deltaInput = bounded,
                            gzipCompressed = (contentEncoding == "gzip"),
                            outFile = apkFile,
                            maxBytes = MAX_APK_BYTES,
                            digest = md
                        )
                        contentEncoding == "gzip" -> GZIPInputStream(bounded, 64 * 1024).use { gz ->
                            SharedHelpers.copyBounded(gz, apkFile, MAX_APK_BYTES, digest = md)
                        }
                        else -> SharedHelpers.copyBounded(bounded, apkFile, MAX_APK_BYTES, digest = md)
                    }
                    bounded.drainRemaining()
                    onLog("OTA received ${len / 1024} KB -> ${outBytes / 1024} KB ($modeTag) in ${System.currentTimeMillis() - startMs}ms, verifying...")
                    notifyProgress("Verifying update…", -1, true)
                    val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != expectedSha) {
                        apkFile.delete()
                        updateOtaStatus("exit=1: sha256_mismatch")
                        notifyProgress("OTA failed: sha256_mismatch", null, false)
                        writeJson(s, 400, """{"ok":false,"detail":"sha256_mismatch"}""")
                        return
                    }
                    val checkErr = verifyApk(apkFile)
                    if (checkErr != null) {
                        apkFile.delete()
                        updateOtaStatus("exit=1: ${checkErr.take(120)}")
                        onLog("OTA rejected: $checkErr")
                        notifyProgress("OTA rejected: $checkErr", null, false)
                        writeJson(s, 403, """{"ok":false,"detail":"$checkErr"}""")
                        return
                    }
                    onLog("OTA verified (SHA-256 + signature OK), running pm install...")
                    writeJson(s, 200, """{"ok":true,"detail":"installing"}""")
                    // Delay so HTTP 200 flushes cleanly before pm install restarts this process.
                    handedOffToInstaller = true
                    val customInstaller = installApk
                    if (customInstaller != null) {
                        customInstaller(apkFile) { installing.set(false) }
                    } else {
                        val ctx = context ?: run {
                            installing.set(false)
                            return
                        }
                        runPmInstallAsync(ctx, apkFile, delayMs = 400L, onLog = onLog)
                    }
                }.onFailure {
                    runCatching { apkFile.delete() }
                    updateOtaStatus("exit=1: ${(it.message ?: "server_error").take(120)}")
                    onLog("OTA err: ${it.message}")
                    notifyProgress("OTA failed: ${it.message ?: "server_error"}", null, false)
                    runCatching { writeJson(s, 500, """{"ok":false,"detail":"server_error"}""") }
                }
            } finally {
                if (!handedOffToInstaller) installing.set(false)
            }
        }
    }

    private fun handleManifest(sock: Socket) {
        val loaded = loadInstalledManifest()
        val json = loaded?.second
            ?: """{"version":1,"gzip":true,"base_sha256":"","base_size":0,"chunks":[]}"""
        writeJson(sock, 200, json)
    }

    private fun loadInstalledManifest(): Pair<ApkDeltaCodec.Manifest, String>? {
        val file = baseApkProvider() ?: return null
        if (!file.isFile || !file.canRead()) return null
        val key = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        val cManifest = cachedManifest
        val cJson = cachedManifestJson
        if (cManifest != null && cJson != null && cManifest.first == key && cJson.first == key) {
            return cManifest.second to cJson.second
        }
        return runCatching {
            val manifest = ApkDeltaCodec.indexFile(file)
            val json = ApkDeltaCodec.serializeManifest(manifest)
            cachedManifest = key to manifest
            cachedManifestJson = key to json
            manifest to json
        }.getOrNull()
    }

    private class BoundedProgressInputStream(
        private val upstream: InputStream,
        private val totalLen: Long,
        private val onPercent: (Int) -> Unit
    ) : InputStream() {
        private var remaining = totalLen
        private var received = 0L

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = upstream.read()
            if (b < 0) error("truncated_upload")
            remaining--
            received++
            emit()
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = upstream.read(b, off, toRead)
            if (n < 0) error("truncated_upload")
            remaining -= n
            received += n
            emit()
            return n
        }

        fun drainRemaining() {
            if (remaining <= 0L) return
            val buf = ByteArray(8192)
            while (remaining > 0L) {
                val n = upstream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) error("truncated_upload")
                remaining -= n
            }
        }

        private fun emit() {
            val pct = ((received * 100L) / totalLen.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
            onPercent(pct)
        }
    }

    private fun readHeaders(bis: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val target = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 16_384) {
            val b = bis.read()
            if (b < 0) return null
            out.write(b)
            matched = if (b.toByte() == target[matched]) matched + 1 else if (b.toByte() == target[0]) 1 else 0
            if (matched == 4) return out.toString(StandardCharsets.US_ASCII.name())
        }
        return null
    }

    private fun writeJson(sock: Socket, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            else -> "Error"
        }
        val hdr = "HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(hdr.toByteArray(StandardCharsets.US_ASCII))
            write(bytes)
            flush()
        }
        // Send a graceful TCP FIN so the client finishes reading the response body before close.
        runCatching { sock.shutdownOutput() }
    }

    companion object {
        @Volatile var lastOtaStatus: String = ""
        @Volatile var lastOtaSeq: Long = 0L
        private val otaStatusLock = Any()
        private const val NOTIF_OTA = 1002
        private val installing = AtomicBoolean(false)
        private const val MAX_APK_BYTES = SharedHelpers.MAX_SERVER_APK_BYTES
        private const val ALLOWED_GH_PATH_PREFIX = "/mklkn/tone/releases/download/"
        @Volatile private var staticCachedManifest: Pair<String, String>? = null

        /** Returns FastCDC manifest JSON for the currently installed Tone Server APK (cached by mtime+size). */
        fun loadInstalledManifestJson(context: Context): String {
            val file = runCatching { File(context.applicationInfo.sourceDir) }.getOrNull()
            if (file == null || !file.isFile || !file.canRead()) {
                return """{"version":1,"gzip":true,"base_sha256":"","base_size":0,"chunks":[]}"""
            }
            val key = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
            staticCachedManifest?.takeIf { it.first == key }?.let { return it.second }
            return runCatching {
                val json = ApkDeltaCodec.serializeManifest(ApkDeltaCodec.indexFile(file))
                staticCachedManifest = key to json
                json
            }.getOrElse {
                """{"version":1,"gzip":true,"base_sha256":"","base_size":0,"chunks":[]}"""
            }
        }

        /**
         * Verifies and installs a pre-received OTA payload file (FastCDC delta+gzip, gzip, or raw APK)
         * delivered over WebRTC DataChannel or E2E chunked relay transport.
         */
        fun applyAndInstallFromFile(
            context: Context,
            payloadFile: File,
            expectedSha256: String,
            deltaMode: Boolean,
            gzipEncoded: Boolean,
            baseSha256: String,
            onLog: (String) -> Unit,
            onResult: (ok: Boolean, detail: String) -> Unit
        ) {
            val cleanSha = expectedSha256.trim().lowercase()
            if (!SHA256_REGEX.matches(cleanSha) || !payloadFile.isFile || payloadFile.length() <= 0L) {
                runCatching { payloadFile.delete() }
                onResult(false, "invalid_sha256_or_payload")
                return
            }
            if (!installing.compareAndSet(false, true)) {
                runCatching { payloadFile.delete() }
                onResult(false, "update_in_progress")
                return
            }
            updateOtaStatus("")
            Thread({
                var handedOff = false
                val otaDir = File(context.cacheDir, "ota").apply { mkdirs() }
                val apkFile = File(otaDir, "bridge_update_${System.currentTimeMillis()}.apk")
                try {
                    runCatching {
                        if (apkFile.exists()) apkFile.delete()
                        showOtaNotification(context, "Verifying update…", progress = -1)
                        val baseApk = if (deltaMode) {
                            val src = runCatching { File(context.applicationInfo.sourceDir) }.getOrNull()
                            if (src == null || !src.isFile || !src.canRead()) error("base_unavailable")
                            if (baseSha256.isNotBlank()) {
                                val manifest = ApkDeltaCodec.parseManifest(loadInstalledManifestJson(context))
                                if (manifest == null || !manifest.baseSha256.equals(baseSha256.trim(), ignoreCase = true)) {
                                    error("base_changed")
                                }
                            }
                            src
                        } else null
                        val md = MessageDigest.getInstance("SHA-256")
                        payloadFile.inputStream().buffered(64 * 1024).use { input ->
                            when {
                                baseApk != null -> ApkDeltaCodec.applyDelta(
                                    baseFile = baseApk,
                                    deltaInput = input,
                                    gzipCompressed = gzipEncoded,
                                    outFile = apkFile,
                                    maxBytes = MAX_APK_BYTES,
                                    digest = md
                                )
                                gzipEncoded -> GZIPInputStream(input, 64 * 1024).use { gz ->
                                    SharedHelpers.copyBounded(gz, apkFile, MAX_APK_BYTES, digest = md)
                                }
                                else -> SharedHelpers.copyBounded(input, apkFile, MAX_APK_BYTES, digest = md)
                            }
                        }
                        val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                        if (actualSha != cleanSha) error("sha256_mismatch")
                        val checkErr = verifyPackageAndSignature(context, apkFile)
                        if (checkErr != null) error(checkErr)
                        onLog("Relay OTA verified (SHA-256 + signature OK), running pm install...")
                        handedOff = true
                        onResult(true, "installing")
                        runPmInstallAsync(context, apkFile, delayMs = 600L, onLog = onLog)
                    }.onFailure { err ->
                        runCatching { apkFile.delete() }
                        val detail = (err.message ?: "server_error").take(120)
                        updateOtaStatus("exit=1: $detail")
                        onLog("Relay OTA err: $detail")
                        showOtaNotification(context, "OTA failed: $detail", progress = null, ongoing = false)
                        onResult(false, detail)
                    }
                } finally {
                    runCatching { payloadFile.delete() }
                    if (!handedOff) installing.set(false)
                }
            }, "tone-relay-ota-apply").start()
        }

        private fun updateOtaStatus(status: String) {
            synchronized(otaStatusLock) {
                lastOtaStatus = status
                lastOtaSeq++
            }
        }

        private fun showOtaNotification(context: Context, text: String, progress: Int? = null, ongoing: Boolean = true) {
            val b = NotificationCompat.Builder(context, BridgeService.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_server)
                .setContentTitle("Tone Server OTA")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
            when {
                progress == null -> b.setProgress(0, 0, false)
                progress < 0 -> b.setProgress(0, 0, true)
                else -> b.setProgress(100, progress.coerceIn(0, 100), false)
            }
            context.getSystemService(NotificationManager::class.java).notify(NOTIF_OTA, b.build())
        }
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val ghHttp by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .followSslRedirects(false)
                .build()
        }

        internal fun certsMatch(installed: Set<String>, candidate: Set<String>): Boolean =
            installed.isNotEmpty() && installed == candidate

        internal fun isAllowedGithubAssetUrl(raw: String): Boolean {
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
            if (!"https".equals(uri.scheme, ignoreCase = true)) return false
            if (!"github.com".equals(uri.host, ignoreCase = true)) return false
            if (uri.port != -1 && uri.port != 443) return false
            if (uri.rawUserInfo != null) return false
            val rawPath = uri.rawPath.orEmpty()
            val decodedPath = uri.path.orEmpty()
            if (!rawPath.startsWith(ALLOWED_GH_PATH_PREFIX, ignoreCase = true)) return false
            if (!decodedPath.startsWith(ALLOWED_GH_PATH_PREFIX, ignoreCase = true)) return false
            if (rawPath.contains("..") || decodedPath.contains("..")) return false
            if (rawPath.contains('\\') || decodedPath.contains('\\')) return false
            if (rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("%5c", ignoreCase = true)) return false
            return true
        }

        /** Downloads an official mklkn/tone release asset directly over HTTPS and installs it via pm install. */
        fun installFromGithub(
            context: Context,
            url: String,
            expectedSha256: String?,
            onLog: (String) -> Unit,
            onDone: () -> Unit
        ) {
            val fail: (String) -> Unit = { reason ->
                updateOtaStatus("exit=1: ${reason.take(120)}")
                onLog("GitHub OTA failed: $reason")
                onDone()
            }
            if (!isAllowedGithubAssetUrl(url)) {
                fail("disallowed_url")
                return
            }
            val cleanSha = expectedSha256?.trim()?.lowercase().orEmpty()
            if (cleanSha.isNotEmpty() && !SHA256_REGEX.matches(cleanSha)) {
                fail("invalid_sha256")
                return
            }
            if (!installing.compareAndSet(false, true)) {
                onLog("GitHub OTA skipped: update_in_progress")
                return
            }
            updateOtaStatus("")
            Thread {
                var handedOff = false
                val dir = File(context.cacheDir, "ota").apply { mkdirs() }
                val rawFile = File(dir, "gh_download.bin")
                val apkFile = File(dir, "bridge_update_${System.currentTimeMillis()}.apk")
                try {
                    runCatching {
                        if (rawFile.exists()) rawFile.delete()
                        if (apkFile.exists()) apkFile.delete()
                        onLog("GitHub OTA downloading asset...")
                        showOtaNotification(context, "Downloading update…", progress = -1)
                        val req = Request.Builder().url(url).header("User-Agent", "ToneServer-Updater").build()
                        val md = MessageDigest.getInstance("SHA-256")
                        ghHttp.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) error("http_${resp.code}")
                            if (!resp.request.url.isHttps) error("non_https_redirect")
                            val body = resp.body ?: error("empty_body")
                            var lastPct = Int.MIN_VALUE
                            var lastNotifMs = 0L
                            SharedHelpers.copyBounded(body.byteStream(), rawFile, MAX_APK_BYTES, md, body.contentLength()) { pct ->
                                val now = System.currentTimeMillis()
                                val isBoundary = pct <= 0 || pct >= 100
                                if (isBoundary || kotlin.math.abs(pct - lastPct) >= 5 || now - lastNotifMs >= 300L) {
                                    lastPct = pct
                                    lastNotifMs = now
                                    val t = if (pct < 0) "Downloading update…" else "Downloading: $pct%"
                                    showOtaNotification(context, t, progress = pct)
                                }
                            }
                        }
                        showOtaNotification(context, "Verifying update…", progress = -1)
                        val dlSha = md.digest().joinToString("") { "%02x".format(it) }
                        if (cleanSha.isNotEmpty() && dlSha != cleanSha) error("sha256_mismatch")
                        val (pickedApk, _) = SharedHelpers.extractServerApkAndSha256(rawFile, apkFile, MAX_APK_BYTES)
                        val targetApk = if (pickedApk == apkFile) apkFile else pickedApk.also { it.copyTo(apkFile, overwrite = true) }
                        val checkErr = verifyPackageAndSignature(context, targetApk)
                        if (checkErr != null) error(checkErr)
                        onLog("GitHub OTA verified (SHA-256 + signature OK), running pm install...")
                        handedOff = true
                        rawFile.delete()
                        runPmInstallAsync(context, apkFile, delayMs = 200L, onLog = onLog, onDone = onDone)
                    }.onFailure { err ->
                        rawFile.delete()
                        apkFile.delete()
                        showOtaNotification(context, "OTA failed: ${err.message ?: "error"}", progress = null, ongoing = false)
                        fail(err.message ?: "download_error")
                    }
                } finally {
                    if (!handedOff) installing.set(false)
                }
            }.start()
        }

        internal fun buildPmInstallCommand(safePath: String, size: Long, pkg: String = "ru.gsmbridge.app"): String {
            val watchdog = "i=0; while kill -0 \"\$1\" 2>/dev/null && [ \"\$i\" -lt 95 ]; do sleep 1; i=\$((i+1)); done; " +
                "sleep 2; rm -f \"\$2\"; " +
                "if ! pidof \"\$3\" >/dev/null 2>&1; then " +
                "am start-foreground-service --user 0 -n \"\$3/.BridgeService\" >/dev/null 2>&1 || " +
                "am startservice --user 0 -n \"\$3/.BridgeService\" >/dev/null 2>&1 || true; " +
                "sleep 3; pidof \"\$3\" >/dev/null 2>&1 || " +
                "am start-foreground-service --user 0 -n \"\$3/.BridgeService\" >/dev/null 2>&1 || true; " +
                "fi"
            return "P=\$\$; nohup sh -c '$watchdog' _ \"\$P\" '$safePath' '$pkg' </dev/null >/dev/null 2>&1 & " +
                "cat '$safePath' | pm install -r -S $size"
        }

        private fun runPmInstallAsync(context: Context, apkFile: File, delayMs: Long, onLog: (String) -> Unit, onDone: (() -> Unit)? = null) {
            showOtaNotification(context, "Installing update…", progress = -1)
            val safePath = apkFile.absolutePath.replace("'", "")
            val size = apkFile.length()
            val pkg = context.packageName.replace("'", "")
            Thread {
                try {
                    if (delayMs > 0L) runCatching { Thread.sleep(delayMs) }
                    val (code, out) = RootHelper.exec(buildPmInstallCommand(safePath, size, pkg), 90)
                    updateOtaStatus("exit=$code: ${out.take(120)}")
                    onLog("OTA pm install $lastOtaStatus")
                    showOtaNotification(context, if (code == 0) "Update installed" else "Install failed ($code)", progress = null, ongoing = false)
                    onDone?.invoke()
                } finally {
                    runCatching { apkFile.delete() }
                    installing.set(false)
                }
            }.start()
        }

        private fun verifyPackageAndSignature(context: Context, apkFile: File): String? {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            val installed = pm.getPackageInfo(context.packageName, flags)
            val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return "invalid_apk"
            if (archive.packageName != context.packageName) return "package_mismatch"
            if (archive.longVersionCode < installed.longVersionCode) return "downgrade_rejected"
            val instSigs = extractCertHashes(installed)
            val archSigs = extractCertHashes(archive)
            if (certsMatch(instSigs, archSigs)) return null
            val i = instSigs.joinToString(",") { it.take(8) }.ifEmpty { "empty" }
            val a = archSigs.joinToString(",") { it.take(8) }.ifEmpty { "empty" }
            return "signature_mismatch (installed=$i, apk=$a)"
        }

        @Suppress("DEPRECATION")
        private fun extractCertHashes(info: PackageInfo): Set<String> =
            certHashes(info.signingInfo?.apkContentsSigners).ifEmpty { certHashes(info.signatures) }

        private fun certHashes(sigs: Array<Signature>?): Set<String> {
            if (sigs.isNullOrEmpty()) return emptySet()
            return sigs.map { sig ->
                MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            }.toSet()
        }
    }
}
