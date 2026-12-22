package ru.gsmbridge.app

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.gsmbridge.shared.SharedHelpers
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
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

/**
 * Tailscale-only HTTP server (p2pPort + 1) accepting signed self-updates for ru.gsmbridge.app.
 * Verifies: Tailscale IP, Bearer token, SHA-256, packageName, and installed signing cert match.
 */
class BridgeUpdateServer(
    private val context: Context?,
    private val port: Int,
    private val expectedToken: String,
    private val onLog: (String) -> Unit
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var clientPool: ExecutorService? = null

    fun start() {
        if (running) return
        running = true
        val pool = Executors.newFixedThreadPool(2)
        clientPool = pool
        Thread {
            runCatching {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", port), 4)
                }
                serverSocket = ss
                onLog("OTA HTTP listening on port $port (Tailscale only)")
                while (running) {
                    val sock = runCatching { ss.accept() }.getOrNull() ?: break
                    val remoteIp = sock.inetAddress?.hostAddress ?: ""
                    if (!P2pWsServer.isTailscaleOrLoopback(remoteIp) || !P2pWsServer.isAllowedLocalAddress(sock.localAddress)) {
                        runCatching { sock.close() }
                        continue
                    }
                    runCatching { pool.execute { handleClient(sock) } }.onFailure { runCatching { sock.close() } }
                }
            }.onFailure { if (running) onLog("OTA server err: ${it.message}") }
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
        sock.soTimeout = 120_000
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
            if (reqParts.size < 2 || reqParts[0] != "POST" || reqParts[1].substringBefore("?") != "/update") {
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
            val expectedSha = headers["x-apk-sha256"].orEmpty().lowercase()
            val len = headers["content-length"]?.toLongOrNull() ?: -1L
            if (!SHA256_REGEX.matches(expectedSha) || len <= 0L || len > MAX_APK_BYTES) {
                writeJson(s, 400, """{"ok":false,"detail":"invalid_sha256_or_size"}""")
                return
            }

            val ctx = context ?: run {
                writeJson(s, 500, """{"ok":false,"detail":"server_error"}""")
                return
            }
            if (!installing.compareAndSet(false, true)) {
                writeJson(s, 409, """{"ok":false,"detail":"update_in_progress"}""")
                return
            }
            var handedOffToInstaller = false
            val apkFile = File(File(ctx.cacheDir, "ota").apply { mkdirs() }, "bridge_update.apk")
            try {
                runCatching {
                    if (apkFile.exists()) apkFile.delete()
                    val startMs = System.currentTimeMillis()
                    onLog("OTA receiving ${len / 1024} KB from $remoteIp...")
                    showOtaNotification(ctx, "Receiving update: 0%", progress = 0)
                    val md = MessageDigest.getInstance("SHA-256")
                    var remaining = len
                    var received = 0L
                    var lastPct = 0
                    val buf = ByteArray(64 * 1024)
                    java.io.BufferedOutputStream(FileOutputStream(apkFile), 64 * 1024).use { fos ->
                        while (remaining > 0L) {
                            val n = bis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n < 0) error("truncated_upload")
                            md.update(buf, 0, n)
                            fos.write(buf, 0, n)
                            remaining -= n
                            received += n
                            val pct = ((received * 100L) / len).toInt().coerceIn(0, 100)
                            if (pct == 100 || pct - lastPct >= 5) {
                                lastPct = pct
                                showOtaNotification(ctx, "Receiving update: $pct%", progress = pct)
                            }
                        }
                    }
                    onLog("OTA received in ${System.currentTimeMillis() - startMs}ms, verifying...")
                    showOtaNotification(ctx, "Verifying update…", progress = -1)
                    val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != expectedSha) {
                        apkFile.delete()
                        showOtaNotification(ctx, "OTA failed: sha256_mismatch", progress = null, ongoing = false)
                        writeJson(s, 400, """{"ok":false,"detail":"sha256_mismatch"}""")
                        return
                    }
                    val checkErr = verifyPackageAndSignature(ctx, apkFile)
                    if (checkErr != null) {
                        apkFile.delete()
                        onLog("OTA rejected: $checkErr")
                        showOtaNotification(ctx, "OTA rejected: $checkErr", progress = null, ongoing = false)
                        writeJson(s, 403, """{"ok":false,"detail":"$checkErr"}""")
                        return
                    }
                    onLog("OTA verified (SHA-256 + signature OK), running pm install...")
                    writeJson(s, 200, """{"ok":true,"detail":"installing"}""")
                    // Delay so HTTP 200 flushes cleanly before pm install restarts this process.
                    handedOffToInstaller = true
                    runPmInstallAsync(ctx, apkFile, delayMs = 400L, onLog = onLog)
                }.onFailure {
                    runCatching { apkFile.delete() }
                    onLog("OTA err: ${it.message}")
                    showOtaNotification(ctx, "OTA failed: ${it.message ?: "server_error"}", progress = null, ongoing = false)
                    runCatching { writeJson(s, 500, """{"ok":false,"detail":"server_error"}""") }
                }
            } finally {
                if (!handedOffToInstaller) installing.set(false)
            }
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
        private const val NOTIF_OTA = 1002
        private val installing = AtomicBoolean(false)
        private const val MAX_APK_BYTES = SharedHelpers.MAX_SERVER_APK_BYTES
        private const val ALLOWED_GH_PATH_PREFIX = "/mklkn/tone/releases/download/"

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
            if (uri.rawUserInfo != null) return false
            val path = uri.rawPath.orEmpty()
            return path.startsWith(ALLOWED_GH_PATH_PREFIX, ignoreCase = true) && !path.contains("..")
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
                lastOtaStatus = "exit=1: ${reason.take(120)}"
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
            Thread {
                var handedOff = false
                val dir = File(context.cacheDir, "ota").apply { mkdirs() }
                val rawFile = File(dir, "gh_download.bin")
                val apkFile = File(dir, "bridge_update.apk")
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
                            SharedHelpers.copyBounded(body.byteStream(), rawFile, MAX_APK_BYTES, md, body.contentLength()) { pct ->
                                val t = if (pct < 0) "Downloading update…" else "Downloading: $pct%"
                                showOtaNotification(context, t, progress = pct)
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

        private fun runPmInstallAsync(context: Context, apkFile: File, delayMs: Long, onLog: (String) -> Unit, onDone: (() -> Unit)? = null) {
            showOtaNotification(context, "Installing update…", progress = -1)
            val safePath = apkFile.absolutePath.replace("'", "")
            val size = apkFile.length()
            Thread {
                try {
                    if (delayMs > 0L) runCatching { Thread.sleep(delayMs) }
                    val (code, out) = RootHelper.exec("cat '$safePath' | pm install -r -d -S $size", 90)
                    lastOtaStatus = "exit=$code: ${out.take(120)}"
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
