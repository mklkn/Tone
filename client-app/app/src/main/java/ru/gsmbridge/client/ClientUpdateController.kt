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
    @Volatile private var checkingUpdates = false
    @Volatile private var latestRelease: ReleaseInfo? = null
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
            val asset = latestRelease?.clientAsset ?: return@setOnClickListener
            downloadAndInstallClient(asset)
        }
        btnUpdateServerGh.setOnClickListener {
            val asset = latestRelease?.serverAsset ?: return@setOnClickListener
            downloadAndPushServer(asset)
        }
        btnUpdateBridge.setOnClickListener {
            if (prefs.connectionMode != "p2p" || ClientLogic.buildBridgeUpdateUrl(prefs.redmiAddr) == null || prefs.token.isBlank()) {
                Toast.makeText(activity, activity.getString(R.string.upd_need_p2p), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onPickFile()
        }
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
    }

    fun onOtaDone() {
        val msg = ClientService.lastOtaNotice
        if (msg.isNotBlank()) {
            setServerProgress(false, status = msg)
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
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
        if (checkingUpdates) return
        checkingUpdates = true
        val btnCheck = activity.findViewById<MaterialButton>(R.id.btnCheckUpdates)
        val btnClientGh = activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh)
        val btnServerGh = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
        btnCheck.isEnabled = false
        if (!silent) setUpdateStatus(activity.getString(R.string.upd_checking, repo))
        Thread {
            val res = runCatching { AppUpdater.fetchLatestRelease(repo) }
            checkingUpdates = false
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                btnCheck.isEnabled = true
                res.onSuccess { info ->
                    prefs.lastUpdateCheckMs = System.currentTimeMillis()
                    latestRelease = info
                    val clientVer = AppUpdater.installedVersionName(activity)
                    val serverVer = ClientService.lastTelemetry?.optString("app_version")?.takeIf { it.isNotBlank() }
                    val clientNew = info.clientAsset != null && ClientLogic.isNewerVersion(info.tag, clientVer)
                    val serverNew = ClientLogic.isServerUpdateAvailable(info.serverAsset != null, info.tag, serverVer)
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
                        Toast.makeText(activity, activity.getString(R.string.upd_auto_toast, info.tag), Toast.LENGTH_LONG).show()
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

    private fun serverUploadProgress(pct: Int) = activity.runOnUiThread {
        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
        if (pct < 100) setServerProgress(true, pct, activity.getString(R.string.upd_uploading_pct, pct))
        else setServerProgress(true, null, activity.getString(R.string.upd_verifying_installing))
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
        val btn = activity.findViewById<MaterialButton>(R.id.btnUpdateClientGh)
        btn.isEnabled = false
        setUpdateStatus(activity.getString(R.string.upd_downloading, asset.name))
        Thread {
            val res = try {
                runCatching { AppUpdater.downloadAndVerify(activity, asset, "tone-client-update.apk").first }
            } finally {
                uploadingApk = false
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                btn.isEnabled = true
                res.onSuccess { file ->
                    val launched = AppUpdater.launchClientInstall(activity, file)
                    setUpdateStatus(
                        if (launched) activity.getString(R.string.upd_installer_opened, asset.name)
                        else activity.getString(R.string.upd_allow_unknown)
                    )
                }.onFailure { err ->
                    setUpdateStatus(activity.getString(R.string.upd_client_err, err.message ?: "?"))
                }
            }
        }.start()
    }

    private fun downloadAndPushServer(asset: ClientLogic.ReleaseAsset) {
        // Tailscale P2P uses direct local HTTP upload (works even if server lacks GitHub access); other modes instruct server to download from GitHub directly.
        if (prefs.connectionMode == "p2p" && ClientLogic.buildBridgeUpdateUrl(prefs.redmiAddr) != null && prefs.token.isNotBlank()) {
            val btn = activity.findViewById<MaterialButton>(R.id.btnUpdateServerGh)
            runServerOta(btn, activity.getString(R.string.upd_downloading, asset.name)) {
                val dlName = if (asset.name.endsWith(".zip", ignoreCase = true)) {
                    "tone-server-update.zip"
                } else {
                    "tone-server-update.apk"
                }
                AppUpdater.downloadAndVerify(activity, asset, dlName).first
            }
            return
        }
        val svc = ClientService.instance
        if (!ClientService.connected || !ClientService.phoneOnline || svc == null) {
            Toast.makeText(activity, activity.getString(R.string.upd_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        if (svc.requestServerGithubUpdate(asset.downloadUrl, asset.sha256)) {
            ClientService.markServerUpdating()
            setServerProgress(true, null, activity.getString(R.string.upd_server_remote_sent))
            Toast.makeText(activity, activity.getString(R.string.upd_server_remote_sent), Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(activity, activity.getString(R.string.upd_server_offline), Toast.LENGTH_SHORT).show()
        }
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
        if (prefs.connectionMode != "p2p" || ClientLogic.buildBridgeUpdateUrl(prefs.redmiAddr) == null || prefs.token.isBlank()) {
            Toast.makeText(activity, activity.getString(R.string.upd_need_p2p), Toast.LENGTH_SHORT).show()
            return
        }
        if (uploadingApk) {
            Toast.makeText(activity, activity.getString(R.string.upd_already_running), Toast.LENGTH_SHORT).show()
            return
        }
        uploadingApk = true
        triggerBtn.isEnabled = false
        val logView = activity.findViewById<TextView>(R.id.tvClientLog)
        setServerProgress(true, null, initialStatus)
        Thread {
            var rawTmp: File? = null
            val extractedTmp = File(activity.cacheDir, "tone-server-update-extracted.apk")
            val msg = try {
                runCatching {
                    val file = prepareFile().also { rawTmp = it }
                    val (apkFile, sha256) = AppUpdater.extractServerApkAndSha256(file, extractedTmp)
                    AppUpdater.pushServerApk(prefs.redmiAddr, prefs.token, apkFile, sha256, onProgress = ::serverUploadProgress)
                    ClientService.markServerUpdating()
                    activity.getString(R.string.upd_server_rebooting)
                }.getOrElse { activity.getString(R.string.upd_server_err, it.message ?: "?") }
            } finally {
                runCatching { rawTmp?.delete() }
                runCatching { extractedTmp.delete() }
                uploadingApk = false
            }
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
