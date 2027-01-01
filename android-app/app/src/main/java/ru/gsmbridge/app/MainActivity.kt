package ru.gsmbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import ru.gsmbridge.shared.FluidNavBar
import ru.gsmbridge.shared.LicensesDialog
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SetupUi
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var config: BridgeConfig
    private lateinit var fluidNav: FluidNavBar
    private lateinit var viewServerDot: View
    private lateinit var tvHeaderState: TextView
    private lateinit var tvStatusHeadline: TextView
    private lateinit var tvStatusClient: TextView
    private lateinit var tvAudioReady: TextView
    private lateinit var tvActiveMode: TextView
    private lateinit var llTailscaleHint: View
    private lateinit var btnToggleServer: MaterialButton
    private lateinit var tvPairInfo: TextView
    private lateinit var tvModeHint: TextView
    private lateinit var tvDiagInfo: TextView
    private lateinit var tvAudioCompatSummary: TextView
    private lateinit var swHwDlMute: MaterialSwitch
    private lateinit var tvLog: TextView
    private lateinit var etServerUrl: EditText
    private lateinit var etVpsPhoneToken: EditText
    private lateinit var etToken: EditText
    private lateinit var etMqttBroker: EditText
    private lateinit var etTurnUrl: EditText
    private lateinit var etTurnUser: EditText
    private lateinit var etTurnPass: EditText
    private lateinit var etCfWorkerUrl: EditText
    private lateinit var etCfPhoneToken: EditText
    private lateinit var rbP2p: RadioButton
    private lateinit var rbMqtt: RadioButton
    private lateinit var rbCf: RadioButton
    private lateinit var rbVps: RadioButton
    private lateinit var llVpsSettings: View
    private lateinit var llMqttSettings: View
    private lateinit var llCfSettings: View
    private lateinit var tilManualToken: View
    private lateinit var ivAdvancedChevron: ImageView
    private var advancedExpanded = false
    private var updatingChargeLimitUi = false
    private var updatingOemKillerUi = false
    private var updatingHwDlMuteUi = false
    private val audioProbeRunning = AtomicBoolean(false)
    private val logListener: (String) -> Unit = { line -> appendLogSafe(line) }
    private val audioCompatListener: () -> Unit = { runOnUiThread { if (!isFinishing && !isDestroyed) refreshStatus() } }
    private var pairRedeemedListener: (() -> Unit)? = null
    private var lastSyncedMode: String = ""
    private var syncingModeUi = false
    private var lastSyncedServerUrl = ""
    private var lastSyncedVpsPhoneToken = ""
    private var lastSyncedToken = ""
    private var lastSyncedMqttBroker = ""
    private var lastSyncedTurnUrl = ""
    private var lastSyncedTurnUser = ""
    private var lastSyncedTurnPass = ""
    private var lastSyncedCfWorkerUrl = ""
    private var lastSyncedCfPhoneToken = ""
    private var activePairDialog: AlertDialog? = null
    private var activePairTimer: CountDownTimer? = null
    private var activeDialog: AlertDialog? = null

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        config = BridgeConfig(this)
        config.migrateLegacyVpsTokenIfNeeded()
        fluidNav = findViewById(R.id.fluidNavBar)
        viewServerDot = findViewById(R.id.viewServerDot)
        tvHeaderState = findViewById(R.id.tvHeaderState)
        tvStatusHeadline = findViewById(R.id.tvStatusHeadline)
        tvStatusClient = findViewById(R.id.tvStatusClient)
        tvAudioReady = findViewById(R.id.tvAudioReady)
        tvActiveMode = findViewById(R.id.tvActiveMode)
        llTailscaleHint = findViewById(R.id.llTailscaleHint)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        tvPairInfo = findViewById(R.id.tvPairInfo)
        tvModeHint = findViewById(R.id.tvModeHint)
        tvDiagInfo = findViewById(R.id.tvDiagInfo)
        tvAudioCompatSummary = findViewById(R.id.tvAudioCompatSummary)
        swHwDlMute = findViewById(R.id.swHwDlMute)
        tvLog = findViewById(R.id.tvLog)
        etServerUrl = findViewById(R.id.etServerUrl)
        etVpsPhoneToken = findViewById(R.id.etVpsPhoneToken)
        etToken = findViewById(R.id.etToken)
        etMqttBroker = findViewById(R.id.etMqttBroker)
        etTurnUrl = findViewById(R.id.etTurnUrl)
        etTurnUser = findViewById(R.id.etTurnUser)
        etTurnPass = findViewById(R.id.etTurnPass)
        etCfWorkerUrl = findViewById(R.id.etCfWorkerUrl)
        etCfPhoneToken = findViewById(R.id.etCfPhoneToken)
        rbP2p = findViewById(R.id.rbP2p)
        rbMqtt = findViewById(R.id.rbMqtt)
        rbCf = findViewById(R.id.rbCf)
        rbVps = findViewById(R.id.rbVps)
        llVpsSettings = findViewById(R.id.llVpsSettings)
        llMqttSettings = findViewById(R.id.llMqttSettings)
        llCfSettings = findViewById(R.id.llCfSettings)
        tilManualToken = findViewById(R.id.tilManualToken)
        ivAdvancedChevron = findViewById(R.id.ivAdvancedChevron)

        val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        findViewById<TextView>(R.id.tvServerVersion).text = "v$ver"

        setupBottomNav(savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { v, insets ->
            val imeOpen = insets.isVisible(WindowInsetsCompat.Type.ime())
            fluidNav.visibility = if (imeOpen) View.GONE else View.VISIBLE
            ViewCompat.onApplyWindowInsets(v, insets)
        }
        setupDashboardControls()
        setupSettingsControls()
        setupDiagnosticsControls()

        if (savedInstanceState == null && (!config.setupCompleted || SetupActivity.needsSetup(this))) {
            startActivity(Intent(this, SetupActivity::class.java))
        }

        BridgeService.onLog = logListener
        BridgeService.onAudioCompatChanged = audioCompatListener
        syncModeFromService()
        refreshPairInfo()
        refreshStatus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_TAB, fluidNav.selectedTabId)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        findViewById<MaterialSwitch>(R.id.swChargeLimit).let { sw ->
            if (sw.isChecked != config.chargeLimitEnabled) {
                updatingChargeLimitUi = true
                sw.isChecked = config.chargeLimitEnabled
                updatingChargeLimitUi = false
            }
        }
        syncModeFromService()
        refreshPairInfo()
        refreshStatus()
    }

    private fun setupBottomNav(savedInstanceState: Bundle?) {
        val panelServer = findViewById<View>(R.id.panelServer)
        val panelSettings = findViewById<View>(R.id.panelSettings)
        val tabs = listOf(
            FluidNavBar.TabSpec(R.id.nav_server, R.drawable.ic_nav_server, getString(R.string.nav_server)),
            FluidNavBar.TabSpec(R.id.nav_settings, R.drawable.ic_nav_settings, getString(R.string.nav_settings))
        )
        val navStyle = FluidNavBar.Style(
            capsuleBgRes = R.drawable.bg_fluid_capsule,
            pillBgRes = R.drawable.bg_fluid_pill,
            activeFgRes = R.color.on_surface,
            badgeBgRes = R.color.primary,
            badgeFgRes = R.color.on_primary
        )
        val initialTab = savedInstanceState?.getInt(KEY_TAB, R.id.nav_server) ?: R.id.nav_server
        fluidNav.setTabs(tabs, navStyle, initialId = initialTab) { tabId ->
            val onSettings = tabId == R.id.nav_settings
            val showView = if (onSettings) panelSettings else panelServer
            val hideView = if (onSettings) panelServer else panelSettings
            hideView.animate().cancel()
            hideView.visibility = View.GONE
            if (showView.visibility != View.VISIBLE) {
                showView.visibility = View.VISIBLE
                if (!MotionTokens.isReducedMotion(this)) {
                    // Principle #18 Frequency of use: crisp 120ms fade on frequent tab switches.
                    showView.animate().cancel()
                    showView.alpha = 0f
                    showView.animate().alpha(1f).setDuration(120L)
                        .setInterpolator(MotionTokens.EASE_OUT).start()
                } else {
                    showView.alpha = 1f
                }
            }
            if (!onSettings) {
                refreshPairInfo()
                refreshStatus()
            }
        }
        fluidNav.selectTab(initialTab, animate = false, notify = true)
    }

    private fun setupDashboardControls() {
        tvAudioReady.setOnClickListener {
            if (!SetupActivity.hasPrivAppAudioPerms(this)) startActivity(Intent(this, SetupActivity::class.java))
        }
        findViewById<Button>(R.id.btnChangeMode).setOnClickListener {
            fluidNav.selectTab(R.id.nav_settings)
        }
        findViewById<Button>(R.id.btnOpenTailscale).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
                if (launch != null) {
                    runCatching { startActivity(launch) }
                } else {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_tailscale_not_installed), Toast.LENGTH_SHORT).show()
                }
            }
        }
        MotionTokens.attachPressSquash(btnToggleServer, 0.96f)
        btnToggleServer.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (BridgeService.isRunning) {
                confirmIfActiveCall(getString(R.string.active_call_stop_msg), getString(R.string.btn_stop_confirm)) {
                    config.serviceEnabled = false
                    stopService(Intent(this, BridgeService::class.java))
                    refreshStatus()
                }
            } else {
                startOrRestartService()
            }
        }
        val btnShowQr = findViewById<Button>(R.id.btnShowQr)
        MotionTokens.attachPressSquash(btnShowQr, 0.96f)
        btnShowQr.setOnClickListener {
            if (pairPreconditionError() != null) MotionTokens.shakeError(btnShowQr)
            showPairQrDialog()
        }
        val btnCopyPair = findViewById<Button>(R.id.btnCopyPair)
        MotionTokens.attachPressSquash(btnCopyPair, 0.96f)
        btnCopyPair.setOnClickListener {
            val text = when (config.mode) {
                "mqtt" -> "MODE: Tone Relay\nTOKEN: ${config.bearerToken}" +
                    (if (config.mqttBrokerUrl.isNotBlank()) "\nBROKER: ${config.mqttBrokerUrl}" else "") +
                    (if (config.turnUrl.isNotBlank()) {
                        "\nTURN: ${config.turnUrl}" +
                            (if (config.turnUser.isNotBlank()) "\nTURN_USER: ${config.turnUser}" else "") +
                            (if (config.turnPass.isNotBlank()) "\nTURN_PASS: ${config.turnPass}" else "")
                    } else "")
                "vps" -> "MODE: VPS\nURL: ${config.serverBaseUrl}\n(Pair client via one-time QR)"
                "cf" -> "MODE: Cloudflare\nURL: ${config.cfWorkerUrl}\n(Pair client via one-time QR)"
                else -> {
                    val ip = BridgeConfig.detectTailscaleIp()
                    if (ip == null) {
                        MotionTokens.shakeError(btnCopyPair)
                        Toast.makeText(this, getString(R.string.toast_tailscale_missing), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    "IP: $ip:${config.p2pPort}\nTOKEN: ${config.bearerToken}"
                }
            }
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            copyToClipboard("Tone Server Pair", text)
            Toast.makeText(this, getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupSettingsControls() {
        etServerUrl.setText(config.serverBaseUrl)
        etVpsPhoneToken.setText(config.vpsPhoneToken)
        etToken.setText(config.bearerToken)
        etMqttBroker.setText(config.mqttBrokerUrl)
        etTurnUrl.setText(config.turnUrl)
        etTurnUser.setText(config.turnUser)
        etTurnPass.setText(config.turnPass)
        etCfWorkerUrl.setText(config.cfWorkerUrl)
        etCfPhoneToken.setText(config.cfPhoneToken)
        recordSyncedFormFields()
        lastSyncedMode = config.mode
        checkModeRadio(config.mode)
        updateModeVisibility()

        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, _ ->
            if (syncingModeUi) return@setOnCheckedChangeListener
            updateModeVisibility()
        }

        findViewById<View>(R.id.llAdvancedHeader).setOnClickListener {
            advancedExpanded = !advancedExpanded
            updateTokenVisibility()
        }

        val tvMqttAdv = findViewById<TextView>(R.id.tvServerMqttAdvToggle)
        val llMqttAdv = findViewById<View>(R.id.llServerMqttAdv)
        var mqttAdvExpanded = false
        tvMqttAdv.setOnClickListener {
            MotionTokens.beginExpandTransition(llMqttAdv.parent?.parent as? android.view.ViewGroup ?: llMqttAdv.parent as? android.view.ViewGroup)
            mqttAdvExpanded = !mqttAdvExpanded
            llMqttAdv.visibility = if (mqttAdvExpanded) View.VISIBLE else View.GONE
            tvMqttAdv.text = getString(if (mqttAdvExpanded) R.string.mqtt_advanced_expanded else R.string.mqtt_advanced_collapsed)
        }

        findViewById<MaterialButton>(R.id.btnCfGenToken).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                val sec = BridgeConfig.generateToken()
                etCfPhoneToken.setText(sec)
                copyToClipboard("Tone CF PHONE_TOKEN", sec)
                Toast.makeText(this@MainActivity, getString(R.string.toast_cf_token_copied), Toast.LENGTH_LONG).show()
            }
        }

        findViewById<MaterialButton>(R.id.btnCfDeploy).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://dash.cloudflare.com/?to=/:account/workers-and-pages")))
                }.onFailure {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_browser_unavailable), Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<Button>(R.id.btnCfHelp).setOnClickListener {
            showTrackedDialog(
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.cf_help_title))
                    .setMessage(getString(R.string.cf_help_msg))
                    .setPositiveButton(getString(R.string.btn_ok), null)
                    .create()
            )
        }

        findViewById<Button>(R.id.btnSaveApply).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                saveFormFields()
                refreshPairInfo()
                if (BridgeService.isRunning) {
                    confirmIfActiveCall(getString(R.string.active_call_msg), getString(R.string.btn_restart)) {
                        startOrRestartService()
                        fluidNav.selectTab(R.id.nav_server)
                    }
                } else {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_settings_saved), Toast.LENGTH_SHORT).show()
                    fluidNav.selectTab(R.id.nav_server)
                }
            }
        }

        findViewById<Button>(R.id.btnOpenSetup).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                startActivity(Intent(this@MainActivity, SetupActivity::class.java))
            }
        }

        findViewById<MaterialSwitch>(R.id.swChargeLimit).apply {
            isChecked = config.chargeLimitEnabled
            setOnCheckedChangeListener { _, checked ->
                if (updatingChargeLimitUi) return@setOnCheckedChangeListener
                config.chargeLimitEnabled = checked
                tvLog.append("Charge limit 60-80%: ${if (checked) "enabled (applies on next cycle)" else "disabled"}\n")
                val svc = BridgeService.instance
                if (svc != null) {
                    svc.setChargeLimitEnabled(checked)
                } else {
                    if (checked) {
                        BridgeService.resetChargeLimitSupport()
                    } else {
                        Thread {
                            val (ok, detail) = RootHelper.restoreAllChargingNodes()
                            if (ok) {
                                config.chargeLimitPausedState = false
                                config.chargeLimitModeState = ""
                                config.lastChargeTargetState = null
                                BridgeService.lastChargeLimitPaused = false
                                BridgeService.lastChargeLimitMode = ""
                                appendLogSafe("Charging enabled: $detail")
                            } else {
                                appendLogSafe("Charging restore failed: $detail")
                            }
                        }.start()
                    }
                }
            }
        }

        val oemInfo = ServerStabilityHelper.detectOemKiller()
        findViewById<MaterialSwitch>(R.id.swOemKiller).apply {
            if (oemInfo != null) {
                visibility = View.VISIBLE
                text = getString(R.string.sw_oem_killer_named, oemInfo.displayName)
                isChecked = config.oemKillerDisabled
                setOnCheckedChangeListener { _, checked ->
                    if (updatingOemKillerUi) return@setOnCheckedChangeListener
                    config.oemKillerDisabled = checked
                    val svc = BridgeService.instance
                    if (svc != null) {
                        svc.setOemKillerDisabled(checked)
                    } else {
                        Thread {
                            val (ok, msg) = ServerStabilityHelper.setOemKillerDisabled(checked)
                            if (!ok) config.oemKillerDisabled = !checked
                            appendLogSafe("OEM killer (${if (checked) "off" else "on"}): ok=$ok ($msg)")
                        }.start()
                    }
                }
            } else {
                visibility = View.GONE
            }
        }

        findViewById<Button>(R.id.btnSyncNow).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (!BridgeService.isRunning) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_start_first), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, BridgeService::class.java).setAction(BridgeService.ACTION_SYNC_NOW))
            }
        }

        val tgTheme = findViewById<MaterialButtonToggleGroup>(R.id.tgTheme)
        tgTheme.check(
            when (config.themeMode) {
                "dark" -> R.id.btnThemeDark
                "light" -> R.id.btnThemeLight
                else -> R.id.btnThemeAuto
            }
        )
        tgTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnThemeDark -> "dark"
                R.id.btnThemeLight -> "light"
                else -> "auto"
            }
            if (mode != config.themeMode) {
                config.themeMode = mode
                ServerApp.applyTheme(mode)
            }
        }

        val spLang = findViewById<Spinner>(R.id.spServerLanguage)
        val langLabels = listOf(getString(R.string.lang_system), getString(R.string.lang_ru), getString(R.string.lang_en))
        spLang.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, langLabels)
        spLang.setSelection(SetupUi.LANGUAGE_CODES.indexOf(config.language).coerceAtLeast(0))
        spLang.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var init = false
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!init) { init = true; return }
                val tag = SetupUi.LANGUAGE_CODES[pos]
                if (tag != config.language) {
                    config.language = tag
                    SetupUi.applyLanguage(tag)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnLicenses).setOnClickListener {
            val isRu = resources.configuration.locales[0]?.language.equals("ru", ignoreCase = true)
            activeDialog?.dismiss()
            val dlg = LicensesDialog.show(
                this,
                LicensesDialog.ThemeColors(
                    surfaceHigh = ContextCompat.getColor(this, R.color.surface_high),
                    outline = ContextCompat.getColor(this, R.color.outline),
                    onSurface = ContextCompat.getColor(this, R.color.on_surface),
                    onSurfaceMuted = ContextCompat.getColor(this, R.color.on_surface_muted),
                    primary = ContextCompat.getColor(this, R.color.primary)
                ),
                isRu
            )
            activeDialog = dlg
            dlg.setOnDismissListener { if (activeDialog === dlg) activeDialog = null }
        }
    }

    private fun setupDiagnosticsControls() {
        val diagContent = findViewById<View>(R.id.llDiagnosticsContent)
        val diagChevron = findViewById<ImageView>(R.id.ivDiagChevron)
        findViewById<View>(R.id.llDiagnosticsHeader).setOnClickListener {
            val expanding = diagContent.visibility != View.VISIBLE
            animateExpandSection(diagContent, diagChevron, expanding)
            if (expanding) refreshStatus()
        }

        findViewById<Button>(R.id.btnProbeAudioCompat).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (!audioProbeRunning.compareAndSet(false, true)) return@setOnClickListener
                if (BridgeService.isRunning) {
                    BridgeService.triggerAudioCompatProbe(applyRecommended = false)
                    audioProbeRunning.set(false)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_audio_compat_probing), Toast.LENGTH_SHORT).show()
                } else {
                    val appCtx = applicationContext
                    Thread {
                        try {
                            val caps = AudioCompatProber.probeCapabilities(appCtx, safeToOpenAudioRecord = BridgeInCallService.currentCall == null)
                            config.serverAudioCapabilities = caps
                            if (!config.hasExplicitServerAudioProfile) {
                                config.serverAudioProfile = ru.gsmbridge.shared.AudioCompatEngine.recommendInitialServerProfile(caps)
                            }
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    refreshStatus()
                                    Toast.makeText(this@MainActivity, getString(R.string.toast_audio_compat_probed), Toast.LENGTH_SHORT).show()
                                }
                            }
                        } finally {
                            audioProbeRunning.set(false)
                        }
                    }.start()
                }
            }
        }
        findViewById<Button>(R.id.btnResetAudioCompat).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (BridgeService.isRunning) {
                    BridgeService.triggerAudioCompatReset()
                    Toast.makeText(this@MainActivity, getString(R.string.toast_audio_compat_reset), Toast.LENGTH_SHORT).show()
                } else {
                    val caps = config.serverAudioCapabilities
                    config.serverAudioProfile = if (caps != null) {
                        ru.gsmbridge.shared.AudioCompatEngine.recommendInitialServerProfile(caps)
                    } else {
                        ru.gsmbridge.shared.ServerAudioProfile()
                    }
                    refreshStatus()
                    Toast.makeText(this@MainActivity, getString(R.string.toast_audio_compat_reset), Toast.LENGTH_SHORT).show()
                }
            }
        }
        swHwDlMute.apply {
            isChecked = config.hwDlMuteEnabled
            setOnCheckedChangeListener { _, checked ->
                if (updatingHwDlMuteUi) return@setOnCheckedChangeListener
                val nextSilence = if (checked) {
                    ru.gsmbridge.shared.AudioCompatConstants.SILENCE_MTK_HAL
                } else {
                    ru.gsmbridge.shared.AudioCompatConstants.SILENCE_AOSP_ONLY
                }
                config.serverAudioProfile = config.serverAudioProfile.copy(silenceMode = nextSilence, autoAdapted = false)
                if (!checked) {
                    BridgeInCallService.resetHalMutes(this@MainActivity)
                    tvLog.append("HAL DL/UL_Mute disabled (reset to 0)\n")
                } else {
                    if (BridgeInCallService.currentCall != null && config.routingMode != "phone_and_pc") {
                        BridgeInCallService.instance?.reapplySilentAudioIfActive()
                    }
                    tvLog.append("HAL DL/UL_Mute enabled\n")
                }
                refreshStatus()
            }
        }
        findViewById<Button>(R.id.btnCopyLog).setOnClickListener {
            copyToClipboard("Tone Server Log", tvLog.text.toString())
            Toast.makeText(this, getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            tvLog.text = ""
        }
    }

    private fun startOrRestartService() {
        config.serviceEnabled = true
        val intent = Intent(this, BridgeService::class.java)
        if (BridgeService.isRunning) {
            intent.action = BridgeService.ACTION_RELOAD_TRANSPORT
        }
        ContextCompat.startForegroundService(this, intent)
        syncModeFromService()
        refreshPairInfo()
        refreshStatus()
    }

    private fun showTrackedDialog(dlg: AlertDialog) {
        activeDialog?.dismiss()
        activeDialog = dlg
        dlg.setOnDismissListener { if (activeDialog === dlg) activeDialog = null }
        dlg.show()
    }

    private fun confirmIfActiveCall(message: String, positiveLabel: String, onConfirm: () -> Unit) {
        if (BridgeInCallService.currentCall != null) {
            showTrackedDialog(
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.active_call_title))
                    .setMessage(message)
                    .setPositiveButton(positiveLabel) { _, _ -> onConfirm() }
                    .setNegativeButton(getString(R.string.btn_cancel), null)
                    .create()
            )
        } else {
            onConfirm()
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        SharedHelpers.copySensitiveToClipboard(this, label, text)
    }

    private fun selectedMode(): String = when {
        rbVps.isChecked -> "vps"
        rbMqtt.isChecked -> "mqtt"
        rbCf.isChecked -> "cf"
        else -> "p2p"
    }

    private fun modeLabel(mode: String): String = when (mode) {
        "cf" -> getString(R.string.mode_cf)
        "mqtt" -> getString(R.string.mode_mqtt)
        "vps" -> getString(R.string.mode_vps)
        else -> getString(R.string.mode_p2p)
    }

    private fun checkModeRadio(mode: String) {
        syncingModeUi = true
        when (mode) {
            "vps" -> rbVps.isChecked = true
            "mqtt" -> rbMqtt.isChecked = true
            "cf" -> rbCf.isChecked = true
            else -> rbP2p.isChecked = true
        }
        syncingModeUi = false
    }

    private fun syncFieldIfUnmodified(field: EditText, lastSynced: String, currentValue: String): String {
        val uiText = field.text.toString()
        if (uiText == lastSynced) {
            if (currentValue != uiText) field.setText(currentValue)
            return currentValue
        }
        return lastSynced
    }

    private fun recordSyncedFormFields() {
        lastSyncedServerUrl = etServerUrl.text.toString()
        lastSyncedVpsPhoneToken = etVpsPhoneToken.text.toString()
        lastSyncedToken = etToken.text.toString()
        lastSyncedMqttBroker = etMqttBroker.text.toString()
        lastSyncedTurnUrl = etTurnUrl.text.toString()
        lastSyncedTurnUser = etTurnUser.text.toString()
        lastSyncedTurnPass = etTurnPass.text.toString()
        lastSyncedCfWorkerUrl = etCfWorkerUrl.text.toString()
        lastSyncedCfPhoneToken = etCfPhoneToken.text.toString()
    }

    private fun syncFormFieldsFromConfig() {
        lastSyncedServerUrl = syncFieldIfUnmodified(etServerUrl, lastSyncedServerUrl, config.serverBaseUrl)
        lastSyncedVpsPhoneToken = syncFieldIfUnmodified(etVpsPhoneToken, lastSyncedVpsPhoneToken, config.vpsPhoneToken)
        lastSyncedToken = syncFieldIfUnmodified(etToken, lastSyncedToken, config.bearerToken)
        lastSyncedMqttBroker = syncFieldIfUnmodified(etMqttBroker, lastSyncedMqttBroker, config.mqttBrokerUrl)
        lastSyncedTurnUrl = syncFieldIfUnmodified(etTurnUrl, lastSyncedTurnUrl, config.turnUrl)
        lastSyncedTurnUser = syncFieldIfUnmodified(etTurnUser, lastSyncedTurnUser, config.turnUser)
        lastSyncedTurnPass = syncFieldIfUnmodified(etTurnPass, lastSyncedTurnPass, config.turnPass)
        lastSyncedCfWorkerUrl = syncFieldIfUnmodified(etCfWorkerUrl, lastSyncedCfWorkerUrl, config.cfWorkerUrl)
        lastSyncedCfPhoneToken = syncFieldIfUnmodified(etCfPhoneToken, lastSyncedCfPhoneToken, config.cfPhoneToken)
    }

    private fun syncModeFromService() {
        val current = config.mode
        val synced = resolveSyncedUiMode(selectedMode(), lastSyncedMode, current)
        if (synced != null) {
            lastSyncedMode = synced
            checkModeRadio(synced)
            updateModeVisibility()
        } else if (selectedMode() == current) {
            lastSyncedMode = current
        }
        syncFormFieldsFromConfig()
    }

    private fun saveFormFields() {
        val mode = selectedMode()
        config.mode = mode
        lastSyncedMode = mode
        config.serverBaseUrl = etServerUrl.text.toString()
        config.vpsPhoneToken = etVpsPhoneToken.text.toString()
        val tok = etToken.text.toString().trim()
        if (tok.isNotEmpty() && tok != config.bearerToken) {
            config.rotateBearerToken(tok)
        }
        config.mqttBrokerUrl = etMqttBroker.text.toString()
        config.turnUrl = etTurnUrl.text.toString()
        config.turnUser = etTurnUser.text.toString()
        config.turnPass = etTurnPass.text.toString()
        config.cfWorkerUrl = etCfWorkerUrl.text.toString()
        config.cfPhoneToken = etCfPhoneToken.text.toString()
        config.syncLegacyFieldsIntoProfiles()
        recordSyncedFormFields()
    }

    private fun updateModeVisibility() {
        val m = selectedMode()
        llVpsSettings.visibility = if (m == "vps") View.VISIBLE else View.GONE
        llMqttSettings.visibility = if (m == "mqtt") View.VISIBLE else View.GONE
        llCfSettings.visibility = if (m == "cf") View.VISIBLE else View.GONE
        tvModeHint.text = when (m) {
            "cf" -> getString(R.string.mode_hint_cf)
            "mqtt" -> getString(R.string.mode_hint_mqtt)
            "vps" -> getString(R.string.mode_hint_vps)
            else -> getString(R.string.mode_hint_p2p)
        }
        updateTokenVisibility()
    }

    private fun updateTokenVisibility() {
        animateExpandSection(tilManualToken, ivAdvancedChevron, advancedExpanded)
    }

    private fun animateExpandSection(content: View, chevron: ImageView, show: Boolean) {
        val sceneRoot = (content.parent?.parent as? android.view.ViewGroup)
            ?: (content.parent as? android.view.ViewGroup)
        MotionTokens.beginExpandTransition(sceneRoot)
        MotionTokens.animateChevron(chevron, show)
        content.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun pairPreconditionError(): String? {
        val svc = BridgeService.instance
        if (svc == null || !BridgeService.isRunning || BridgeService.activeMode != config.mode) {
            return getString(R.string.pair_err_not_running)
        }
        if (config.mode == "p2p" && BridgeConfig.detectTailscaleIp() == null) {
            return getString(R.string.toast_tailscale_missing)
        }
        if (config.mode == "mqtt" && config.mqttBrokerUrl != BridgeService.activeMqttBrokerUrl) {
            return getString(R.string.pair_err_broker_changed)
        }
        if (config.mode == "cf") {
            if (config.cfWorkerUrl != BridgeService.activeCfWorkerUrl || config.cfPhoneToken != BridgeService.activeCfPhoneToken) {
                return getString(R.string.pair_err_cf_changed)
            }
            if (!BridgeService.wssConnected || BridgeService.activeRelayClientToken.isBlank()) {
                return getString(R.string.pair_err_cf_offline)
            }
        }
        if (config.mode == "vps") {
            if (config.serverBaseUrl != BridgeService.activeVpsUrl || config.vpsPhoneToken != BridgeService.activeVpsPhoneToken) {
                return getString(R.string.pair_err_vps_changed)
            }
            if (!BridgeService.wssConnected || BridgeService.activeRelayClientToken.isBlank()) {
                return getString(R.string.pair_err_vps_offline)
            }
        }
        if (config.bearerToken != BridgeService.activeBearerToken) {
            return getString(R.string.pair_err_key_changed)
        }
        return null
    }

    private fun showPairQrDialog() {
        pairPreconditionError()?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }
        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, (8 * d).toInt())
        }
        val ivQr = ImageView(this).apply {
            val sz = (260 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        }
        val tvTimer = TextView(this).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
            setPadding(0, (10 * d).toInt(), 0, 0)
        }
        val tvNote = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
            setPadding(0, (6 * d).toInt(), 0, 0)
        }
        box.addView(ivQr); box.addView(tvTimer); box.addView(tvNote)

        activePairTimer?.cancel()
        activePairTimer = null
        activePairDialog?.dismiss()
        activePairDialog = null

        var dlgRef: AlertDialog? = null
        val refreshQr: () -> Boolean = {
            val activeSvc = BridgeService.instance
            val err = pairPreconditionError()
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                dlgRef?.dismiss()
                false
            } else {
                val ip = if (config.mode == "p2p") BridgeConfig.detectTailscaleIp() else null
                activePairTimer?.cancel()
                val p2pAddr = if (ip != null) "$ip:${config.p2pPort}" else ""
                val pairKey = activeSvc!!.startPairSession(config.mode).first
                val (json, _) = PairQr.buildJson(
                    mode = config.mode,
                    p2pAddr = p2pAddr,
                    vpsUrl = config.serverBaseUrl,
                    pairKey = pairKey,
                    mqttBroker = config.mqttBrokerUrl,
                    cfWorkerUrl = config.cfWorkerUrl
                )
                ivQr.setImageBitmap(PairQr.renderQrBitmap(json, 560))
                tvNote.text = when (config.mode) {
                    "mqtt" -> getString(R.string.pair_note_mqtt)
                    "cf" -> getString(R.string.pair_note_cf)
                    "vps" -> getString(R.string.pair_note_vps)
                    else -> getString(R.string.pair_note_p2p, p2pAddr)
                }
                activePairTimer = object : CountDownTimer(PairQr.QR_TTL_MS, 1000L) {
                    override fun onTick(ms: Long) {
                        if (isFinishing || isDestroyed) return
                        val s = (ms / 1000L).toInt()
                        tvTimer.text = getString(R.string.pair_timer_left, s / 60, s % 60)
                        tvTimer.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                    }
                    override fun onFinish() {
                        if (isFinishing || isDestroyed) return
                        tvTimer.text = getString(R.string.pair_timer_expired)
                        tvTimer.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.danger_text))
                    }
                }.start()
                true
            }
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.pair_dialog_title))
            .setView(box)
            .setPositiveButton(getString(R.string.btn_close), null)
            .setNeutralButton(getString(R.string.btn_refresh_qr), null)
            .setNegativeButton(getString(R.string.btn_rotate_key), null)
            .create()
        dlgRef = dlg
        if (!refreshQr()) return
        activePairDialog = dlg
        val redeemedCb: () -> Unit = {
            runOnUiThread {
                activePairTimer?.cancel()
                if (!isFinishing && !isDestroyed && dlg.isShowing) {
                    tvTimer.text = getString(R.string.pair_redeemed)
                    tvTimer.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                }
            }
        }
        pairRedeemedListener = redeemedCb
        BridgeService.onPairRedeemed = redeemedCb
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { refreshQr() }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                confirmIfActiveCall(getString(R.string.active_call_msg), getString(R.string.btn_rotate_key)) {
                    val newToken = BridgeConfig.generateToken()
                    config.rotateBearerToken(newToken)
                    etToken.setText(newToken)
                    lastSyncedToken = newToken
                    refreshPairInfo()
                    if (BridgeService.isRunning) startOrRestartService()
                    Toast.makeText(this, getString(R.string.toast_key_rotated), Toast.LENGTH_SHORT).show()
                    dlg.dismiss()
                }
            }
        }
        dlg.setOnDismissListener {
            activePairTimer?.cancel()
            activePairTimer = null
            if (activePairDialog === dlg) activePairDialog = null
            if (BridgeService.onPairRedeemed === redeemedCb) BridgeService.onPairRedeemed = null
            if (pairRedeemedListener === redeemedCb) pairRedeemedListener = null
        }
        dlg.show()
    }

    private fun refreshPairInfo() {
        val maskedKey = config.bearerToken.takeLast(6)
        tvPairInfo.text = when (config.mode) {
            "mqtt" -> getString(R.string.pair_info_mqtt, config.mqttBrokerUrl.ifBlank { "EMQX + HiveMQ" }, maskedKey)
            "cf" -> getString(R.string.pair_info_cf, config.cfWorkerUrl.ifBlank { getString(R.string.not_set) }, maskedKey)
            "vps" -> getString(R.string.pair_info_vps, config.serverBaseUrl.ifBlank { getString(R.string.not_set) }, maskedKey)
            else -> {
                val ip = BridgeConfig.detectTailscaleIp() ?: getString(R.string.ip_not_found)
                getString(R.string.pair_info_p2p, ip, config.p2pPort, maskedKey)
            }
        }
        findViewById<Button>(R.id.btnCopyPair).text = when (config.mode) {
            "mqtt" -> getString(R.string.btn_copy_mqtt)
            "cf" -> getString(R.string.btn_copy_cf)
            "vps" -> getString(R.string.btn_copy_vps)
            else -> getString(R.string.btn_copy_p2p)
        }
        llTailscaleHint.visibility = if (config.mode == "p2p" && BridgeConfig.detectTailscaleIp() == null) View.VISIBLE else View.GONE
    }

    private fun refreshStatus() {
        syncModeFromService()
        val running = BridgeService.isRunning
        val clientOn = BridgeService.pcOnline
        val dsm = DualSimManager(this)
        val sims = dsm.getActiveSubscriptions().size
        val simSummary = dsm.formatActiveSummary()
        val capOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAPTURE_AUDIO_OUTPUT) == PackageManager.PERMISSION_GRANTED
        val routeOk = ContextCompat.checkSelfPermission(this, "android.permission.MODIFY_AUDIO_ROUTING") == PackageManager.PERMISSION_GRANTED
        val audioOk = capOk && routeOk

        val dotColor = when {
            !running -> R.color.danger
            clientOn -> R.color.success
            else -> R.color.warning
        }
        viewServerDot.backgroundTintList = ContextCompat.getColorStateList(this, dotColor)
        tvHeaderState.text = getString(
            when {
                !running -> R.string.state_stopped
                clientOn -> R.string.state_connected
                else -> R.string.state_waiting
            }
        )
        tvStatusHeadline.text = getString(if (running) R.string.headline_running else R.string.headline_stopped)
        val baseStatus = getString(
            if (clientOn) R.string.status_client_sims_on else R.string.status_client_sims_off,
            sims
        )
        tvStatusClient.text = if (simSummary.isNotBlank()) "$baseStatus\n$simSummary" else baseStatus
        tvAudioReady.text = getString(if (audioOk) R.string.audio_ready else R.string.audio_missing_perms)
        tvAudioReady.backgroundTintList = ContextCompat.getColorStateList(this, if (audioOk) R.color.primary_container else R.color.danger_bg)
        tvAudioReady.setTextColor(ContextCompat.getColor(this, if (audioOk) R.color.on_primary_container else R.color.danger_text))
        tvActiveMode.text = getString(R.string.mode_row_fmt, modeLabel(config.mode))

        val tvBackup = findViewById<TextView>(R.id.tvServerBackupStatus)
        val enabledProfiles = config.getTransportProfiles().filter { it.enabled && it.isValidForServer() }
        val backups = enabledProfiles.filter { it.type != config.mode }
        if (backups.isNotEmpty()) {
            val labels = backups.joinToString(", ") { b ->
                if (b.type == "mqtt") {
                    val ok = BridgeService.lastMqttProbeOk
                    val ms = BridgeService.lastMqttProbeMs
                    val badge = when {
                        ok == true && ms > 0L -> " (${ms} ms)"
                        ok == false -> " (${getString(R.string.server_backup_err)})"
                        else -> " (${getString(R.string.server_backup_wait)})"
                    }
                    "${b.displayTitle()}$badge"
                } else b.displayTitle()
            }
            tvBackup.text = getString(R.string.server_backup_fmt, labels)
            tvBackup.visibility = View.VISIBLE
        } else {
            tvBackup.visibility = View.GONE
        }

        val swCharge = findViewById<MaterialSwitch>(R.id.swChargeLimit)
        if (swCharge.isChecked != config.chargeLimitEnabled) {
            updatingChargeLimitUi = true
            swCharge.isChecked = config.chargeLimitEnabled
            updatingChargeLimitUi = false
        }
        val swOem = findViewById<MaterialSwitch>(R.id.swOemKiller)
        if (swOem.visibility == View.VISIBLE && swOem.isChecked != config.oemKillerDisabled) {
            updatingOemKillerUi = true
            swOem.isChecked = config.oemKillerDisabled
            updatingOemKillerUi = false
        }
        val chargeProf = config.chargeControlProfile.normalized()
        val baseCharge = getString(R.string.sw_charge_limit_fmt, chargeProf.upperLimitPct)
        val paused = BridgeService.lastChargeLimitPaused ?: config.chargeLimitPausedState
        val modeStr = BridgeService.lastChargeLimitMode.ifBlank { config.chargeLimitModeState }
        val statusText = when {
            !config.chargeLimitEnabled -> null
            paused == true && modeStr == "discharge" -> getString(R.string.charge_status_discharge, chargeProf.lowerLimitPct)
            paused == true && modeStr == "idle" -> getString(R.string.charge_status_idle)
            else -> getString(R.string.charge_status_charging, chargeProf.upperLimitPct)
        }
        if (statusText != null) {
            val full = "$baseCharge | $statusText"
            val span = android.text.SpannableString(full)
            val muted = ContextCompat.getColor(this, R.color.on_surface_muted)
            span.setSpan(android.text.style.ForegroundColorSpan(muted), baseCharge.length, full.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            span.setSpan(android.text.style.RelativeSizeSpan(0.86f), baseCharge.length, full.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            swCharge.text = span
        } else {
            swCharge.text = baseCharge
        }

        if (running) {
            btnToggleServer.text = getString(R.string.btn_stop)
            btnToggleServer.backgroundTintList = ContextCompat.getColorStateList(this, R.color.danger_bg)
            btnToggleServer.setTextColor(ContextCompat.getColor(this, R.color.danger_text))
        } else {
            btnToggleServer.text = getString(R.string.btn_start)
            btnToggleServer.backgroundTintList = ContextCompat.getColorStateList(this, R.color.primary)
            btnToggleServer.setTextColor(ContextCompat.getColor(this, R.color.on_primary))
        }

        val rom = SharedHelpers.detectRomFamily()
        val hal = if (SharedHelpers.isMediaTekHal()) "MTK HAL" else "AOSP Audio"
        val no = getString(R.string.status_no)
        tvDiagInfo.text = getString(
            R.string.diag_info_fmt,
            rom,
            hal,
            if (capOk) "OK" else no,
            if (routeOk) "OK" else no
        )
        val audioProfile = config.serverAudioProfile
        val audioCaps = config.serverAudioCapabilities
        val lastReport = config.lastCallAudioReport
        val capLine = if (audioCaps != null) {
            val ratesText = if (audioCaps.telephonyTxRates.isNotEmpty()) {
                audioCaps.telephonyTxRates.joinToString("/") { "${it / 1000}k" }
            } else "auto"
            val chText = when {
                audioCaps.telephonyTxStereo && audioCaps.telephonyTxMono -> "stereo/mono"
                audioCaps.telephonyTxStereo -> "stereo"
                else -> "mono"
            }
            "SoC: ${audioCaps.socFamily.uppercase()} · TELEPHONY_TX: ${if (audioCaps.hasTelephonyTxDevice) "OK ($ratesText, $chText)" else no}"
        } else {
            getString(R.string.audio_compat_not_probed)
        }
        val issueSuffix = if (lastReport != null && lastReport.detectedIssues.isNotEmpty()) {
            "\n⚠ ${lastReport.detectedIssues.joinToString(", ")}"
        } else ""
        tvAudioCompatSummary.text = "$capLine\n${audioProfile.shortSummary()}$issueSuffix"
        if (swHwDlMute.isChecked != config.hwDlMuteEnabled) {
            updatingHwDlMuteUi = true
            swHwDlMute.isChecked = config.hwDlMuteEnabled
            updatingHwDlMuteUi = false
        }
        llTailscaleHint.visibility = if (config.mode == "p2p" && BridgeConfig.detectTailscaleIp() == null) View.VISIBLE else View.GONE
    }

    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val debouncedRefreshStatus = Runnable {
        if (!isFinishing && !isDestroyed) refreshStatus()
    }

    private fun scheduleStatusRefresh() {
        statusHandler.removeCallbacks(debouncedRefreshStatus)
        statusHandler.postDelayed(debouncedRefreshStatus, 300L)
    }

    private fun appendLogSafe(line: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            tvLog.append(line + "\n")
            if (tvLog.length() > 12_000) tvLog.text = tvLog.text.takeLast(8_000)
            scheduleStatusRefresh()
        }
    }

    override fun onDestroy() {
        statusHandler.removeCallbacks(debouncedRefreshStatus)
        activePairTimer?.cancel()
        activePairTimer = null
        activePairDialog?.dismiss()
        activePairDialog = null
        activeDialog?.dismiss()
        activeDialog = null
        if (pairRedeemedListener != null && BridgeService.onPairRedeemed === pairRedeemedListener) {
            BridgeService.onPairRedeemed = null
        }
        pairRedeemedListener = null
        if (BridgeService.onLog === logListener) {
            BridgeService.onLog = null
        }
        if (BridgeService.onAudioCompatChanged === audioCompatListener) {
            BridgeService.onAudioCompatChanged = null
        }
        super.onDestroy()
    }

    companion object {
        private const val KEY_TAB = "selected_tab"

        /** Returns the new mode to apply to Settings radio buttons when background failover changes transport, or null to preserve unsaved manual edits. */
        internal fun resolveSyncedUiMode(
            uiSelectedMode: String,
            lastSyncedServiceMode: String,
            currentServiceMode: String
        ): String? {
            if (currentServiceMode.isBlank() || currentServiceMode == lastSyncedServiceMode) return null
            if (uiSelectedMode != lastSyncedServiceMode) return null
            return currentServiceMode
        }
    }
}
