package ru.gsmbridge.client

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import ru.gsmbridge.shared.ApkDeltaCodec
import ru.gsmbridge.shared.SharedHelpers
import java.io.File
import java.io.InputStream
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

enum class OtaTarget { NONE, CLIENT_GH, SERVER_GH, SERVER_LOCAL }

data class OtaUiState(
    val active: Boolean = false,
    val percent: Int? = null,
    val status: String = "",
    val target: OtaTarget = OtaTarget.NONE,
    val expiresAtMonoMs: Long = 0L
) {
    fun isExpired(nowMonoMs: Long): Boolean =
        !active && expiresAtMonoMs > 0L && nowMonoMs >= expiresAtMonoMs
}

/** Public GitHub Releases checker/downloader for Tone Client and Tone Server APKs. */
object AppUpdater {
    const val DEFAULT_GITHUB_REPO = "mklkn/tone"
    const val AUTO_CHECK_INTERVAL_MS = 12 * 3600_000L
    const val STATUS_AUTO_HIDE_MS = 5 * 60_000L
    const val NOTIF_UPDATE = 2006
    const val NOTIF_UPDATE_AVAILABLE = 2007
    const val MAX_SERVER_APK_BYTES = SharedHelpers.MAX_SERVER_APK_BYTES
    val checkInFlight = AtomicBoolean(false)
    val otaInFlight = AtomicBoolean(false)
    @Volatile var latestRelease: ReleaseInfo? = null
    @Volatile var otaUiState: OtaUiState = OtaUiState()
    @Volatile var activeTransferLabel: String = ""
    @Volatile var pendingOtaToast: String = ""

    private fun monoMs(): Long = SharedHelpers.monoMs()

    fun updateOtaUiState(
        active: Boolean,
        percent: Int? = null,
        status: String? = null,
        target: OtaTarget = otaUiState.target,
        toast: String? = null,
        autoHideAfterMs: Long = 0L
    ) {
        val prev = otaUiState
        val resolvedStatus = status ?: prev.status
        val exp = if (!active && autoHideAfterMs > 0L && resolvedStatus.isNotBlank()) {
            monoMs() + autoHideAfterMs
        } else 0L
        otaUiState = OtaUiState(
            active = active,
            percent = if (active) percent?.coerceIn(0, 100) else null,
            status = resolvedStatus,
            target = if (active) target else OtaTarget.NONE,
            expiresAtMonoMs = exp
        )
        if (!toast.isNullOrBlank()) pendingOtaToast = toast
        ClientService.notifyOtaProgress()
    }

    /** Clears finished (non-active) status when user re-enters the app or after 5-min TTL expires. */
    fun clearFinishedOtaStatusIfIdle(serverWaiting: Boolean): Boolean {
        val st = otaUiState
        if (st.active || serverWaiting || st.status.isBlank()) return false
        otaUiState = OtaUiState()
        return true
    }

    fun consumePendingOtaToast(): String? {
        val msg = pendingOtaToast
        if (msg.isBlank()) return null
        pendingOtaToast = ""
        return msg
    }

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
        ongoing: Boolean = true,
        contentIntent: PendingIntent? = null
    ) {
        val pi = contentIntent ?: PendingIntent.getActivity(
            context,
            NOTIF_UPDATE,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(context, ClientNotifications.CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setGroup(ClientNotifications.GROUP_UPDATES)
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
        val n = NotificationCompat.Builder(context, ClientNotifications.CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(context.getString(R.string.upd_avail_notif_title, tag))
            .setContentText(context.getString(R.string.upd_avail_notif_body, targets))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setGroup(ClientNotifications.GROUP_UPDATES)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_UPDATE_AVAILABLE, n)
    }

    /** Accepts either a Tone Server APK or a Magisk ZIP; returns (apkFileToUpload, sha256Hex). */
    fun extractServerApkAndSha256(
        pickedFile: File,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> = SharedHelpers.extractServerApkAndSha256(pickedFile, extractedApkOut, maxBytes)

    /** Streams a Magisk ZIP or raw APK directly from a content URI without copying the whole ZIP first. */
    fun extractServerApkFromStream(
        openStream: () -> InputStream?,
        extractedApkOut: File,
        maxBytes: Long = MAX_SERVER_APK_BYTES
    ): Pair<File, String> = SharedHelpers.extractServerApkFromStream(openStream, extractedApkOut, maxBytes)

    internal fun copyBounded(
        input: java.io.InputStream,
        outFile: File,
        maxBytes: Long,
        digest: MessageDigest? = null,
        totalBytes: Long = -1L,
        onProgress: ((percent: Int) -> Unit)? = null
    ): Long = SharedHelpers.copyBounded(input, outFile, maxBytes, digest, totalBytes, onProgress)

    private val ALLOWED_GITHUB_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "codeload.github.com"
    )

    internal fun isAllowedGithubUrl(url: HttpUrl): Boolean {
        if (!url.isHttps) return false
        if (url.port != 443) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (url.host.lowercase(java.util.Locale.ROOT) !in ALLOWED_GITHUB_HOSTS) return false
        val encoded = url.encodedPath
        if (encoded.contains("..") || encoded.contains('\\') ||
            encoded.contains("%2e", ignoreCase = true) || encoded.contains("%5c", ignoreCase = true)
        ) return false
        if (url.pathSegments.any { it == ".." }) return false
        return true
    }

    private fun executeGithubWithAllowedRedirects(
        client: OkHttpClient,
        initialReq: Request,
        maxRedirects: Int = 5
    ): Response {
        var req = initialReq
        if (!isAllowedGithubUrl(req.url)) error("Disallowed update host: ${req.url.host}")
        repeat(maxRedirects + 1) { hop ->
            val resp = client.newCall(req).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val loc = resp.header("Location").orEmpty()
                resp.close()
                if (hop >= maxRedirects) error("Too many redirects")
                val nextUrl = req.url.resolve(loc)
                if (nextUrl == null || !isAllowedGithubUrl(nextUrl)) {
                    error("Disallowed update redirect target")
                }
                val nextBuilder = Request.Builder()
                    .url(nextUrl)
                    .header("User-Agent", "ToneClient-Updater")
                if (nextUrl.host.equals("api.github.com", ignoreCase = true)) {
                    nextBuilder
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                }
                req = nextBuilder.build()
            } else {
                return resp
            }
        }
        error("Too many redirects")
    }

    private val apiHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // Redirects are validated hop-by-hop against ALLOWED_GITHUB_HOSTS over HTTPS port 443.
    private val dlHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .followRedirects(false)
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

    fun fetchLatestRelease(repoRaw: String = DEFAULT_GITHUB_REPO): ReleaseInfo {
        val repo = ClientLogic.normalizeGithubRepo(repoRaw)
            ?: error("Enter GitHub repository as owner/repo")
        val req = Request.Builder()
            .url("https://api.github.com/repos/$repo/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "ToneClient-Updater")
            .build()
        executeGithubWithAllowedRedirects(apiHttp, req).use { resp ->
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
        val tag = apiHttp.newCall(latestReq).execute().use { resp ->
            val loc = resp.header("Location").orEmpty()
            val resolved = resp.request.url.resolve(loc)
            if (resolved == null || !isAllowedGithubUrl(resolved)) {
                error("GitHub HTTP ${resp.code} (rate limited)")
            }
            val segments = resolved.pathSegments
            val tagIdx = segments.indexOf("tag")
            val decodedTag = if (tagIdx >= 1 && segments[tagIdx - 1] == "releases" && tagIdx + 1 < segments.size) {
                segments[tagIdx + 1].trim()
            } else ""
            if (decodedTag.isEmpty()) error("GitHub HTTP ${resp.code} (rate limited)")
            decodedTag
        }
        val (owner, name) = repo.split('/')
        val assetsUrl = HttpUrl.Builder()
            .scheme("https")
            .host("github.com")
            .addPathSegment(owner)
            .addPathSegment(name)
            .addPathSegment("releases")
            .addPathSegment("expanded_assets")
            .addPathSegment(tag)
            .build()
        val assetsReq = Request.Builder()
            .url(assetsUrl)
            .header("User-Agent", "ToneClient-Updater")
            .build()
        val html = executeGithubWithAllowedRedirects(apiHttp, assetsReq).use { resp ->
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
        verifySelfApkSignature: Boolean = false,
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
        if (!isAllowedGithubUrl(req.url)) {
            error("Disallowed update host: ${req.url.host}")
        }
        try {
            var lastIo: java.io.IOException? = null
            var sha256: String? = null
            for (attempt in 1..2) {
                try {
                    if (tmp.exists()) tmp.delete()
                    val md = MessageDigest.getInstance("SHA-256")
                    executeGithubWithAllowedRedirects(dlHttp, req).use { resp ->
                        if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                        if (!isAllowedGithubUrl(resp.request.url)) error("Disallowed update host: ${resp.request.url.host}")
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
            if (!asset.sha256.isNullOrBlank()) {
                if (!actualSha.equals(asset.sha256, ignoreCase = true)) {
                    error("SHA-256 mismatch (expected ${asset.sha256.take(12)}…, got ${actualSha.take(12)}…)")
                }
            }
            if (verifySelfApkSignature) {
                verifyClientApkMatchesInstalled(context, tmp)?.let { err -> error(err) }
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

    @Suppress("DEPRECATION")
    private fun verifyClientApkMatchesInstalled(context: Context, apkFile: File): String? {
        val pm = context.packageManager
        val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES or android.content.pm.PackageManager.GET_SIGNATURES
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
            ?: return "installed_info_unavailable"
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return "invalid_apk"
        if (archive.packageName != context.packageName) return "package_mismatch"
        if (archive.longVersionCode < installed.longVersionCode) return "downgrade_rejected"
        fun hashes(info: android.content.pm.PackageInfo): Set<String> {
            val sigs = info.signingInfo?.apkContentsSigners ?: info.signatures
            if (sigs.isNullOrEmpty()) return emptySet()
            return sigs.map { sig ->
                MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            }.toSet()
        }
        val instCerts = hashes(installed)
        val archCerts = hashes(archive)
        return if (instCerts.isNotEmpty() && instCerts == archCerts) null else "signature_mismatch"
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

    fun buildClientInstallPendingIntent(context: Context, apkFile: File): PendingIntent? = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        PendingIntent.getActivity(
            context,
            NOTIF_UPDATE + 2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }.getOrNull()

    fun launchClientInstall(context: Context, apkFile: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            openUnknownSourcesSettings(context)
            return false
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    data class PushSummary(
        val mode: String,
        val wireBytes: Long,
        val fullBytes: Long,
        val responseBody: String
    )

    private val manifestHttp by lazy {
        pushHttp.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private fun resolvePinnedUpdateUrl(p2pAddr: String): String {
        val url = ClientLogic.buildBridgeUpdateUrl(p2pAddr)
            ?: error("Tailscale server IP:port not set")
        val parsed = URI(url)
        val host = parsed.host?.trim('[', ']').orEmpty()
        val resolvedIp = if (host.isNotBlank()) runCatching { InetAddress.getByName(host).hostAddress }.getOrNull() else null
        if (resolvedIp == null || !SharedHelpers.isTailscaleOrLoopback(resolvedIp)) {
            error("HTTP OTA is allowed only over Tailscale (100.64.0.0/10)")
        }
        val pinnedHost = if (':' in resolvedIp) "[$resolvedIp]" else resolvedIp
        val pinnedPort = if (parsed.port > 0) ":${parsed.port}" else ""
        return "${parsed.scheme}://$pinnedHost$pinnedPort${parsed.rawPath}"
    }

    private fun fetchServerManifest(pinnedUpdateUrl: String, token: String): ApkDeltaCodec.Manifest? {
        val manifestUrl = "${pinnedUpdateUrl.trimEnd('/')}/manifest"
        val req = Request.Builder()
            .url(manifestUrl)
            .header("Connection", "close")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return runCatching {
            manifestHttp.newCall(req).execute().use { resp ->
                if (resp.code != 200) return null
                ApkDeltaCodec.parseManifest(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /**
     * Pushes [apkFile] to Tone Server using the fastest supported transfer:
     * 1. FastCDC block delta + GZIP (skips unchanged ~5.4 MB WebRTC .so and compresses changed DEX).
     * 2. GZIP-compressed full APK (when server supports gzip but delta doesn't save enough).
     * 3. Legacy raw APK POST (automatic fallback for older Tone Server versions without /update/manifest).
     */
    fun pushServerApk(
        p2pAddr: String,
        token: String,
        apkFile: File,
        sha256: String,
        workDir: File? = apkFile.parentFile,
        onTransferInfo: ((mode: String, wireBytes: Long, fullBytes: Long) -> Unit)? = null,
        onProgress: ((percent: Int) -> Unit)? = null
    ): PushSummary {
        if (token.isBlank()) error("Server token not set")
        val pinnedUrl = resolvePinnedUpdateUrl(p2pAddr)
        val fullBytes = apkFile.length()
        val manifest = fetchServerManifest(pinnedUrl, token)
        val tmpDir = workDir ?: apkFile.parentFile ?: File(".")
        val deltaTmp = File(tmpDir, "tone-server-delta.gz")
        val gzipTmp = File(tmpDir, "tone-server-full.gz")
        try {
            if (manifest != null) {
                // Fast path 1: FastCDC block delta + GZIP
                if (manifest.chunks.isNotEmpty()) {
                    val deltaStats = runCatching {
                        ApkDeltaCodec.createDeltaFile(apkFile, manifest.chunks, deltaTmp)
                    }.getOrNull()
                    if (deltaStats != null && deltaTmp.isFile && deltaTmp.length() in 1 until (fullBytes * 85L / 100L)) {
                        onTransferInfo?.invoke("delta", deltaTmp.length(), fullBytes)
                        val (code, body) = postOtaPayload(
                            pinnedUrl = pinnedUrl,
                            token = token,
                            payloadFile = deltaTmp,
                            apkSha256 = sha256,
                            deltaHeader = ApkDeltaCodec.PROTOCOL_HEADER,
                            baseSha256 = manifest.baseSha256,
                            gzipEncoded = true,
                            onProgress = onProgress
                        )
                        if (code in 200..299) {
                            return PushSummary("delta+gzip", deltaTmp.length(), fullBytes, body)
                        }
                        // If base changed between manifest fetch and upload, fall through to GZIP full upload.
                        if (code != 409 || !body.contains("base_changed")) {
                            error("HTTP $code: $body")
                        }
                    }
                }
                // Fast path 2: GZIP full APK
                if (manifest.gzipSupported) {
                    val gzLen = runCatching { ApkDeltaCodec.gzipFile(apkFile, gzipTmp) }.getOrDefault(Long.MAX_VALUE)
                    if (gzipTmp.isFile && gzLen in 1 until fullBytes) {
                        onTransferInfo?.invoke("gzip", gzLen, fullBytes)
                        val (code, body) = postOtaPayload(
                            pinnedUrl = pinnedUrl,
                            token = token,
                            payloadFile = gzipTmp,
                            apkSha256 = sha256,
                            deltaHeader = null,
                            baseSha256 = null,
                            gzipEncoded = true,
                            onProgress = onProgress
                        )
                        if (code !in 200..299) error("HTTP $code: $body")
                        return PushSummary("gzip", gzLen, fullBytes, body)
                    }
                }
            }
            // Compatibility path: legacy raw APK POST for older Tone Server versions
            onTransferInfo?.invoke("raw", fullBytes, fullBytes)
            val (code, body) = postOtaPayload(
                pinnedUrl = pinnedUrl,
                token = token,
                payloadFile = apkFile,
                apkSha256 = sha256,
                deltaHeader = null,
                baseSha256 = null,
                gzipEncoded = false,
                onProgress = onProgress
            )
            if (code !in 200..299) error("HTTP $code: $body")
            return PushSummary("raw", fullBytes, fullBytes, body)
        } finally {
            runCatching { deltaTmp.delete() }
            runCatching { gzipTmp.delete() }
        }
    }

    private fun postOtaPayload(
        pinnedUrl: String,
        token: String,
        payloadFile: File,
        apkSha256: String,
        deltaHeader: String?,
        baseSha256: String?,
        gzipEncoded: Boolean,
        onProgress: ((percent: Int) -> Unit)?
    ): Pair<Int, String> {
        val mediaType = if (deltaHeader != null) "application/octet-stream" else "application/vnd.android.package-archive"
        val baseBody = payloadFile.asRequestBody(mediaType.toMediaType())
        val reqBody = if (onProgress == null) baseBody else object : RequestBody() {
            override fun contentType() = baseBody.contentType()
            override fun contentLength() = baseBody.contentLength()
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                val total = contentLength().coerceAtLeast(1L)
                var sent = 0L
                var lastPct = -1
                var lastEmitMs = 0L
                payloadFile.inputStream().use { input ->
                    val buf = ByteArray(128 * 1024)
                    var n = input.read(buf)
                    while (n >= 0) {
                        if (n > 0) {
                            sink.write(buf, 0, n)
                            sent += n
                            val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                            val now = System.currentTimeMillis()
                            if (pct != lastPct && (pct == 0 || pct == 100 || pct - lastPct >= 5 || now - lastEmitMs >= 400L)) {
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
        val reqBuilder = Request.Builder()
            .url(pinnedUrl)
            .header("Connection", "close")
            .header("Authorization", "Bearer $token")
            .header("X-Apk-Sha256", apkSha256)
            .post(reqBody)
        if (gzipEncoded) reqBuilder.header("Content-Encoding", "gzip")
        if (!deltaHeader.isNullOrBlank()) reqBuilder.header("X-Tone-Delta", deltaHeader)
        if (!baseSha256.isNullOrBlank()) reqBuilder.header("X-Base-Sha256", baseSha256)
        pushHttp.newCall(reqBuilder.build()).execute().use { resp ->
            return resp.code to resp.body?.string().orEmpty()
        }
    }

    fun installedVersionName(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?" }
            .getOrDefault("?")
}
