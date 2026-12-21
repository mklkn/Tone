package ru.gsmbridge.app

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tailscale-only HTTP server (p2pPort + 1) accepting signed self-updates for ru.gsmbridge.app.
 * Verifies: Tailscale IP, Bearer token, SHA-256, packageName, and installed signing cert match.
 */
class BridgeUpdateServer(
    private val context: Context,
    private val port: Int,
    private val expectedToken: String,
    private val onLog: (String) -> Unit
) {
    @Volatile private var running = false
    private val installing = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (running) return
        running = true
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
                    if (!P2pWsServer.isTailscaleOrLoopback(remoteIp)) {
                        runCatching { sock.close() }
                        continue
                    }
                    Thread { handleClient(sock) }.start()
                }
            }.onFailure { if (running) onLog("OTA server err: ${it.message}") }
        }.start()
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(sock: Socket) {
        sock.soTimeout = 120_000
        sock.use { s ->
            val remoteIp = s.inetAddress?.hostAddress ?: ""
            if (!P2pWsServer.isTailscaleOrLoopback(remoteIp)) {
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

            if (!installing.compareAndSet(false, true)) {
                writeJson(s, 409, """{"ok":false,"detail":"update_in_progress"}""")
                return
            }
            var handedOffToInstaller = false
            val apkFile = File(File(context.cacheDir, "ota").apply { mkdirs() }, "bridge_update.apk")
            try {
                runCatching {
                    if (apkFile.exists()) apkFile.delete()
                    val md = MessageDigest.getInstance("SHA-256")
                    var remaining = len
                    val buf = ByteArray(16 * 1024)
                    FileOutputStream(apkFile).use { fos ->
                        while (remaining > 0L) {
                            val n = bis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n < 0) error("truncated_upload")
                            md.update(buf, 0, n)
                            fos.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != expectedSha) {
                        apkFile.delete()
                        writeJson(s, 400, """{"ok":false,"detail":"sha256_mismatch"}""")
                        return
                    }
                    val checkErr = verifyPackageAndSignature(apkFile)
                    if (checkErr != null) {
                        apkFile.delete()
                        onLog("OTA rejected: $checkErr")
                        writeJson(s, 403, """{"ok":false,"detail":"$checkErr"}""")
                        return
                    }
                    onLog("OTA verified (SHA-256 + signature OK), running pm install...")
                    writeJson(s, 200, """{"ok":true,"detail":"installing"}""")
                    // Delay so HTTP 200 flushes cleanly before pm install restarts this process
                    val safePath = apkFile.absolutePath.replace("'", "")
                    val size = apkFile.length()
                    handedOffToInstaller = true
                    Thread {
                        try {
                            runCatching { Thread.sleep(400) }
                            val (code, out) = RootHelper.exec("cat '$safePath' | pm install -r -d -S $size", 90)
                            lastOtaStatus = "exit=$code: ${out.take(120)}"
                            onLog("OTA pm install $lastOtaStatus")
                        } finally {
                            runCatching { apkFile.delete() }
                            installing.set(false)
                        }
                    }.start()
                }.onFailure {
                    runCatching { apkFile.delete() }
                    onLog("OTA err: ${it.message}")
                    runCatching { writeJson(s, 500, """{"ok":false,"detail":"server_error"}""") }
                }
            } finally {
                if (!handedOffToInstaller) installing.set(false)
            }
        }
    }

    private fun verifyPackageAndSignature(apkFile: File): String? {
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
    }

    companion object {
        @Volatile var lastOtaStatus: String = ""
        private const val MAX_APK_BYTES = 60L * 1024L * 1024L
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        internal fun certsMatch(installed: Set<String>, candidate: Set<String>): Boolean =
            installed.isNotEmpty() && installed == candidate
    }
}
