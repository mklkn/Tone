package ru.gsmbridge.client

import android.app.PendingIntent
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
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
    private var toneRelayOtaDialog: AlertDialog? = null
    private val statusHideHandler = Handler(Looper.getMainLooper())
    private var statusHideRunnable: Runnable? = null
    @Volatile private var pendingTempSwitchTarget: TransportProfile? = null
    @Volatile private var pendingReturnProfile: TransportProfile? = null
    @Volatile private var pendingAllowSlowMqtt: Boolean = false

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                cancelStatusAutoHide()
                permDialog?.dismiss()
                permDialog = null
                toneRelayOtaDialog?.dismiss()
                toneRelayOtaDialog = null
            }
        })
    }

    private fun cancelStatusAutoHide() {
        statusHideRunnable?.let { statusHideHandler.removeCallbacks(it) }
        statusHideRunnable = null
    }

    private fun hideUpdateStatusNow() {
        cancelStatusAutoHide()
        if (activity.isFinishing || activity.isDestroyed) return
        activity.findViewById<TextView>(R.id.tvUpdateStatus)?.apply {
            text = ""
            visibility = View.GONE
        }
    }

    private fun scheduleStatusAutoHide(delayMs: Long) {
        cancelStatusAutoHide()
        val r = Runnable {
            statusHideRunnable = null
            if (!AppUpdater.otaUiState.active && !ClientService.isServerUpdating()) {
                AppUpdater.clearFinishedOtaStatusIfIdle(serverWaiting = false)
                hideUpdateStatusNow()
            }
        }
        statusHideRunnable = r
        statusHideHandler.postDelayed(r, delayMs.coerceAtLeast(0L))
    }

    fun clearPendingOtaSwitch() {
        pendingTempSwitchTarget = null
        pendingReturnProfile = null
        pendingAllowSlowMqtt = false
    }

    /** Clears finished update status (success or error) immediately when user returns to / reopens the app. */
    fun onAppReopened() {
        if (AppUpdater.otaUiState.active || ClientService.isServerUpdating()) return
        AppUpdater.clearFinishedOtaStatusIfIdle(serverWaiting = false)
        hideUpdateStatusNow()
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
            if (ClientService.activeCallState != "idle") {
                Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_ota), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val directP2pReady = prefs.connectionMode == "p2p" && AppUpdater.isP2pOtaReady(prefs)
            val relayOnline = ClientService.connected && ClientService.phoneOnline && ClientService.instance != null
            if (!directP2pReady && !relayOnline && !AppUpdater.isP2pOtaReady(prefs)) {
                Toast.makeText(activity, activity.getString(R.string.upd_server_offline), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!directP2pReady && relayOnline) {
                val isSlowMqtt = ClientService.isToneRelayCallBlocked(prefs)
                if (isSlowMqtt) {
                    showToneRelaySlowOtaDialog(onPickFile)
                    return@setOnClickListener
                }
                if (!ClientService.serverSupportsRelayOta()) {
                    Toast.makeText(activity, activity.getString(R.string.upd_server_needs_relay_ota_upgrade), Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
            }
            pendingTempSwitchTarget = null
            pendingReturnProfile = null
            pendingAllowSlowMqtt = false
            onPickFile()
        }
        onAppReopened()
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
        val nowMono = SharedHelpers.monoMs()
        var st = AppUpdater.otaUiState
        val waitingServer = ClientService.isServerUpdating()
        if (!waitingServer && st.isExpired(nowMono)) {
            AppUpdater.clearFinishedOtaStatusIfIdle(serverWaiting = false)
            hideUpdateStatusNow()
            st = AppUpdater.otaUiState
        }
        val showProgress = st.active || waitingServer
        val pct = if (st.active) st.percent else null
        val statusText = st.status.ifBlank {
            if (waitingServer) activity.getString(R.string.upd_server_rebooting) else ""
        }
        setServerProgress(showProgress, pct, statusText.takeIf { it.isNotBlank() })
        if (!showProgress && st.expiresAtMonoMs > 0L && st.status.isNotBlank()) {
            scheduleStatusAutoHide((st.expiresAtMonoMs - nowMono).coerceAtLeast(0L))
        } else if (showProgress) {
            cancelStatusAutoHide()
        }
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
        val monoNow = SharedHelpers.monoMs()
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
                    AppUpdater.downloadAndVerify(appCtx, asset, "tone-client-update.apk", verifySelfApkSignature = true) { pct ->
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
            AppUpdater.updateOtaUiState(
                active = false,
                percent = null,
                status = finalMsg,
                target = OtaTarget.NONE,
                autoHideAfterMs = if (res.isSuccess) AppUpdater.STATUS_AUTO_HIDE_MS else 0L
            )
        }.start()
    }

    private fun downloadAndPushServer(asset: ClientLogic.ReleaseAsset) {
        clearPendingOtaSwitch()
        if (ClientService.activeCallState != "idle") {
            Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_ota), Toast.LENGTH_SHORT).show()
            return
        }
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

    private fun showToneRelaySlowOtaDialog(onPickFile: () -> Unit) {
        toneRelayOtaDialog?.dismiss()
        val allProfiles = prefs.getTransportProfiles()
        val currentMqtt = allProfiles.firstOrNull { it.type == "mqtt" }
            ?: TransportProfile(id = "mqtt", type = "mqtt", e2eKey = prefs.mqttToken)
        val fastChannels = allProfiles.filter { p ->
            p.isValidForClient() && (p.type != "mqtt" || prefs.hasEnabledTurnForChannel("mqtt", ClientService.cfDynamicHasTurn))
        }.sortedBy { it.priority }

        val pickFastAndLaunch: (TransportProfile) -> Unit = { chosen ->
            if (chosen.type != "p2p" && !ClientService.serverSupportsRelayOta()) {
                Toast.makeText(activity, activity.getString(R.string.upd_server_needs_relay_ota_upgrade), Toast.LENGTH_LONG).show()
            } else {
                pendingTempSwitchTarget = chosen
                pendingReturnProfile = currentMqtt
                pendingAllowSlowMqtt = false
                onPickFile()
            }
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.ota_mqtt_slow_title))
            .setMessage(activity.getString(R.string.ota_mqtt_slow_msg))
            .setNegativeButton(activity.getString(R.string.btn_cancel), null)
            .setNeutralButton(activity.getString(R.string.ota_mqtt_btn_anyway)) { _, _ ->
                if (!ClientService.serverSupportsRelayOta()) {
                    Toast.makeText(activity, activity.getString(R.string.upd_server_needs_relay_ota_upgrade), Toast.LENGTH_LONG).show()
                } else {
                    pendingTempSwitchTarget = null
                    pendingReturnProfile = null
                    pendingAllowSlowMqtt = true
                    onPickFile()
                }
            }

        when {
            fastChannels.size == 1 -> {
                val only = fastChannels[0]
                builder.setPositiveButton(activity.getString(R.string.ota_mqtt_btn_via_fmt, only.displayTitle())) { _, _ ->
                    pickFastAndLaunch(only)
                }
            }
            fastChannels.size > 1 -> {
                builder.setPositiveButton(activity.getString(R.string.ota_mqtt_btn_other_channel)) { _, _ ->
                    val labels = fastChannels.map { ch ->
                        val probe = ClientService.channelProbes[ch.type]
                        if (probe != null && probe.ok && probe.rttMs > 0L) {
                            "${ch.displayTitle()} · ${probe.rttMs} ms"
                        } else {
                            ch.displayTitle()
                        }
                    }.toTypedArray()
                    val pickDlg = AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.ota_mqtt_pick_channel_title))
                        .setItems(labels) { _, which ->
                            fastChannels.getOrNull(which)?.let { pickFastAndLaunch(it) }
                        }
                        .setNegativeButton(activity.getString(R.string.btn_cancel), null)
                        .show()
                    toneRelayOtaDialog = pickDlg
                    pickDlg.setOnDismissListener { if (toneRelayOtaDialog === pickDlg) toneRelayOtaDialog = null }
                }
            }
            else -> {
                builder.setPositiveButton(activity.getString(R.string.ota_mqtt_btn_setup_channel)) { _, _ ->
                    Toast.makeText(activity, activity.getString(R.string.ota_mqtt_setup_hint), Toast.LENGTH_LONG).show()
                }
            }
        }
        val dlg = builder.show()
        toneRelayOtaDialog = dlg
        dlg.setOnDismissListener { if (toneRelayOtaDialog === dlg) toneRelayOtaDialog = null }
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
        val tempSwitchTarget = pendingTempSwitchTarget
        val returnProfile = pendingReturnProfile
        val allowSlowMqtt = pendingAllowSlowMqtt
        pendingTempSwitchTarget = null
        pendingReturnProfile = null
        pendingAllowSlowMqtt = false

        val svc = ClientService.instance
        val initialDirectP2p = prefs.connectionMode == "p2p" && AppUpdater.isP2pOtaReady(prefs)
        val initialRelayOnline = svc != null && ClientService.connected && ClientService.phoneOnline
        if (!initialDirectP2p && !initialRelayOnline && !AppUpdater.isP2pOtaReady(prefs)) {
            Toast.makeText(activity, activity.getString(R.string.upd_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        if (ClientService.activeCallState != "idle") {
            Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_ota), Toast.LENGTH_SHORT).show()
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
            var switchedTemporarily = false
            val msg = try {
                runCatching {
                    val (apkFile, sha256) = prepareApkAndSha(extractedTmp)
                    if (tempSwitchTarget != null && returnProfile != null && svc != null) {
                        stage = "switch"
                        val swStatus = appCtx.getString(R.string.ota_temp_switching_fmt, tempSwitchTarget.displayTitle())
                        AppUpdater.updateOtaUiState(active = true, percent = null, status = swStatus, target = target)
                        AppUpdater.showUpdateNotification(appCtx, notifTitle, swStatus, progress = -1)
                        val switched = svc.switchTemporarilyForOtaAndAwait(tempSwitchTarget, returnProfile)
                        if (!switched) {
                            error(appCtx.getString(R.string.ota_temp_switch_failed_fmt, tempSwitchTarget.displayTitle()))
                        }
                        switchedTemporarily = true
                    }
                    stage = "upload"
                    val useDirectP2p = prefs.connectionMode == "p2p" && AppUpdater.isP2pOtaReady(prefs)
                    val useRelay = !useDirectP2p && svc != null && ClientService.connected && ClientService.phoneOnline
                    AppUpdater.activeTransferLabel = ""
                    val transferCb: (String, Long, Long) -> Unit = { mode, wireBytes, fullBytes ->
                        val wireMb = String.format(java.util.Locale.US, "%.1f", wireBytes / 1_048_576.0)
                        val fullMb = String.format(java.util.Locale.US, "%.1f", fullBytes / 1_048_576.0)
                        AppUpdater.activeTransferLabel = if (wireBytes < fullBytes) "$mode: $wireMb / $fullMb MB" else "$mode: $fullMb MB"
                    }
                    val summary = if (useRelay) {
                        OtaDataChannelSender.pushViaActiveRelay(
                            context = appCtx,
                            svc = svc!!,
                            apkFile = apkFile,
                            sha256 = sha256,
                            workDir = appCtx.cacheDir,
                            allowSlowE2eFallback = allowSlowMqtt,
                            onTransferInfo = transferCb,
                            onProgress = { pct -> serverUploadProgress(appCtx, target, pct) }
                        )
                    } else {
                        AppUpdater.pushServerApk(
                            p2pAddr = prefs.redmiAddr,
                            token = prefs.token,
                            apkFile = apkFile,
                            sha256 = sha256,
                            workDir = appCtx.cacheDir,
                            onTransferInfo = transferCb,
                            onProgress = { pct -> serverUploadProgress(appCtx, target, pct) }
                        )
                    }
                    detailLog = "OTA [${summary.mode}]: ${summary.wireBytes / 1024} KB / ${summary.fullBytes / 1024} KB"
                    ClientService.markServerUpdating()
                    ok = true
                    appCtx.getString(R.string.upd_server_rebooting)
                }.getOrElse { appCtx.getString(R.string.upd_server_err, "[$stage] ${it.message ?: "?"}") }
            } finally {
                runCatching { extractedTmp.delete() }
                AppUpdater.otaInFlight.set(false)
            }
            if (!ok && switchedTemporarily) {
                svc?.triggerOtaReturnIfNeeded(delayMs = 500L)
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
