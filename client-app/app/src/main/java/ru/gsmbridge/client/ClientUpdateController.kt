package ru.gsmbridge.client

import android.net.Uri
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File

/** Owns GitHub Releases checking, client APK download, and local/GitHub server OTA upload. */
internal class ClientUpdateController(
    private val activity: AppCompatActivity,
    private val prefs: ClientPrefs
) {
    @Volatile private var uploadingApk = false
    @Volatile private var serverUpdateAvailable = false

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
        val msg = ClientService.lastOtaNotice
        if (msg.isNotBlank()) {
            setServerProgress(false, status = msg)
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
        } else {
            setServerProgress(false)
        }
        refreshUpdateVersions()
    }

    fun maybeAutoCheckUpdates() {
        if (!prefs.autoUpdateEnabled) return
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheckMs >= AppUpdater.AUTO_CHECK_INTERVAL_MS) {
            checkGithubUpdates(silent = true)
        }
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
                    setUpdateStatus(msg)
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

    private fun serverUploadProgress(pct: Int) {
        val appCtx = activity.applicationContext
        val title = appCtx.getString(R.string.upd_notif_server)
        val status = if (pct < 100) appCtx.getString(R.string.upd_uploading_pct, pct)
        else appCtx.getString(R.string.upd_verifying_installing)
        AppUpdater.showUpdateNotification(appCtx, title, status, progress = if (pct < 100) pct else -1)
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            setServerProgress(true, if (pct < 100) pct else null, status)
        }
    }

    private fun downloadProgress(notifTitleRes: Int, assetName: String, pct: Int) {
        val appCtx = activity.applicationContext
        val status = if (pct < 0) appCtx.getString(R.string.upd_downloading, assetName)
        else appCtx.getString(R.string.upd_downloading_pct, pct)
        AppUpdater.showUpdateNotification(appCtx, appCtx.getString(notifTitleRes), status, progress = pct)
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            setServerProgress(true, if (pct < 0) null else pct, status)
        }
    }

    private fun downloadAndInstallClient(asset: ClientLogic.ReleaseAsset) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.upd_perm_title))
                .setMessage(activity.getString(R.string.upd_perm_msg))
                .setPositiveButton(activity.getString(R.string.upd_perm_open)) { _, _ ->
                    AppUpdater.openUnknownSourcesSettings(activity)
                }
                .setNegativeButton(activity.getString(R.string.btn_cancel), null)
                .show()
            return
        }
        if (uploadingApk) {
            Toast.makeText(activity, activity.getString(R.string.upd_already_running), Toast.LENGTH_SHORT).show()
            return
        }
        uploadingApk = true
        val appCtx = activity.applicationContext
        val notifTitle = appCtx.getString(R.string.upd_notif_client)
        val btn = activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh)
        btn.isEnabled = false
        val startStatus = appCtx.getString(R.string.upd_downloading, asset.name)
        setServerProgress(true, null, startStatus)
        AppUpdater.showUpdateNotification(appCtx, notifTitle, startStatus, progress = -1)
        Thread {
            val res = try {
                runCatching {
                    AppUpdater.downloadAndVerify(appCtx, asset, "tone-client-update.apk") { pct ->
                        downloadProgress(R.string.upd_notif_client, asset.name, pct)
                    }.first
                }
            } finally {
                uploadingApk = false
            }
            val finalMsg = res.fold(
                onSuccess = { file ->
                    val launched = AppUpdater.launchClientInstall(appCtx, file)
                    if (launched) appCtx.getString(R.string.upd_installer_opened, asset.name)
                    else appCtx.getString(R.string.upd_allow_unknown)
                },
                onFailure = { err -> appCtx.getString(R.string.upd_client_err, err.message ?: "?") }
            )
            AppUpdater.showUpdateNotification(appCtx, notifTitle, finalMsg, progress = null, ongoing = false)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                btn.isEnabled = true
                setServerProgress(false, status = finalMsg)
            }
        }.start()
    }

    private fun downloadAndPushServer(asset: ClientLogic.ReleaseAsset) {
        val appCtx = activity.applicationContext
        val notifTitle = appCtx.getString(R.string.upd_notif_server)
        // Prefer direct GitHub download on the server (avoids slow 16 MB phone-to-phone Tailscale/DERP uploads).
        val svc = ClientService.instance
        if (ClientService.connected && ClientService.phoneOnline && svc != null) {
            if (svc.requestServerGithubUpdate(asset.downloadUrl, asset.sha256)) {
                ClientService.markServerUpdating()
                val msg = appCtx.getString(R.string.upd_server_remote_sent)
                setServerProgress(true, null, msg)
                AppUpdater.showUpdateNotification(appCtx, notifTitle, msg, progress = -1)
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                return
            }
        }
        // Fallback: if the WS channel is offline but Tailscale P2P HTTP OTA is configured, push via port 8766.
        if (AppUpdater.isP2pOtaReady(prefs)) {
            val btn = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
            runServerOta(btn, appCtx.getString(R.string.upd_downloading, asset.name)) {
                val dlName = if (asset.name.endsWith(".zip", ignoreCase = true)) {
                    "tone-server-update.zip"
                } else {
                    "tone-server-update.apk"
                }
                AppUpdater.downloadAndVerify(appCtx, asset, dlName) { pct ->
                    downloadProgress(R.string.upd_notif_server, asset.name, pct)
                }.first
            }
            return
        }
        Toast.makeText(activity, activity.getString(R.string.upd_server_offline), Toast.LENGTH_SHORT).show()
    }

    fun uploadBridgeApk(uri: Uri) {
        val btn = activity.findViewById<MaterialButton>(R.id.btnUpdateBridge)
        runServerOta(btn, activity.getString(R.string.upd_preparing)) {
            val rawTmp = File(activity.cacheDir, "bridge_upload.bin")
            activity.contentResolver.openInputStream(uri)?.use { input ->
                AppUpdater.copyBounded(input, rawTmp, AppUpdater.MAX_SERVER_APK_BYTES)
            } ?: error("Failed to read file")
            rawTmp
        }
    }

    private fun runServerOta(triggerBtn: MaterialButton, initialStatus: String, prepareFile: () -> File) {
        if (!AppUpdater.isP2pOtaReady(prefs)) {
            Toast.makeText(activity, activity.getString(R.string.upd_need_p2p), Toast.LENGTH_SHORT).show()
            return
        }
        if (uploadingApk) {
            Toast.makeText(activity, activity.getString(R.string.upd_already_running), Toast.LENGTH_SHORT).show()
            return
        }
        uploadingApk = true
        triggerBtn.isEnabled = false
        val appCtx = activity.applicationContext
        val notifTitle = appCtx.getString(R.string.upd_notif_server)
        val logView = activity.findViewById<TextView>(R.id.tvClientLog)
        setServerProgress(true, null, initialStatus)
        AppUpdater.showUpdateNotification(appCtx, notifTitle, initialStatus, progress = -1)
        Thread {
            var rawTmp: File? = null
            val extractedTmp = File(appCtx.cacheDir, "tone-server-update-extracted.apk")
            var stage = "prepare"
            var ok = false
            val msg = try {
                runCatching {
                    val file = prepareFile().also { rawTmp = it }
                    stage = "extract"
                    AppUpdater.showUpdateNotification(appCtx, notifTitle, appCtx.getString(R.string.upd_preparing), progress = -1)
                    val (apkFile, sha256) = AppUpdater.extractServerApkAndSha256(file, extractedTmp)
                    stage = "upload"
                    AppUpdater.pushServerApk(prefs.redmiAddr, prefs.token, apkFile, sha256, onProgress = ::serverUploadProgress)
                    ClientService.markServerUpdating()
                    ok = true
                    appCtx.getString(R.string.upd_server_rebooting)
                }.getOrElse { appCtx.getString(R.string.upd_server_err, "[$stage] ${it.message ?: "?"}") }
            } finally {
                runCatching { rawTmp?.delete() }
                runCatching { extractedTmp.delete() }
                uploadingApk = false
            }
            AppUpdater.showUpdateNotification(appCtx, notifTitle, msg, progress = if (ok) -1 else null, ongoing = ok)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                triggerBtn.isEnabled = true
                setServerProgress(false, status = msg)
                logView.append("$msg\n")
                Toast.makeText(activity, msg.take(120), Toast.LENGTH_LONG).show()
            }
        }.start()
    }
}
