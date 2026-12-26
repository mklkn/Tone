package ru.gsmbridge.client

import android.app.PendingIntent
import android.net.Uri
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File

/** Owns GitHub Releases checking, client APK download, and local/GitHub server OTA upload. */
internal class ClientUpdateController(
    private val activity: AppCompatActivity,
    private val prefs: ClientPrefs
) {
    companion object {
        private const val SILENT_CHECK_COOLDOWN_MS = 30 * 60_000L
        @Volatile private var lastSilentAttemptMs = 0L
    }

    @Volatile private var serverUpdateAvailable = false
    private var permDialog: AlertDialog? = null

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                permDialog?.dismiss()
                permDialog = null
            }
        })
    }

    fun bindViews(onPickFile: () -> Unit) {
        val swAutoUpdate = activity.findViewById<MaterialSwitch>(R.id.swAutoUpdate)
        val btnCheckUpdates = activity.findViewById<MaterialButton>(R.id.btnCheckUpdates)
        val btnUpdateClientGh = activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh)
        val btnUpdateServerGh = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
        val btnUpdateBridge = activity.findViewById<MaterialButton>(R.id.btnUpdateBridge)

        swAutoUpdate.isChecked = prefs.autoUpdateEnabled
        swAutoUpdate.setOnCheckedChangeListener { _, checked ->
            prefs.autoUpdateEnabled = checked
        }
        btnCheckUpdates.setOnClickListener {
            checkGithubUpdates(silent = false)
        }
        btnUpdateClientGh.setOnClickListener {
            val asset = AppUpdater.latestRelease?.clientAsset ?: return@setOnClickListener
            downloadAndInstallClient(asset)
        }
        btnUpdateServerGh.setOnClickListener {
            val asset = AppUpdater.latestRelease?.serverAsset ?: return@setOnClickListener
            downloadAndPushServer(asset)
        }
        btnUpdateBridge.setOnClickListener {
            if (!AppUpdater.isP2pOtaReady(prefs)) {
                Toast.makeText(activity, activity.getString(R.string.upd_need_p2p), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onPickFile()
        }
        syncUpdateButtons()
        syncOtaProgress()
    }

    fun syncModeVisibility() {
        val btnServerGh = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
        btnServerGh.visibility = if (serverUpdateAvailable) View.VISIBLE else View.GONE
    }

    fun refreshUpdateVersions() {
        val clientVer = AppUpdater.installedVersionName(activity)
        val t = ClientService.lastTelemetry
        val serverVer = t?.optString("app_version")?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.updates_server_disconnected)
        val ota = t?.optString("last_ota_status")?.takeIf { it.isNotBlank() }
        val base = activity.getString(R.string.updates_versions_fmt, clientVer, serverVer)
        activity.findViewById<TextView>(R.id.tvUpdateVersions).text = if (ota != null) "$base\nOTA: $ota" else base
        syncUpdateButtons()
        syncOtaProgress()
    }

    private fun syncUpdateButtons() {
        val info = AppUpdater.latestRelease ?: return
        val clientVer = AppUpdater.installedVersionName(activity)
        val serverVer = ClientService.lastTelemetry?.optString("app_version")?.takeIf { it.isNotBlank() }
        val (clientNew, serverNew) = AppUpdater.evaluateTargets(info, clientVer, serverVer)
        serverUpdateAvailable = serverNew
        val btnClientGh = activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh)
        val btnServerGh = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
        btnClientGh.visibility = if (clientNew) View.VISIBLE else View.GONE
        if (clientNew) btnClientGh.text = activity.getString(R.string.upd_btn_client_new, info.tag)
        btnServerGh.visibility = if (serverNew) View.VISIBLE else View.GONE
        if (serverNew) btnServerGh.text = activity.getString(R.string.upd_btn_server_new, info.tag)
    }

    fun onOtaDone() {
        syncOtaProgress()
        val st = AppUpdater.otaUiState
        if (!st.active && !ClientService.isServerUpdating() && st.status.isBlank()) {
            activity.findViewById<TextView>(R.id.tvUpdateStatus).apply {
                text = ""
                visibility = View.GONE
            }
        }
        refreshUpdateVersions()
    }

    fun syncOtaProgress() {
        if (activity.isFinishing || activity.isDestroyed) return
        val st = AppUpdater.otaUiState
        val waitingServer = ClientService.isServerUpdating()
        val showProgress = st.active || waitingServer
        val pct = if (st.active) st.percent else null
        val statusText = st.status.ifBlank {
            if (waitingServer) activity.getString(R.string.upd_server_rebooting) else ""
        }
        setServerProgress(showProgress, pct, statusText.takeIf { it.isNotBlank() })
        val busy = AppUpdater.otaInFlight.get() || waitingServer
        activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh).isEnabled = !busy
        activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh).isEnabled = !busy
        activity.findViewById<MaterialButton>(R.id.btnUpdateBridge).isEnabled = !busy
        AppUpdater.consumePendingOtaToast()?.let { msg ->
            Toast.makeText(activity, msg.take(120), Toast.LENGTH_LONG).show()
        }
    }

    fun maybeAutoCheckUpdates() {
        if (!prefs.autoUpdateEnabled) return
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheckMs < AppUpdater.AUTO_CHECK_INTERVAL_MS) return
        val monoNow = System.nanoTime() / 1_000_000L
        if (lastSilentAttemptMs > 0L && monoNow - lastSilentAttemptMs < SILENT_CHECK_COOLDOWN_MS) return
        lastSilentAttemptMs = monoNow
        checkGithubUpdates(silent = true)
    }

    private fun checkGithubUpdates(silent: Boolean) {
        val repo = AppUpdater.DEFAULT_GITHUB_REPO
        if (!AppUpdater.checkInFlight.compareAndSet(false, true)) return
        val btnCheck = activity.findViewById<MaterialButton>(R.id.btnCheckUpdates)
        val btnClientGh = activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh)
        val btnServerGh = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
        btnCheck.isEnabled = false
        if (!silent) setUpdateStatus(activity.getString(R.string.upd_checking, repo))
        Thread {
            val res = try {
                runCatching { AppUpdater.fetchLatestRelease(repo) }
            } finally {
                AppUpdater.checkInFlight.set(false)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                btnCheck.isEnabled = true
                res.onSuccess { info ->
                    val clientVer = AppUpdater.installedVersionName(activity)
                    val serverVer = ClientService.lastTelemetry?.optString("app_version")?.takeIf { it.isNotBlank() }
                    if (serverVer != null) prefs.lastUpdateCheckMs = System.currentTimeMillis()
                    AppUpdater.latestRelease = info
                    val (clientNew, serverNew) = AppUpdater.evaluateTargets(info, clientVer, serverVer)
                    serverUpdateAvailable = serverNew
                    btnClientGh.visibility = if (clientNew) View.VISIBLE else View.GONE
                    if (clientNew) btnClientGh.text = activity.getString(R.string.upd_btn_client_new, info.tag)
                    btnServerGh.visibility = if (serverNew) View.VISIBLE else View.GONE
                    if (serverNew) btnServerGh.text = activity.getString(R.string.upd_btn_server_new, info.tag)
                    val msg = when {
                        clientNew || serverNew -> {
                            val base = activity.getString(R.string.upd_available, info.tag)
                            if (serverVer == null) "$base ${activity.getString(R.string.upd_server_offline_suffix)}" else base
                        }
                        serverVer == null -> activity.getString(R.string.upd_client_ok_server_offline, clientVer)
                        else -> activity.getString(R.string.upd_up_to_date, clientVer, serverVer)
                    }
                    if (!silent || clientNew || serverNew) setUpdateStatus(msg)
                    if (silent && (clientNew || serverNew)) {
                        AppUpdater.notifyUpdateAvailableIfNew(activity.applicationContext, prefs, info.tag, clientNew, serverNew)
                    }
                }.onFailure { err ->
                    if (!silent) setUpdateStatus(activity.getString(R.string.upd_check_err, err.message ?: "?"))
                }
            }
        }.start()
    }

    private fun setUpdateStatus(text: String) {
        activity.findViewById<TextView>(R.id.tvUpdateStatus).apply {
            this.text = text
            visibility = View.VISIBLE
        }
    }

    private fun setServerProgress(visible: Boolean, percent: Int? = null, status: String? = null) {
        if (status != null) setUpdateStatus(status)
        activity.findViewById<LinearProgressIndicator>(R.id.pbServerUpdate).apply {
            if (visible) {
                val wantIndeterminate = percent == null
                // BaseProgressIndicator throws if isIndeterminate flips while VISIBLE.
                if (isIndeterminate != wantIndeterminate) {
                    visibility = View.INVISIBLE
                    isIndeterminate = wantIndeterminate
                }
                visibility = View.VISIBLE
                if (percent != null) setProgressCompat(percent.coerceIn(0, 100), true)
            } else {
                visibility = View.GONE
            }
        }
    }

    private fun serverUploadProgress(appCtx: android.content.Context, target: OtaTarget, pct: Int) {
        val title = appCtx.getString(R.string.upd_notif_server)
        val label = AppUpdater.activeTransferLabel
        val status = when {
            pct >= 100 -> appCtx.getString(R.string.upd_verifying_installing)
            label.isNotEmpty() -> appCtx.getString(R.string.upd_uploading_pct_info, label, pct)
            else -> appCtx.getString(R.string.upd_uploading_pct, pct)
        }
        AppUpdater.showUpdateNotification(appCtx, title, status, progress = if (pct < 100) pct else -1)
        AppUpdater.updateOtaUiState(active = true, percent = if (pct < 100) pct else null, status = status, target = target)
    }

    private fun downloadProgress(appCtx: android.content.Context, target: OtaTarget, notifTitleRes: Int, assetName: String, pct: Int) {
        val status = if (pct < 0) appCtx.getString(R.string.upd_downloading, assetName)
        else appCtx.getString(R.string.upd_downloading_pct, pct)
        AppUpdater.showUpdateNotification(appCtx, appCtx.getString(notifTitleRes), status, progress = pct)
        AppUpdater.updateOtaUiState(active = true, percent = if (pct < 0) null else pct, status = status, target = target)
    }

    private fun downloadAndInstallClient(asset: ClientLogic.ReleaseAsset) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            permDialog?.dismiss()
            permDialog = AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.upd_perm_title))
                .setMessage(activity.getString(R.string.upd_perm_msg))
                .setPositiveButton(activity.getString(R.string.upd_perm_open)) { _, _ ->
                    AppUpdater.openUnknownSourcesSettings(activity)
                }
                .setNegativeButton(activity.getString(R.string.btn_cancel), null)
                .setOnDismissListener { permDialog = null }
                .show()
            return
        }
        if (AppUpdater.otaInFlight.get() || ClientService.isServerUpdating() || !AppUpdater.otaInFlight.compareAndSet(false, true)) {
            Toast.makeText(activity, activity.getString(R.string.upd_already_running), Toast.LENGTH_SHORT).show()
            return
        }
        val appCtx = activity.applicationContext
        val notifTitle = appCtx.getString(R.string.upd_notif_client)
        val startStatus = appCtx.getString(R.string.upd_downloading, asset.name)
        AppUpdater.updateOtaUiState(active = true, percent = null, status = startStatus, target = OtaTarget.CLIENT_GH)
        AppUpdater.showUpdateNotification(appCtx, notifTitle, startStatus, progress = -1)
        Thread {
            val res = try {
                runCatching {
                    AppUpdater.downloadAndVerify(appCtx, asset, "tone-client-update.apk") { pct ->
                        downloadProgress(appCtx, OtaTarget.CLIENT_GH, R.string.upd_notif_client, asset.name, pct)
                    }.first
                }
            } finally {
                AppUpdater.otaInFlight.set(false)
            }
            var installPi: PendingIntent? = null
            val finalMsg = res.fold(
                onSuccess = { file ->
                    installPi = AppUpdater.buildClientInstallPendingIntent(appCtx, file)
                    val launched = AppUpdater.launchClientInstall(appCtx, file)
                    if (launched) appCtx.getString(R.string.upd_installer_opened, asset.name)
                    else appCtx.getString(R.string.upd_allow_unknown)
                },
                onFailure = { err -> appCtx.getString(R.string.upd_client_err, err.message ?: "?") }
            )
            AppUpdater.showUpdateNotification(appCtx, notifTitle, finalMsg, progress = null, ongoing = false, contentIntent = installPi)
            AppUpdater.updateOtaUiState(active = false, percent = null, status = finalMsg, target = OtaTarget.NONE)
        }.start()
    }

    private fun downloadAndPushServer(asset: ClientLogic.ReleaseAsset) {
        if (AppUpdater.otaInFlight.get() || ClientService.isServerUpdating()) {
            Toast.makeText(activity, activity.getString(R.string.upd_already_running), Toast.LENGTH_SHORT).show()
            return
        }
        val appCtx = activity.applicationContext
        val notifTitle = appCtx.getString(R.string.upd_notif_server)
        // Prefer direct GitHub download on the server (avoids slow 16 MB phone-to-phone Tailscale/DERP uploads).
        val svc = ClientService.instance
        if (ClientService.connected && ClientService.phoneOnline && svc != null) {
            if (svc.requestServerGithubUpdate(asset.downloadUrl, asset.sha256)) {
                ClientService.markServerUpdating()
                val msg = appCtx.getString(R.string.upd_server_remote_sent)
                AppUpdater.updateOtaUiState(active = true, percent = null, status = msg, target = OtaTarget.SERVER_GH, toast = msg)
                AppUpdater.showUpdateNotification(appCtx, notifTitle, msg, progress = -1)
                return
            }
        }
        // Fallback: if the WS channel is offline but Tailscale P2P HTTP OTA is configured, push via port 8766.
        if (AppUpdater.isP2pOtaReady(prefs)) {
            runServerOta(OtaTarget.SERVER_GH, appCtx.getString(R.string.upd_downloading, asset.name)) { extractedOut ->
                val dlName = if (asset.name.endsWith(".zip", ignoreCase = true)) {
                    "tone-server-update.zip"
                } else {
                    "tone-server-update.apk"
                }
                val rawFile = AppUpdater.downloadAndVerify(appCtx, asset, dlName) { pct ->
                    downloadProgress(appCtx, OtaTarget.SERVER_GH, R.string.upd_notif_server, asset.name, pct)
                }.first
                try {
                    val (apk, sha) = AppUpdater.extractServerApkAndSha256(rawFile, extractedOut)
                    if (apk == rawFile) {
                        if (!rawFile.renameTo(extractedOut)) {
                            rawFile.copyTo(extractedOut, overwrite = true)
                            runCatching { rawFile.delete() }
                        }
                        extractedOut to sha
                    } else {
                        apk to sha
                    }
                } finally {
                    if (rawFile.exists() && rawFile != extractedOut) runCatching { rawFile.delete() }
                }
            }
            return
        }
        Toast.makeText(activity, activity.getString(R.string.upd_server_offline), Toast.LENGTH_SHORT).show()
    }

    fun uploadBridgeApk(uri: Uri) {
        val resolver = activity.applicationContext.contentResolver
        runServerOta(OtaTarget.SERVER_LOCAL, activity.getString(R.string.upd_preparing)) { extractedOut ->
            AppUpdater.extractServerApkFromStream(
                openStream = { resolver.openInputStream(uri) },
                extractedApkOut = extractedOut
            )
        }
    }

    private fun runServerOta(
        target: OtaTarget,
        initialStatus: String,
        prepareApkAndSha: (extractedApkOut: File) -> Pair<File, String>
    ) {
        if (!AppUpdater.isP2pOtaReady(prefs)) {
            Toast.makeText(activity, activity.getString(R.string.upd_need_p2p), Toast.LENGTH_SHORT).show()
            return
        }
        if (AppUpdater.otaInFlight.get() || ClientService.isServerUpdating() || !AppUpdater.otaInFlight.compareAndSet(false, true)) {
            Toast.makeText(activity, activity.getString(R.string.upd_already_running), Toast.LENGTH_SHORT).show()
            return
        }
        val appCtx = activity.applicationContext
        val notifTitle = appCtx.getString(R.string.upd_notif_server)
        AppUpdater.updateOtaUiState(active = true, percent = null, status = initialStatus, target = target)
        AppUpdater.showUpdateNotification(appCtx, notifTitle, initialStatus, progress = -1)
        Thread {
            val extractedTmp = File(appCtx.cacheDir, "tone-server-update-extracted.apk")
            var stage = "extract"
            var ok = false
            var detailLog = ""
            val msg = try {
                runCatching {
                    val (apkFile, sha256) = prepareApkAndSha(extractedTmp)
                    stage = "upload"
                    AppUpdater.activeTransferLabel = ""
                    val summary = AppUpdater.pushServerApk(
                        p2pAddr = prefs.redmiAddr,
                        token = prefs.token,
                        apkFile = apkFile,
                        sha256 = sha256,
                        workDir = appCtx.cacheDir,
                        onTransferInfo = { mode, wireBytes, fullBytes ->
                            val wireMb = String.format(java.util.Locale.US, "%.1f", wireBytes / 1_048_576.0)
                            val fullMb = String.format(java.util.Locale.US, "%.1f", fullBytes / 1_048_576.0)
                            AppUpdater.activeTransferLabel = if (wireBytes < fullBytes) "$mode: $wireMb / $fullMb MB" else "$mode: $fullMb MB"
                        },
                        onProgress = { pct -> serverUploadProgress(appCtx, target, pct) }
                    )
                    detailLog = "OTA [${summary.mode}]: ${summary.wireBytes / 1024} KB / ${summary.fullBytes / 1024} KB"
                    ClientService.markServerUpdating()
                    ok = true
                    appCtx.getString(R.string.upd_server_rebooting)
                }.getOrElse { appCtx.getString(R.string.upd_server_err, "[$stage] ${it.message ?: "?"}") }
            } finally {
                runCatching { extractedTmp.delete() }
                AppUpdater.otaInFlight.set(false)
            }
            AppUpdater.showUpdateNotification(appCtx, notifTitle, msg, progress = if (ok) -1 else null, ongoing = ok)
            if (detailLog.isNotEmpty()) ClientService.onLog?.invoke(detailLog)
            ClientService.onLog?.invoke(msg)
            AppUpdater.updateOtaUiState(
                active = ok,
                percent = null,
                status = msg,
                target = if (ok) target else OtaTarget.NONE,
                toast = msg
            )
        }.start()
    }
}
