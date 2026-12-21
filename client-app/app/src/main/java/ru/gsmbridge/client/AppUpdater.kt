package ru.gsmbridge.client

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okio.BufferedSink
import org.json.JSONObject
import ru.gsmbridge.shared.SharedHelpers
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

data class ReleaseInfo(
    val tag: String,
    val clientAsset: ClientLogic.ReleaseAsset?,
    val serverAsset: ClientLogic.ReleaseAsset?
)

/** Public GitHub Releases checker/downloader for Tone Client and Tone Server APKs. */
object AppUpdater {
    const val DEFAULT_GITHUB_REPO = "mklkn/tone"
    const val AUTO_CHECK_INTERVAL_MS = 12 * 3600_000L
    const val MAX_SERVER_APK_BYTES = 60L * 1024L * 1024L
    private const val MAGISK_APK_ENTRY = "system/priv-app/GsmBridge/GsmBridge.apk"

    /** Accepts either a Tone Server APK or a Magisk ZIP; returns (apkFileToUpload, sha256Hex). */
    fun extractServerApkAndSha256(
        pickedFile: File,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> {
        val target = ZipFile(pickedFile).use { zf ->
            val magiskEntry = zf.getEntry(MAGISK_APK_ENTRY)
            if (magiskEntry != null) {
                zf.getInputStream(magiskEntry).use { input ->
                    copyBounded(input, extractedApkOut, maxBytes)
                }
                extractedApkOut
            } else if (zf.getEntry("AndroidManifest.xml") != null) {
                pickedFile
            } else {
                error("File does not look like a Tone Server APK or Magisk ZIP")
            }
        }
        val md = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        val sha256 = md.digest().joinToString("") { "%02x".format(it) }
        return target to sha256
    }

    internal fun copyBounded(
        input: java.io.InputStream,
        outFile: File,
        maxBytes: Long,
        digest: MessageDigest? = null
    ): Long {
        var total = 0L
        FileOutputStream(outFile).use { out ->
            val buf = ByteArray(16 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) {
                    total += n
                    if (total > maxBytes) error("File exceeds limit of ${maxBytes / (1024 * 1024)} MB")
                    digest?.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
                n = input.read(buf)
            }
        }
        return total
    }

    private val apiHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    // Blocks https->http downgrades; default followRedirects(true) still follows GitHub's https->https 302.
    private val dlHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private val pushHttp by lazy {
        dlHttp.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val noRedirectApiHttp by lazy {
        apiHttp.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    fun fetchLatestRelease(repoRaw: String = DEFAULT_GITHUB_REPO): ReleaseInfo {
        val repo = ClientLogic.normalizeGithubRepo(repoRaw)
            ?: error("Enter GitHub repository as owner/repo")
        val req = Request.Builder()
            .url("https://api.github.com/repos/$repo/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "ToneClient-Updater")
            .build()
        apiHttp.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 403 || resp.code == 429) {
                return fetchLatestReleaseWeb(repo)
            }
            if (!resp.isSuccessful) error("GitHub HTTP ${resp.code}")
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            val assets = json.optJSONArray("assets")?.toString() ?: "[]"
            return ReleaseInfo(
                tag = tag,
                clientAsset = ClientLogic.findReleaseAsset(assets, "tone-client"),
                serverAsset = ClientLogic.findReleaseAsset(assets, "tone-server")
            )
        }
    }

    /** Fallback when unauthenticated api.github.com hits 403/429 IP rate limits (common on mobile NAT / VPN). */
    private fun fetchLatestReleaseWeb(repo: String): ReleaseInfo {
        val latestReq = Request.Builder()
            .url("https://github.com/$repo/releases/latest")
            .header("User-Agent", "ToneClient-Updater")
            .build()
        val tag = noRedirectApiHttp.newCall(latestReq).execute().use { resp ->
            val loc = resp.header("Location").orEmpty()
            if (!loc.contains("/releases/tag/")) error("GitHub HTTP ${resp.code} (rate limited)")
            loc.substringAfter("/releases/tag/").substringBefore('?').substringBefore('#').trim()
        }
        val encodedTag = java.net.URLEncoder.encode(tag, "UTF-8")
        val assetsReq = Request.Builder()
            .url("https://github.com/$repo/releases/expanded_assets/$encodedTag")
            .header("User-Agent", "ToneClient-Updater")
            .build()
        val html = apiHttp.newCall(assetsReq).execute().use { resp ->
            if (!resp.isSuccessful) error("GitHub assets HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val assets = ClientLogic.parseExpandedAssetsJson(repo, html)
        return ReleaseInfo(
            tag = tag,
            clientAsset = ClientLogic.findReleaseAsset(assets, "tone-client"),
            serverAsset = ClientLogic.findReleaseAsset(assets, "tone-server")
        )
    }

    fun downloadAndVerify(context: Context, asset: ClientLogic.ReleaseAsset, fileName: String): Pair<File, String> {
        if (!asset.downloadUrl.startsWith("https://", ignoreCase = true)) {
            error("Update downloads are allowed over HTTPS only")
        }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, fileName)
        val tmp = File(dir, "$fileName.part")
        val req = Request.Builder()
            .url(asset.downloadUrl)
            .header("User-Agent", "ToneClient-Updater")
            .build()
        try {
            val md = MessageDigest.getInstance("SHA-256")
            dlHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                if (!resp.request.url.isHttps) error("Update downloads are allowed over HTTPS only")
                val stream = resp.body?.byteStream() ?: error("Empty download response")
                copyBounded(stream, tmp, MAX_SERVER_APK_BYTES, md)
            }
            val sha256 = md.digest().joinToString("") { "%02x".format(it) }
            if (!asset.sha256.isNullOrBlank() && !sha256.equals(asset.sha256, ignoreCase = true)) {
                error("SHA-256 mismatch (expected ${asset.sha256.take(12)}…, got ${sha256.take(12)}…)")
            }
            if (outFile.exists()) outFile.delete()
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            return outFile to sha256
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    fun launchClientInstall(context: Context, apkFile: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    fun pushServerApk(
        p2pAddr: String,
        token: String,
        apkFile: File,
        sha256: String,
        onProgress: ((percent: Int) -> Unit)? = null
    ): String {
        val url = ClientLogic.buildBridgeUpdateUrl(p2pAddr)
            ?: error("Tailscale server IP:port not set")
        if (token.isBlank()) error("Server token not set")
        val parsed = URI(url)
        val host = parsed.host?.trim('[', ']').orEmpty()
        val resolvedIp = if (host.isNotBlank()) runCatching { InetAddress.getByName(host).hostAddress }.getOrNull() else null
        if (resolvedIp == null || !SharedHelpers.isTailscaleOrLoopback(resolvedIp)) {
            error("HTTP OTA is allowed only over Tailscale (100.64.0.0/10)")
        }
        val pinnedHost = if (':' in resolvedIp) "[$resolvedIp]" else resolvedIp
        val pinnedPort = if (parsed.port > 0) ":${parsed.port}" else ""
        val pinnedUrl = "${parsed.scheme}://$pinnedHost$pinnedPort${parsed.rawPath}"
        val baseBody = apkFile.asRequestBody("application/vnd.android.package-archive".toMediaType())
        val reqBody = if (onProgress == null) baseBody else object : RequestBody() {
            override fun contentType() = baseBody.contentType()
            override fun contentLength() = baseBody.contentLength()
            override fun writeTo(sink: BufferedSink) {
                val total = contentLength().coerceAtLeast(1L)
                var sent = 0L
                var lastPct = -1
                apkFile.inputStream().use { input ->
                    val buf = ByteArray(16 * 1024)
                    var n = input.read(buf)
                    while (n >= 0) {
                        if (n > 0) {
                            sink.write(buf, 0, n)
                            sent += n
                            val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                        n = input.read(buf)
                    }
                }
            }
        }
        val req = Request.Builder()
            .url(pinnedUrl)
            .header("Authorization", "Bearer $token")
            .header("X-Apk-Sha256", sha256)
            .post(reqBody)
            .build()
        pushHttp.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: $body")
            return body
        }
    }

    fun installedVersionName(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?" }
            .getOrDefault("?")
}
