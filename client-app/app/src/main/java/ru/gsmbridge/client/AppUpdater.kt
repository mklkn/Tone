package ru.gsmbridge.client

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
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
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ReleaseInfo(
    val tag: String,
    val clientAsset: ClientLogic.ReleaseAsset?,
    val serverAsset: ClientLogic.ReleaseAsset?
)

data class UpdateTargets(
    val clientNew: Boolean,
    val serverNew: Boolean
)

/** Public GitHub Releases checker/downloader for Tone Client and Tone Server APKs. */
object AppUpdater {
    const val DEFAULT_GITHUB_REPO = "mklkn/tone"
    const val AUTO_CHECK_INTERVAL_MS = 12 * 3600_000L
    const val NOTIF_UPDATE = 2006
    const val NOTIF_UPDATE_AVAILABLE = 2007
    const val MAX_SERVER_APK_BYTES = SharedHelpers.MAX_SERVER_APK_BYTES
    val checkInFlight = AtomicBoolean(false)
    @Volatile var latestRelease: ReleaseInfo? = null

    fun isP2pOtaReady(prefs: ClientPrefs): Boolean =
        prefs.connectionMode == "p2p" && ClientLogic.buildBridgeUpdateUrl(prefs.redmiAddr) != null && prefs.token.isNotBlank()

    fun evaluateTargets(info: ReleaseInfo, clientVer: String, serverVer: String?): UpdateTargets = UpdateTargets(
        clientNew = info.clientAsset != null && ClientLogic.isNewerVersion(info.tag, clientVer),
        serverNew = ClientLogic.isServerUpdateAvailable(info.serverAsset != null, info.tag, serverVer)
    )

    /** Posts or updates the silent update progress notification on the client phone. */
    fun showUpdateNotification(
        context: Context,
        title: String,
        text: String,
        progress: Int? = null,
        ongoing: Boolean = true
    ) {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIF_UPDATE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(context, ClientService.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        when {
            progress == null -> b.setProgress(0, 0, false)
            progress < 0 -> b.setProgress(0, 0, true)
            else -> b.setProgress(100, progress.coerceIn(0, 100), false)
        }
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_UPDATE, b.build())
    }

    /** Sends a high-priority push notification once per release/target combination when a newer version is found. */
    fun notifyUpdateAvailableIfNew(
        context: Context,
        prefs: ClientPrefs,
        tag: String,
        clientNew: Boolean,
        serverNew: Boolean
    ) {
        if (!clientNew && !serverNew) return
        val key = "$tag:$clientNew:$serverNew"
        if (prefs.lastNotifiedUpdateKey == key) return
        prefs.lastNotifiedUpdateKey = key
        val targets = listOfNotNull(
            if (clientNew) "Tone Client" else null,
            if (serverNew) "Tone Server" else null
        ).joinToString(" + ")
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "settings")
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIF_UPDATE + 1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, ClientService.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(context.getString(R.string.upd_avail_notif_title, tag))
            .setContentText(context.getString(R.string.upd_avail_notif_body, targets))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_UPDATE_AVAILABLE, n)
    }

    /** Accepts either a Tone Server APK or a Magisk ZIP; returns (apkFileToUpload, sha256Hex). */
    fun extractServerApkAndSha256(
        pickedFile: File,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> = SharedHelpers.extractServerApkAndSha256(pickedFile, extractedApkOut, maxBytes)

    internal fun copyBounded(
        input: java.io.InputStream,
        outFile: File,
        maxBytes: Long,
        digest: MessageDigest? = null,
        totalBytes: Long = -1L,
        onProgress: ((percent: Int) -> Unit)? = null
    ): Long = SharedHelpers.copyBounded(input, outFile, maxBytes, digest, totalBytes, onProgress)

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
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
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

    fun downloadAndVerify(
        context: Context,
        asset: ClientLogic.ReleaseAsset,
        fileName: String,
        onProgress: ((percent: Int) -> Unit)? = null
    ): Pair<File, String> {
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
            var lastIo: java.io.IOException? = null
            var sha256: String? = null
            for (attempt in 1..2) {
                try {
                    if (tmp.exists()) tmp.delete()
                    val md = MessageDigest.getInstance("SHA-256")
                    dlHttp.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                        if (!resp.request.url.isHttps) error("Update downloads are allowed over HTTPS only")
                        val body = resp.body ?: error("Empty download response")
                        copyBounded(body.byteStream(), tmp, MAX_SERVER_APK_BYTES, md, body.contentLength(), onProgress)
                    }
                    sha256 = md.digest().joinToString("") { "%02x".format(it) }
                    lastIo = null
                    break
                } catch (io: java.io.IOException) {
                    lastIo = io
                    runCatching { tmp.delete() }
                    if (attempt == 2) throw io
                }
            }
            val actualSha = sha256 ?: throw (lastIo ?: java.io.IOException("Download failed"))
            if (!asset.sha256.isNullOrBlank() && !actualSha.equals(asset.sha256, ignoreCase = true)) {
                error("SHA-256 mismatch (expected ${asset.sha256.take(12)}…, got ${actualSha.take(12)}…)")
            }
            if (outFile.exists()) outFile.delete()
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            return outFile to actualSha
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    fun openUnknownSourcesSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    fun launchClientInstall(context: Context, apkFile: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            openUnknownSourcesSettings(context)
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
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                val total = contentLength().coerceAtLeast(1L)
                var sent = 0L
                var lastPct = -1
                var lastEmitMs = 0L
                apkFile.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var n = input.read(buf)
                    while (n >= 0) {
                        if (n > 0) {
                            sink.write(buf, 0, n)
                            sent += n
                            val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                            val now = System.currentTimeMillis()
                            if (pct != lastPct && (pct == 0 || pct == 100 || pct - lastPct >= 5 || now - lastEmitMs >= 500L)) {
                                lastPct = pct
                                lastEmitMs = now
                                onProgress(pct)
                            }
                        }
                        n = input.read(buf)
                    }
                    sink.flush()
                }
            }
        }
        val req = Request.Builder()
            .url(pinnedUrl)
            .header("Connection", "close")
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
