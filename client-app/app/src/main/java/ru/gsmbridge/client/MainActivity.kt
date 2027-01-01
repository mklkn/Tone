package ru.gsmbridge.client

import android.Manifest
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.TooltipCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONObject
import ru.gsmbridge.shared.FluidNavBar
import ru.gsmbridge.shared.LicensesDialog
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SetupUi
import ru.gsmbridge.shared.TransportProfile
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var db: ClientDb
    private lateinit var prefs: ClientPrefs
    private lateinit var fluidNav: FluidNavBar
    private lateinit var swEnabled: MaterialSwitch
    private lateinit var smsAdapter: SimpleRowAdapter
    private lateinit var contactsAdapter: SimpleRowAdapter
    private lateinit var historyAdapter: HistoryAdapter
    private var dialpadOpen = false
    private var imeVisible = false
    private var selectionTab: Int? = null
    private val selectedKeys = LinkedHashSet<String>()
    private var pendingAuthCancelSignal: CancellationSignal? = null

    private lateinit var dialSimSlot: IntBox
    private var smsSimSlot = 0
    private var smsSearchQuery = ""
    private var historyFilterSim: Int? = null
    private var historyMissedOnly = false
    private var historySearchQuery = ""
    private var dialMatchNumber: String? = null
    private var lastDefaultSimUiKey = ""
    private var lastDialSimUiKey = ""
    private var lastSmsTabsUiKey = ""
    private var lastHistoryFiltersKey = ""
    private var updatingDefaultSimUi = false
    private var updatingChargeLimitUi = false
    private var updatingOemKillerUi = false
    private var updatingClientEnabledUi = false
    private var updatingCallAlertUi = false
    private var activeDialog: Dialog? = null
    private var activeHealthCheckSheet: HealthCheckSheet? = null
    private var activeAudioCompatSheet: AudioCompatSheet? = null
    private var activeChargeCompatSheet: ChargeCompatSheet? = null
    private var logListener: ((String) -> Unit)? = null
    private val logLines = ArrayDeque<String>()
    private var logDirtyWhileSelecting = false
    private var logDirtyWhileHidden = false
    private var showingServerLogs = false
    private var lastServerLogsContent = ""
    private val routingModes = listOf("pc_only_silent", "phone_and_pc", "reject_if_pc_offline")
    private val routingLabels by lazy {
        listOf(
            getString(R.string.routing_pc_only),
            getString(R.string.routing_both),
            getString(R.string.routing_reject_offline)
        )
    }
    private val dbExec = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val historySearchDebounce = Runnable { refreshHistory() }
    private val smsSearchDebounce = Runnable { refreshSmsThreads() }
    private val contactSearchDebounce = Runnable {
        refreshContacts(findViewById<EditText>(R.id.etContactSearch).text.toString())
    }
    private val dialpadBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            setDialpadOpen(false)
        }
    }
    private val selectionBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSelectionMode()
        }
    }
    private val callBannerTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || ClientService.activeCallState == "idle") return
            refreshActiveCallBanner()
            mainHandler.postDelayed(this, 1000)
        }
    }
    private lateinit var updateController: ClientUpdateController
    private lateinit var profilesController: ProfilesSheetController
    private var pendingCreateDocCallback: ((Uri?) -> Unit)? = null
    private var pendingOpenDocCallback: ((Uri?) -> Unit)? = null
    private val createProfileDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val cb = pendingCreateDocCallback
        pendingCreateDocCallback = null
        cb?.invoke(uri)
    }
    private val openProfileDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = pendingOpenDocCallback
        pendingOpenDocCallback = null
        cb?.invoke(uri)
    }
    private val pickBridgeApk = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) updateController.uploadBridgeApk(uri)
        else updateController.clearPendingOtaSwitch()
    }
    private var reloadConnUi: (() -> Unit)? = null
    private var syncConnModeFromService: (() -> Unit)? = null
    private var refreshSettingsForProfileSwitch: (() -> Unit)? = null
    private var connController: ConnectionChannelsController? = null
    private var leftToBackground = false
    private val scanQrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        applyScannedQr(raw)
    }
    private val requestCameraPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchQrScanner()
        else Toast.makeText(this, getString(R.string.toast_camera_perm), Toast.LENGTH_SHORT).show()
    }
    private val serviceEventListener: (String) -> Unit = { ev ->
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (ev) {
                "profile" -> {
                    refreshActiveProfileRow()
                }
                "connection", "telemetry", "profiles" -> {
                    refreshHeader()
                    refreshActiveProfileRow()
                    refreshSimButtons()
                    refreshServerChargeLimitSwitch()
                    syncConnModeFromService?.invoke()
                    updateController.refreshUpdateVersions()
                    activeHealthCheckSheet?.updateLive()
                    activeChargeCompatSheet?.updateLive()
                }
                "turn_usage" -> connController?.refresh(forceFullRebind = false)
                "update_available" -> updateController.refreshUpdateVersions()
                "ota_progress" -> updateController.syncOtaProgress()
                "ota_done" -> updateController.onOtaDone()
                "switch_notice" -> {
                    ClientService.consumeSwitchNotice()?.let { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        syncConnModeFromService?.invoke()
                    }
                }
                "server_action" -> {
                    ClientService.consumeServerActionNotice()?.let { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                "profile_provisioned" -> {
                    ClientService.consumeProvisionResult()?.let { handleProvisionResult(it) }
                }
                "diag_sms" -> {
                    ClientService.consumeDiagSmsStatus()?.let { activeHealthCheckSheet?.onSmsReport(it) }
                }
                "audio_compat" -> {
                    activeAudioCompatSheet?.updateLive()
                    refreshAudioCompatAlertBanner()
                }
                "charge_compat" -> {
                    activeChargeCompatSheet?.updateLive()
                    refreshServerChargeLimitSwitch()
                }
                "server_logs" -> {
                    ClientService.consumeServerLogs()?.let { txt ->
                        lastServerLogsContent = txt.ifBlank { getString(R.string.logs_server_empty) }
                        if (showingServerLogs) {
                            val lv = findViewById<TextView>(R.id.tvClientLog)
                            if (!lv.hasSelection()) lv.text = lastServerLogsContent
                        }
                    }
                }
                "ussd" -> showPendingUssdPopup()
                "sms" -> { refreshSmsThreads(); updateSmsNavBadge() }
                "contacts" -> refreshContacts(findViewById<EditText>(R.id.etContactSearch).text.toString())
                "calls", "call" -> { refreshHistory(); refreshActiveCallBanner() }
            }
        }
    }

    private class IntBox(var v: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClientProfileManager.ensureInitialized(this, getString(R.string.profile_default_base_name))
        setContentView(R.layout.activity_main)
        db = ClientDb.getInstance(this)
        prefs = ClientPrefs(this)
        updateController = ClientUpdateController(this, prefs)
        profilesController = ProfilesSheetController(
            activity = this,
            onProfileChanged = ::applyProfileSwitchOutcome,
            onShowDialog = { trackDialog(it) },
            launchCreateDocument = { suggestedFilename, onUri ->
                pendingCreateDocCallback = onUri
                createProfileDocLauncher.launch(suggestedFilename)
            },
            launchOpenDocument = { onUri ->
                pendingOpenDocCallback = onUri
                openProfileDocLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
            }
        )
        dialSimSlot = IntBox(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots))
        smsSimSlot = dialSimSlot.v

        if (savedInstanceState == null && (!prefs.setupCompleted || SetupActivity.needsSetup(this))) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        setupBottomNav()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val nowIme = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (nowIme != imeVisible) {
                imeVisible = nowIme
                updateNavBarVisibility()
            }
            ViewCompat.onApplyWindowInsets(v, insets)
        }
        setupDialer()
        setupSms()
        setupContacts()
        setupHistory()
        setupSelectionBars()
        setupSettings()

        swEnabled = findViewById(R.id.swClientEnabled)
        swEnabled.isChecked = prefs.clientEnabled
        swEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (updatingClientEnabledUi) return@setOnCheckedChangeListener
            prefs.clientEnabled = isChecked
            if (isChecked) {
                if (!prefs.isConfigured()) {
                    fluidNav.selectTab(R.id.nav_settings)
                    Toast.makeText(this, getString(R.string.toast_configure_connection_first), Toast.LENGTH_SHORT).show()
                } else {
                    if (prefs.connectionMode == "p2p") toggleTailscale(true)
                    ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java).setAction("RECONNECT"))
                }
            } else {
                if (prefs.connectionMode == "p2p") toggleTailscale(false)
                stopService(Intent(this, ClientService::class.java))
                ClientService.connected = false
                ClientService.phoneOnline = false
            }
            refreshHeader()
        }

        findViewById<ImageButton>(R.id.btnHeaderSync).setOnClickListener { v ->
            ClientService.instance?.requestSync()
            if (!MotionTokens.isReducedMotion(this)) {
                v.animate().cancel()
                v.rotation = 0f
                v.animate().rotation(360f).setDuration(MotionTokens.DUR_FLUID_NAV)
                    .setInterpolator(MotionTokens.EASE_OUT).start()
            }
            Toast.makeText(this, getString(R.string.toast_syncing), Toast.LENGTH_SHORT).show()
        }
        onBackPressedDispatcher.addCallback(this, dialpadBackCallback)
        onBackPressedDispatcher.addCallback(this, selectionBackCallback)
        findViewById<View>(R.id.llActiveCallBanner).setOnClickListener {
            startActivity(ClientService.openCallIntent(this))
        }

        val logView = findViewById<TextView>(R.id.tvClientLog)
        val listener: (String) -> Unit = { line ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                logLines.addLast(line)
                while (logLines.size > 250) logLines.removeFirst()
                if (showingServerLogs) return@runOnUiThread
                if (!logView.isShown) {
                    logDirtyWhileHidden = true
                    return@runOnUiThread
                }
                if (logView.hasSelection()) {
                    logDirtyWhileSelecting = true
                } else {
                    logView.text = logLines.joinToString("\n")
                    logDirtyWhileSelecting = false
                    logDirtyWhileHidden = false
                }
            }
        }
        logView.setOnClickListener {
            if (!showingServerLogs && (logDirtyWhileSelecting || logDirtyWhileHidden) && !logView.hasSelection()) {
                logView.text = logLines.joinToString("\n")
                logDirtyWhileSelecting = false
                logDirtyWhileHidden = false
            }
        }
        logListener = listener
        ClientService.onLog = listener
        ClientService.addEventListener(serviceEventListener)

        val savedTab = savedInstanceState?.getInt("selected_tab", View.NO_ID) ?: View.NO_ID
        val openTabExtra = intent.getStringExtra("open_tab")
        if (prefs.isConfigured()) {
            if (prefs.clientEnabled && ClientService.instance == null) {
                ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java))
            }
            val initialTab = if (savedTab != View.NO_ID) {
                savedTab
            } else when (openTabExtra) {
                "settings" -> R.id.nav_settings
                else -> R.id.nav_call
            }
            fluidNav.selectTab(initialTab, animate = false, notify = true)
        } else {
            val initialTab = if (savedTab != View.NO_ID) savedTab else R.id.nav_settings
            fluidNav.selectTab(initialTab, animate = false, notify = true)
        }

        findViewById<TextView>(R.id.tvHeaderStatus).fontFeatureSettings = "tnum"
        findViewById<TextView>(R.id.tvHeaderTelemetry).fontFeatureSettings = "tnum"
        findViewById<TextView>(R.id.tvSelCount).fontFeatureSettings = "tnum"
        findViewById<TextView>(R.id.tvServerUptimeSvc).fontFeatureSettings = "tnum"
        findViewById<TextView>(R.id.tvServerUptimePhone).fontFeatureSettings = "tnum"
        findViewById<TextView>(R.id.tvChargeLimitSub).fontFeatureSettings = "tnum"
        findViewById<EditText>(R.id.etDialNumber).fontFeatureSettings = "tnum"
        findViewById<MaterialButton>(R.id.btnHistorySyncEmpty).setOnClickListener {
            ClientService.instance?.requestSync()
            Toast.makeText(this, getString(R.string.toast_syncing), Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnContactsSyncEmpty).setOnClickListener {
            ClientService.instance?.requestSync()
            Toast.makeText(this, getString(R.string.toast_syncing), Toast.LENGTH_SHORT).show()
        }

        refreshHeader()
        refreshSimButtons()
        refreshSmsThreads()
        updateSmsNavBadge()
        refreshContacts("")
        refreshHistory()
        updateController.refreshUpdateVersions()
        updateController.maybeAutoCheckUpdates()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::fluidNav.isInitialized) {
            outState.putInt("selected_tab", fluidNav.selectedTabId)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.getStringExtra("open_tab")) {
            "history" -> {
                fluidNav.selectTab(R.id.nav_call)
                setDialpadOpen(false)
                refreshHistory()
            }
            "settings" -> fluidNav.selectTab(R.id.nav_settings)
        }
    }

    override fun onStart() {
        super.onStart()
        if (leftToBackground) {
            leftToBackground = false
            updateController.onAppReopened()
        }
    }

    override fun onStop() {
        super.onStop()
        leftToBackground = true
    }

    override fun onResume() {
        super.onResume()
        refreshSmsThreads()
        updateSmsNavBadge()
        refreshHistory()
        refreshActiveCallBanner()
        refreshActiveProfileRow()
        refreshServerChargeLimitSwitch()
        syncConnModeFromService?.invoke()
        updateController.refreshUpdateVersions()
        updateController.syncOtaProgress()
        drainPendingNotices()
        window.decorView.post { showPendingUssdPopup() }
    }

    private fun trackDialog(dialog: Dialog?, onDismiss: (() -> Unit)? = null) {
        if (dialog == null) return
        if (activeDialog !== dialog) activeDialog?.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            onDismiss?.invoke()
        }
    }

    private fun handleProvisionResult(res: JSONObject) {
        val pType = res.optString("type").trim().lowercase()
        val ok = res.optBoolean("ok", false)
        val detail = res.optString("detail").trim()
        val label = TransportProfile(id = pType, type = pType).displayTitle()
        val msg = if (ok) {
            getString(R.string.provision_ok_fmt, label, detail)
        } else {
            getString(R.string.provision_err_fmt, label, detail.ifBlank { "error" })
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        reloadConnUi?.invoke()
    }

    private fun drainPendingNotices() {
        ClientService.consumeSwitchNotice()?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            reloadConnUi?.invoke()
        }
        ClientService.consumeServerActionNotice()?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
        ClientService.consumeProvisionResult()?.let { handleProvisionResult(it) }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(callBannerTick)
        super.onPause()
    }

    private fun refreshActiveCallBanner() {
        val banner = findViewById<View>(R.id.llActiveCallBanner)
        val snap = ClientService.callSnapshot
        mainHandler.removeCallbacks(callBannerTick)
        if (snap.state == "idle") {
            banner.visibility = View.GONE
            return
        }
        val caller = snap.callerName(this)
        val stateLabel = ClientService.formatCallState(this, snap.effectiveState(), snap.effectiveConnectedBaseMs())
        findViewById<TextView>(R.id.tvActiveCallBanner).text = getString(R.string.active_call_banner_fmt, caller, stateLabel)
        banner.visibility = View.VISIBLE
        mainHandler.postDelayed(callBannerTick, 1000)
    }

    private fun setupBottomNav() {
        fluidNav = findViewById(R.id.fluidNavBar)
        val panels = mapOf(
            R.id.nav_call to findViewById<View>(R.id.panelCall),
            R.id.nav_sms to findViewById<View>(R.id.panelSms),
            R.id.nav_contacts to findViewById<View>(R.id.panelContacts),
            R.id.nav_settings to findViewById<View>(R.id.panelSettings)
        )
        val tabs = listOf(
            FluidNavBar.TabSpec(R.id.nav_call, R.drawable.ic_nav_phone, getString(R.string.nav_calls)),
            FluidNavBar.TabSpec(R.id.nav_sms, R.drawable.ic_nav_sms, getString(R.string.nav_sms)),
            FluidNavBar.TabSpec(R.id.nav_contacts, R.drawable.ic_nav_contacts, getString(R.string.nav_contacts)),
            FluidNavBar.TabSpec(R.id.nav_settings, R.drawable.ic_nav_settings, getString(R.string.nav_settings))
        )
        val navStyle = FluidNavBar.Style(
            capsuleBgRes = R.drawable.bg_fluid_capsule,
            pillBgRes = R.drawable.bg_fluid_pill,
            activeFgRes = R.color.on_surface,
            badgeBgRes = R.color.primary,
            badgeFgRes = R.color.on_primary
        )
        fluidNav.setTabs(tabs, navStyle, initialId = R.id.nav_call) { tabId ->
            if (selectionTab != null) exitSelectionMode()
            val reduced = MotionTokens.isReducedMotion(this)
            panels.forEach { (id, v) ->
                if (id == tabId) {
                    if (v.visibility != View.VISIBLE) {
                        v.visibility = View.VISIBLE
                        if (!reduced) {
                            // Principle #18 Frequency of use: crisp 120ms fade for frequent tab switching.
                            v.animate().cancel()
                            v.alpha = 0f
                            v.animate().alpha(1f).setDuration(120L).setInterpolator(MotionTokens.EASE_OUT).start()
                        } else {
                            v.alpha = 1f
                        }
                    }
                } else {
                    v.animate().cancel()
                    v.visibility = View.GONE
                }
            }
            if (tabId != R.id.nav_call && dialpadOpen) setDialpadOpen(false, animate = false)
            if (tabId == R.id.nav_call) refreshHistory()
            if (tabId == R.id.nav_sms) refreshSmsThreads()
            if (tabId == R.id.nav_settings) {
                ClientService.instance?.probeAllChannelsAsync(force = false)
                val lv = findViewById<TextView>(R.id.tvClientLog)
                if (!showingServerLogs && lv.visibility == View.VISIBLE && (logDirtyWhileHidden || logDirtyWhileSelecting) && !lv.hasSelection()) {
                    lv.text = logLines.joinToString("\n")
                    logDirtyWhileHidden = false
                    logDirtyWhileSelecting = false
                }
            }
        }
    }

    private fun updateNavBarVisibility(updateDialpadFab: Boolean = true) {
        val inSelection = selectionTab != null
        val hideNav = imeVisible || dialpadOpen || inSelection
        fluidNav.visibility = if (hideNav) View.GONE else View.VISIBLE
        findViewById<View>(R.id.selectionBottomBar).visibility =
            if (inSelection && !imeVisible) View.VISIBLE else View.GONE
        if (updateDialpadFab) {
            findViewById<View>(R.id.fabDialpad).visibility =
                if (imeVisible || dialpadOpen || inSelection) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.fabNewSms).visibility =
            if (imeVisible || inSelection) View.GONE else View.VISIBLE
        findViewById<View>(R.id.fabAddContact).visibility =
            if (imeVisible || inSelection) View.GONE else View.VISIBLE
    }

    private fun setDialpadOpen(open: Boolean, animate: Boolean = true) {
        if (dialpadOpen == open) return
        dialpadOpen = open
        dialpadBackCallback.isEnabled = open
        updateNavBarVisibility(updateDialpadFab = false)
        val sheet = findViewById<View>(R.id.llDialpadSheet)
        val backdrop = findViewById<View>(R.id.dialpadBackdrop)
        val fab = findViewById<View>(R.id.fabDialpad)
        val reduced = !animate || MotionTokens.isReducedMotion(this)

        sheet.animate().cancel()
        backdrop.animate().cancel()
        fab.animate().cancel()

        if (open) {
            val imm = getSystemService(InputMethodManager::class.java)
            val focusView = currentFocus ?: findViewById<View>(R.id.etDialNumber)
            imm?.hideSoftInputFromWindow(focusView.windowToken, 0)
            focusView.clearFocus()
            backdrop.visibility = View.VISIBLE
            sheet.visibility = View.VISIBLE
            if (reduced) {
                backdrop.alpha = 1f
                sheet.alpha = 1f
                sheet.translationY = 0f
                fab.visibility = View.GONE
            } else {
                backdrop.alpha = 0f
                backdrop.animate().alpha(1f).setDuration(MotionTokens.DUR_BASE)
                    .setInterpolator(MotionTokens.EASE_OUT).start()
                if (fab.visibility == View.VISIBLE) {
                    fab.animate().scaleX(0.75f).scaleY(0.75f).alpha(0f)
                        .setDuration(MotionTokens.DUR_FAST).setInterpolator(MotionTokens.EASE_IN)
                        .withEndAction { if (dialpadOpen) fab.visibility = View.GONE }.start()
                }
                sheet.alpha = 1f
                val startSlide = {
                    val h = sheet.height.takeIf { it > 0 }?.toFloat() ?: (380f * resources.displayMetrics.density)
                    sheet.translationY = h
                    sheet.animate().translationY(0f).setDuration(MotionTokens.DUR_SLOW)
                        .setInterpolator(MotionTokens.EASE_OUT).start()
                }
                if (sheet.height > 0) startSlide() else sheet.post { if (dialpadOpen) startSlide() }
            }
        } else {
            val showFab = !imeVisible && selectionTab == null
            if (reduced) {
                backdrop.visibility = View.GONE
                sheet.visibility = View.GONE
                sheet.translationY = 0f
                fab.visibility = if (showFab) View.VISIBLE else View.GONE
                fab.alpha = 1f
                fab.scaleX = 1f
                fab.scaleY = 1f
            } else {
                backdrop.animate().alpha(0f).setDuration(MotionTokens.DUR_BASE)
                    .setInterpolator(MotionTokens.EASE_IN)
                    .withEndAction { if (!dialpadOpen) backdrop.visibility = View.GONE }.start()
                val h = sheet.height.takeIf { it > 0 }?.toFloat() ?: (380f * resources.displayMetrics.density)
                sheet.animate().translationY(h).setDuration(MotionTokens.DUR_BASE)
                    .setInterpolator(MotionTokens.EASE_IN)
                    .withEndAction { if (!dialpadOpen) sheet.visibility = View.GONE }.start()
                if (showFab) {
                    fab.visibility = View.VISIBLE
                    fab.scaleX = 0.8f
                    fab.scaleY = 0.8f
                    fab.alpha = 0f
                    fab.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(MotionTokens.DUR_BASE).setInterpolator(MotionTokens.EASE_OUT).start()
                } else {
                    fab.visibility = View.GONE
                    fab.alpha = 1f
                    fab.scaleX = 1f
                    fab.scaleY = 1f
                }
            }
        }
    }

    private fun setupDialer() {
        val et = findViewById<EditText>(R.id.etDialNumber)
        et.showSoftInputOnFocus = false
        val keys = mapOf(
            R.id.key1 to "1", R.id.key2 to "2", R.id.key3 to "3",
            R.id.key4 to "4", R.id.key5 to "5", R.id.key6 to "6",
            R.id.key7 to "7", R.id.key8 to "8", R.id.key9 to "9",
            R.id.keyStar to "*", R.id.key0 to "0", R.id.keyHash to "#"
        )
        keys.forEach { (id, digit) ->
            val btn = findViewById<MaterialButton>(id)
            MotionTokens.attachPressSquash(btn, 0.93f)
            btn.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                et.append(digit)
            }
            if (digit == "0") {
                btn.setOnLongClickListener {
                    et.append("+")
                    true
                }
            }
        }
        findViewById<ImageButton>(R.id.btnDialBackspace).apply {
            MotionTokens.attachPressSquash(this, 0.90f)
            setOnClickListener {
                val s = et.text.toString()
                if (s.isNotEmpty()) et.setText(s.dropLast(1)).also { et.setSelection(et.text.length) }
            }
            setOnLongClickListener { et.setText(""); true }
        }
        val btnDial = findViewById<MaterialButton>(R.id.btnDial)
        val tvDialMatch = findViewById<TextView>(R.id.tvDialMatch)
        tvDialMatch.setOnClickListener {
            val matched = dialMatchNumber ?: return@setOnClickListener
            et.setText(matched)
            et.setSelection(matched.length)
            tvDialMatch.visibility = View.GONE
        }
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val raw = s?.toString().orEmpty()
                val isUssd = ClientLogic.isUssdCode(raw)
                btnDial.text = getString(if (isUssd) R.string.btn_send_ussd else R.string.btn_call)
                val digits = raw.filter { it.isDigit() }
                if (isUssd || digits.length < 2) {
                    dialMatchNumber = null
                    tvDialMatch.visibility = View.GONE
                    return
                }
                runDb {
                    val hit = db.searchContacts(digits, limit = 1).firstOrNull()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (et.text.toString() != raw) return@runOnUiThread
                        if (hit != null) {
                            val name = hit.optString("display_name")
                            val phone = hit.optString("phone_display").ifBlank { hit.optString("phone_norm") }
                            dialMatchNumber = phone
                            tvDialMatch.text = "$name · $phone"
                            tvDialMatch.visibility = View.VISIBLE
                        } else {
                            dialMatchNumber = null
                            tvDialMatch.visibility = View.GONE
                        }
                    }
                }
            }
        })
        MotionTokens.attachPressSquash(btnDial, 0.96f)
        btnDial.setOnClickListener {
            val num = ClientLogic.normalizeDialNumber(et.text.toString())
            if (num.isEmpty()) {
                MotionTokens.shakeError(et)
                return@setOnClickListener
            }
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance == null) {
                MotionTokens.shakeError(btnDial)
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (ClientLogic.isUssdCode(num)) {
                if (ClientService.instance?.sendUssd(num, dialSimSlot.v) == true) {
                    Toast.makeText(this, getString(R.string.ussd_sent, num), Toast.LENGTH_SHORT).show()
                    et.setText("")
                    setDialpadOpen(false)
                } else {
                    MotionTokens.shakeError(btnDial)
                    Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            } else if (ClientService.isToneRelayCallBlocked(prefs)) {
                MotionTokens.shakeError(btnDial)
                Toast.makeText(this, getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
            } else if (ClientService.instance?.dial(num, dialSimSlot.v) == true) {
                setDialpadOpen(false)
            } else {
                MotionTokens.shakeError(btnDial)
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            }
        }

        val fabDialpad = findViewById<FloatingActionButton>(R.id.fabDialpad)
        MotionTokens.attachPressSquash(fabDialpad, 0.92f)
        fabDialpad.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setDialpadOpen(true)
        }
        findViewById<View>(R.id.dialpadBackdrop).setOnClickListener { setDialpadOpen(false) }
        findViewById<View>(R.id.viewDialpadHandle).setOnClickListener { setDialpadOpen(false) }
    }

    private fun smsSelectionKey(item: JSONObject): String {
        val slot = item.optInt("sim_slot", smsSimSlot)
        val addr = item.optString("address").ifBlank { item.optString("thread_key") }
        return "$slot:$addr"
    }

    private fun contactSelectionKey(item: JSONObject): String =
        item.optString("contact_id").ifBlank {
            "${item.optString("display_name")}|${item.optString("phone_display")}"
        }

    private fun parseSmsSelectionKeys(keys: Collection<String>): List<Pair<Int, String>> =
        keys.mapNotNull { k ->
            val idx = k.indexOf(':')
            if (idx <= 0 || idx >= k.length - 1) return@mapNotNull null
            val slot = k.substring(0, idx).toIntOrNull() ?: return@mapNotNull null
            slot to k.substring(idx + 1)
        }

    private fun setupSms() {
        smsAdapter = SimpleRowAdapter(
            context = this,
            keyExtractor = {
                val slot = it.optInt("sim_slot", smsSimSlot)
                val tk = it.optString("thread_key").ifBlank { ClientLogic.notificationKey(it.optString("address")) }
                "$slot:$tk"
            },
            selectionKeyExtractor = ::smsSelectionKey,
            onToggleSelection = ::toggleSelectionKey
        ) { row, item ->
            val itemSlot = item.optInt("sim_slot", smsSimSlot)
            val addr = item.optString("address")
            val name = ClientLogic.optCleanString(item, "contact_name") ?: addr
            val unread = item.optInt("unread_count", 0)
            val isUnread = unread > 0
            row.title.text = name
            row.title.setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
            row.sub.text = item.optString("last_body")
            row.sub.setTypeface(null, Typeface.NORMAL)
            row.sub.setTextColor(ContextCompat.getColor(this, if (isUnread) R.color.on_surface else R.color.on_surface_muted))
            row.meta.visibility = View.VISIBLE
            row.meta.text = ClientLogic.formatSmsThreadTime(
                tsMs = item.optLong("last_ts"),
                nowMs = System.currentTimeMillis(),
                yesterdayLabel = getString(R.string.date_yesterday),
                locale = resources.configuration.locales[0]
            )
            row.meta.setTextColor(ContextCompat.getColor(this, if (isUnread) R.color.primary else R.color.on_surface_muted))
            row.meta.setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
            row.metaSub.visibility = View.GONE
            row.unreadBadge.visibility = if (isUnread) View.VISIBLE else View.GONE
            if (isUnread) row.unreadBadge.text = if (unread > 99) "99+" else unread.toString()
            row.avatar.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#"
            row.root.setOnClickListener { openSmsThread(itemSlot, addr) }
            row.root.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                enterSelectionMode(1, smsSelectionKey(item))
                true
            }
        }
        findViewById<RecyclerView>(R.id.rvSmsThreads).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = smsAdapter
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        val fabSms = findViewById<FloatingActionButton>(R.id.fabNewSms)
        MotionTokens.attachPressSquash(fabSms, 0.92f)
        fabSms.setOnClickListener { showNewSmsDialog() }
        val etSmsSearch = findViewById<EditText>(R.id.etSmsSearch)
        attachSearchClear(etSmsSearch, findViewById(R.id.btnClearSmsSearch))
        etSmsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                smsSearchQuery = s?.toString()?.trim().orEmpty()
                mainHandler.removeCallbacks(smsSearchDebounce)
                mainHandler.postDelayed(smsSearchDebounce, 120L)
            }
        })
    }

    private fun attachSearchClear(et: EditText, btnClear: ImageButton) {
        btnClear.visibility = if (et.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        btnClear.setOnClickListener {
            et.setText("")
            et.requestFocus()
        }
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                btnClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
        })
    }

    private fun setupContacts() {
        contactsAdapter = SimpleRowAdapter(
            context = this,
            keyExtractor = { "${it.optString("contact_id")}:${it.optString("phone_norm")}" },
            selectionKeyExtractor = ::contactSelectionKey,
            onToggleSelection = ::toggleSelectionKey
        ) { row, item ->
            val name = item.optString("display_name")
            val num = item.optString("phone_display")
            row.title.text = name
            row.sub.text = num
            row.meta.text = ""
            row.meta.visibility = View.GONE
            row.metaSub.visibility = View.GONE
            row.avatar.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
            row.actionBtn.visibility = View.VISIBLE
            row.actionBtn.setOnClickListener { openSmsThread(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots), num) }
            row.root.setOnClickListener {
                findViewById<EditText>(R.id.etDialNumber).setText(num)
                fluidNav.selectTab(R.id.nav_call)
                setDialpadOpen(true)
            }
            row.root.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                enterSelectionMode(2, contactSelectionKey(item))
                true
            }
        }
        findViewById<RecyclerView>(R.id.rvContacts).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = contactsAdapter
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        val fabContact = findViewById<FloatingActionButton>(R.id.fabAddContact)
        MotionTokens.attachPressSquash(fabContact, 0.92f)
        fabContact.setOnClickListener { showAddContactDialog() }
        val etContactSearch = findViewById<EditText>(R.id.etContactSearch)
        attachSearchClear(etContactSearch, findViewById(R.id.btnClearContactSearch))
        etContactSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                mainHandler.removeCallbacks(contactSearchDebounce)
                mainHandler.postDelayed(contactSearchDebounce, 120L)
            }
        })
    }

    private fun setupHistory() {
        historyAdapter = HistoryAdapter(
            context = this,
            onTap = { item ->
                val remote = item.optString("remote_number")
                val slot = item.optInt("sim_slot", 0)
                findViewById<EditText>(R.id.etDialNumber).setText(remote)
                dialSimSlot.v = ClientLogic.resolveSelectedSim(slot, prefs.activeSimSlots)
                refreshSimButtons()
                setDialpadOpen(true)
            },
            onLongPress = { item ->
                window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                enterSelectionMode(0, item.optString("call_id"))
            },
            onToggleSelection = ::toggleSelectionKey
        )
        findViewById<RecyclerView>(R.id.rvHistory).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = historyAdapter
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        val etHistorySearch = findViewById<EditText>(R.id.etHistorySearch)
        attachSearchClear(etHistorySearch, findViewById(R.id.btnClearHistorySearch))
        etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                historySearchQuery = s?.toString()?.trim().orEmpty()
                mainHandler.removeCallbacks(historySearchDebounce)
                mainHandler.postDelayed(historySearchDebounce, 120L)
            }
        })
    }

    private fun setupSelectionBars() {
        findViewById<ImageButton>(R.id.btnSelClose).setOnClickListener { exitSelectionMode() }
        findViewById<MaterialButton>(R.id.btnSelAll).setOnClickListener {
            val allKeys = currentSelectionAdapterKeys()
            if (allKeys.isNotEmpty() && allKeys.all { it in selectedKeys }) {
                exitSelectionMode()
            } else {
                selectedKeys.addAll(allKeys)
                updateSelectionUi()
            }
        }
        findViewById<MaterialButton>(R.id.btnSelMore).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener { handleSelectionMoreAction() }
        }
        findViewById<MaterialButton>(R.id.btnSelSecondary).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener { handleSelectionSecondaryAction() }
        }
        findViewById<MaterialButton>(R.id.btnSelDelete).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener { confirmSelectionDelete() }
        }
    }

    private fun enterSelectionMode(tab: Int, initialKey: String) {
        if (initialKey.isBlank()) return
        if (dialpadOpen) setDialpadOpen(false, animate = false)
        if (imeVisible) {
            currentFocus?.let { f ->
                getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(f.windowToken, 0)
                f.clearFocus()
            }
        }
        selectionTab = tab
        selectedKeys.clear()
        selectedKeys.add(initialKey)
        updateSelectionUi()
    }

    private fun toggleSelectionKey(key: String) {
        if (selectionTab == null || key.isBlank()) return
        if (!selectedKeys.remove(key)) selectedKeys.add(key)
        if (selectedKeys.isEmpty()) exitSelectionMode() else updateSelectionUi()
    }

    private fun exitSelectionMode() {
        if (selectionTab == null && selectedKeys.isEmpty()) return
        selectionTab = null
        selectedKeys.clear()
        selectionBackCallback.isEnabled = false
        historyAdapter.setSelectionState(false, emptySet())
        smsAdapter.setSelectionState(false, emptySet())
        contactsAdapter.setSelectionState(false, emptySet())
        findViewById<View>(R.id.llNormalHeader).visibility = View.VISIBLE
        findViewById<View>(R.id.selectionTopBar).visibility = View.GONE
        updateNavBarVisibility()
    }

    private fun currentSelectionAdapterKeys(): List<String> = when (selectionTab) {
        0 -> historyAdapter.allSelectableKeys()
        1 -> smsAdapter.allSelectableKeys()
        2 -> contactsAdapter.allSelectableKeys()
        else -> emptyList()
    }

    private fun updateSelectionUi() {
        val tab = selectionTab ?: return
        historyAdapter.setSelectionState(tab == 0, if (tab == 0) selectedKeys else emptySet())
        smsAdapter.setSelectionState(tab == 1, if (tab == 1) selectedKeys else emptySet())
        contactsAdapter.setSelectionState(tab == 2, if (tab == 2) selectedKeys else emptySet())
        findViewById<View>(R.id.llNormalHeader).visibility = View.GONE
        findViewById<View>(R.id.selectionTopBar).visibility = View.VISIBLE
        findViewById<TextView>(R.id.tvSelCount).text = getString(R.string.sel_count_fmt, selectedKeys.size)
        val allKeys = currentSelectionAdapterKeys()
        val allSelected = allKeys.isNotEmpty() && allKeys.all { it in selectedKeys }
        findViewById<MaterialButton>(R.id.btnSelAll).setText(if (allSelected) R.string.sel_none else R.string.sel_all)
        val bottomBar = findViewById<ViewGroup>(R.id.selectionBottomBar)
        val btnMore = findViewById<MaterialButton>(R.id.btnSelMore)
        val btnSec = findViewById<MaterialButton>(R.id.btnSelSecondary)
        val showMore = selectedKeys.size == 1
        if ((btnMore.visibility == View.VISIBLE) != showMore) {
            btnMore.visibility = if (showMore) View.VISIBLE else View.GONE
            (btnSec.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.marginStart = if (showMore) (8 * resources.displayMetrics.density).toInt() else 0
                btnSec.layoutParams = lp
            }
        }
        if (tab == 1) {
            btnSec.setText(R.string.sel_action_read)
            btnSec.setIconResource(R.drawable.ic_done_all)
        } else {
            btnSec.setText(R.string.sel_action_copy)
            btnSec.setIconResource(R.drawable.ic_copy)
        }
        selectionBackCallback.isEnabled = true
        updateNavBarVisibility()
    }

    private fun reconcileSelectionAfterListUpdate(tab: Int) {
        if (selectionTab != tab) return
        val valid = currentSelectionAdapterKeys().toHashSet()
        selectedKeys.retainAll(valid)
        if (selectedKeys.isEmpty()) exitSelectionMode() else updateSelectionUi()
    }

    private fun markSmsThreadsRead(pairs: List<Pair<Int, String>>) {
        if (pairs.isEmpty()) return
        val svc = ClientService.instance
        if (svc != null) {
            svc.markSmsThreadsReadBatch(pairs)
        } else {
            runDb {
                db.markSmsThreadsReadBatch(pairs)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        refreshSmsThreads()
                        updateSmsNavBadge()
                    }
                }
            }
        }
        Toast.makeText(this, getString(R.string.sel_toast_marked_read, pairs.size), Toast.LENGTH_SHORT).show()
    }

    private fun deleteSmsThreads(pairs: List<Pair<Int, String>>) {
        if (pairs.isEmpty()) return
        val svc = ClientService.instance
        if (svc != null) {
            svc.deleteSmsThreadsBatch(pairs)
        } else {
            runDb {
                db.deleteSmsThreadsBatch(pairs)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        refreshSmsThreads()
                        updateSmsNavBadge()
                    }
                }
            }
        }
        Toast.makeText(this, getString(R.string.sel_toast_deleted, pairs.size), Toast.LENGTH_SHORT).show()
    }

    private fun handleSelectionMoreAction() {
        val tab = selectionTab ?: return
        if (selectedKeys.size != 1) return
        when (tab) {
            0 -> historyAdapter.selectedItems(selectedKeys).firstOrNull()?.let { showHistoryActions(it) }
            1 -> smsAdapter.selectedItems(selectedKeys).firstOrNull()?.let { showSmsThreadActions(it) }
            2 -> contactsAdapter.selectedItems(selectedKeys).firstOrNull()?.let { showContactActions(it) }
        }
    }

    private fun handleSelectionSecondaryAction() {
        val tab = selectionTab ?: return
        val keys = selectedKeys.toList()
        if (keys.isEmpty()) return
        when (tab) {
            1 -> {
                markSmsThreadsRead(parseSmsSelectionKeys(keys))
                exitSelectionMode()
            }
            0 -> {
                val numbers = historyAdapter.selectedItems(selectedKeys)
                    .map { it.optString("remote_number").trim() }
                    .filter { it.isNotEmpty() }
                if (numbers.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Phone", numbers.joinToString("\n")))
                    Toast.makeText(this, getString(R.string.sel_toast_copied, numbers.size), Toast.LENGTH_SHORT).show()
                }
                exitSelectionMode()
            }
            2 -> {
                val lines = contactsAdapter.selectedItems(selectedKeys).mapNotNull { item ->
                    val name = item.optString("display_name").trim()
                    val phone = item.optString("phone_display").trim()
                    when {
                        name.isNotEmpty() && phone.isNotEmpty() -> "$name — $phone"
                        name.isNotEmpty() -> name
                        phone.isNotEmpty() -> phone
                        else -> null
                    }
                }
                if (lines.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Contacts", lines.joinToString("\n")))
                    Toast.makeText(this, getString(R.string.sel_toast_copied, lines.size), Toast.LENGTH_SHORT).show()
                }
                exitSelectionMode()
            }
        }
    }

    private fun confirmSelectionDelete() {
        val tab = selectionTab ?: return
        val keys = selectedKeys.toList()
        if (keys.isEmpty()) return
        val (titleRes, msgRes) = when (tab) {
            1 -> R.string.sel_delete_sms_title to R.string.sel_delete_sms_msg
            2 -> R.string.sel_delete_contacts_title to R.string.sel_delete_contacts_msg
            else -> R.string.sel_delete_calls_title to R.string.sel_delete_calls_msg
        }
        trackDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(titleRes, keys.size))
                .setMessage(getString(msgRes))
                .setPositiveButton(R.string.btn_delete) { _, _ -> executeSelectionDelete(tab, keys) }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        )
    }

    private fun executeSelectionDelete(tab: Int, keys: List<String>) {
        when (tab) {
            1 -> deleteSmsThreads(parseSmsSelectionKeys(keys))
            0 -> {
                val ids = keys.filter { it.isNotBlank() }
                if (ids.isNotEmpty()) {
                    val svc = ClientService.instance
                    if (svc != null) {
                        svc.deleteCallsBatch(ids)
                    } else {
                        runDb {
                            db.deleteCallsBatch(ids)
                            runOnUiThread { if (!isFinishing && !isDestroyed) refreshHistory() }
                        }
                    }
                    Toast.makeText(this, getString(R.string.sel_toast_deleted, ids.size), Toast.LENGTH_SHORT).show()
                }
            }
            2 -> {
                val cids = contactsAdapter.selectedItems(keys.toSet())
                    .map { it.optString("contact_id").trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (cids.isNotEmpty()) {
                    val svc = ClientService.instance
                    if (svc != null) {
                        svc.deleteContactsBatch(cids)
                    } else {
                        runDb {
                            db.deleteContactsBatch(cids)
                            runOnUiThread { if (!isFinishing && !isDestroyed) onContactsModified() }
                        }
                    }
                    Toast.makeText(this, getString(R.string.sel_toast_deleted, cids.size), Toast.LENGTH_SHORT).show()
                }
            }
        }
        exitSelectionMode()
    }

    private fun showSmsThreadActions(item: JSONObject) {
        val slot = item.optInt("sim_slot", smsSimSlot)
        val addr = item.optString("address")
        val contactName = ClientLogic.optCleanString(item, "contact_name")
        val title = contactName ?: addr
        val subtitle = if (contactName != null && addr.isNotBlank() && addr != contactName) addr else null
        val hasUnread = item.optInt("unread_count", 0) > 0
        trackDialog(
            ClientDialogs.showSmsThreadActions(
                activity = this,
                title = title,
                subtitle = subtitle,
                hasUnread = hasUnread,
                onOpen = {
                    exitSelectionMode()
                    openSmsThread(slot, addr)
                },
                onMarkRead = {
                    exitSelectionMode()
                    markSmsThreadsRead(listOf(slot to addr))
                },
                onCopy = {
                    exitSelectionMode()
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Phone", addr))
                    Toast.makeText(this, getString(R.string.toast_copied_val, addr), Toast.LENGTH_SHORT).show()
                },
                onDelete = {
                    exitSelectionMode()
                    trackDialog(
                        MaterialAlertDialogBuilder(this)
                            .setTitle(getString(R.string.sms_clear_title))
                            .setMessage(getString(R.string.sms_clear_msg, title, slot + 1))
                            .setPositiveButton(R.string.btn_delete) { _, _ -> deleteSmsThreads(listOf(slot to addr)) }
                            .setNegativeButton(R.string.btn_cancel, null)
                            .show()
                    )
                }
            )
        )
    }

    private fun onContactsModified() {
        refreshContacts(findViewById<EditText>(R.id.etContactSearch).text.toString())
        refreshHistory()
        refreshSmsThreads()
    }

    private fun showHistoryActions(item: JSONObject) = ClientDialogs.showHistoryActions(
        activity = this,
        prefs = prefs,
        db = db,
        dbExec = dbExec,
        item = item,
        openSmsThread = ::openSmsThread,
        onContactChanged = ::onContactsModified,
        onHistoryChanged = ::refreshHistory,
        onActionPicked = { exitSelectionMode() },
        onDialogShown = { trackDialog(it) }
    )

    private fun setupSettings() {
        val rgDefault = findViewById<RadioGroup>(R.id.rgDefaultSim)
        val btnUpdateBridge = findViewById<MaterialButton>(R.id.btnUpdateBridge)
        val swAutoPriority = findViewById<MaterialSwitch>(R.id.swAutoPriority)
        val tvConnDragHint = findViewById<TextView>(R.id.tvConnDragHint)
        val btnScanQr = findViewById<MaterialButton>(R.id.btnScanQr)
        val btnScanQrHeader = findViewById<ImageButton>(R.id.btnScanQrHeader)
        TooltipCompat.setTooltipText(btnScanQrHeader, getString(R.string.cd_scan_qr))
        var updatingAutoPriorityUi = false

        val refreshAutoPrioritySubtitle: (Boolean) -> Unit = { autoOn ->
            if (autoOn) {
                tvConnDragHint.text = getString(R.string.conn_auto_priority_sub_on)
            } else {
                val rawHint = getString(R.string.conn_auto_priority_sub_off)
                val eqIdx = rawHint.indexOf('=')
                if (eqIdx >= 0) {
                    val span = android.text.SpannableString(rawHint)
                    span.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                        eqIdx,
                        eqIdx + 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    span.setSpan(
                        android.text.style.RelativeSizeSpan(1.3f),
                        eqIdx,
                        eqIdx + 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    tvConnDragHint.text = span
                } else {
                    tvConnDragHint.text = rawHint
                }
            }
        }

        val openQrScanner: () -> Unit = {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                launchQrScanner()
            } else {
                requestCameraPerm.launch(Manifest.permission.CAMERA)
            }
        }

        findViewById<ImageButton>(R.id.btnRefreshConnProbes).setOnClickListener { v ->
            if (!MotionTokens.isReducedMotion(this)) {
                v.animate().cancel()
                v.rotation = 0f
                v.animate().rotation(360f).setDuration(MotionTokens.DUR_FLUID_NAV)
                    .setInterpolator(MotionTokens.EASE_OUT).start()
            }
            if (prefs.autoPriorityEnabled) {
                ClientService.instance?.evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = true)
            } else {
                ClientService.instance?.probeAllChannelsAsync(force = true)
            }
            Toast.makeText(this, getString(R.string.toast_probing_channels), Toast.LENGTH_SHORT).show()
        }

        swAutoPriority.isChecked = prefs.autoPriorityEnabled
        refreshAutoPrioritySubtitle(prefs.autoPriorityEnabled)
        swAutoPriority.setOnCheckedChangeListener { _, checked ->
            if (updatingAutoPriorityUi) return@setOnCheckedChangeListener
            prefs.autoPriorityEnabled = checked
            refreshAutoPrioritySubtitle(checked)
            if (checked) {
                Toast.makeText(this, getString(R.string.toast_auto_priority_on), Toast.LENGTH_SHORT).show()
                ClientService.instance?.evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = true)
            } else {
                Toast.makeText(this, getString(R.string.toast_auto_priority_off), Toast.LENGTH_SHORT).show()
            }
        }

        btnScanQr.setOnClickListener { openQrScanner() }
        btnScanQrHeader.setOnClickListener { openQrScanner() }

        val refreshConnDependents: () -> Unit = {
            val mode = prefs.connectionMode
            val hasConfigured = prefs.getTransportProfiles().any { it.isValidForClient() }
            btnScanQr.visibility = if (hasConfigured) View.GONE else View.VISIBLE
            btnScanQrHeader.visibility = if (hasConfigured) View.VISIBLE else View.GONE
            btnUpdateBridge.visibility = View.VISIBLE
            updateController.syncModeVisibility()
            val showTs = ClientLogic.shouldShowTailscaleRestart(
                activeMode = mode,
                redmiAddr = prefs.redmiAddr,
                profiles = prefs.getTransportProfiles()
            )
            findViewById<MaterialButton>(R.id.btnRestartTailscale).visibility =
                if (showTs) View.VISIBLE else View.GONE
        }

        val llSettingsContent = findViewById<android.view.ViewGroup>(R.id.llSettingsContent)

        connController = ConnectionChannelsController(
            activity = this,
            prefs = prefs,
            rv = findViewById(R.id.rvConnChannels),
            onSwitchOrSaveApplied = {
                updatingClientEnabledUi = true
                swEnabled.isChecked = prefs.clientEnabled
                updatingClientEnabledUi = false
                refreshConnDependents()
                refreshHeader()
            },
            onShowDialog = { trackDialog(it) },
            transitionRoot = llSettingsContent,
            onManualReorderDisabledAutoPriority = {
                updatingAutoPriorityUi = true
                swAutoPriority.isChecked = false
                updatingAutoPriorityUi = false
                refreshAutoPrioritySubtitle(false)
            }
        ).also { it.init() }

        reloadConnUi = {
            connController?.refresh(forceFullRebind = true)
            refreshConnDependents()
        }
        syncConnModeFromService = {
            connController?.refresh(forceFullRebind = false)
            refreshConnDependents()
        }

        val tgTheme = findViewById<MaterialButtonToggleGroup>(R.id.tgTheme)
        val initialThemeBtn = when (prefs.themeMode) {
            "dark" -> R.id.btnThemeDark
            "light" -> R.id.btnThemeLight
            else -> R.id.btnThemeAuto
        }
        tgTheme.check(initialThemeBtn)
        tgTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnThemeDark -> "dark"
                R.id.btnThemeLight -> "light"
                else -> "auto"
            }
            if (mode != prefs.themeMode) {
                prefs.themeMode = mode
                ClientApp.applyTheme(mode)
            }
        }
        val btnLangSel = findViewById<MaterialButton>(R.id.btnLanguageSelector)
        val langLabels = listOf(getString(R.string.lang_system), getString(R.string.lang_ru), getString(R.string.lang_en))
        val curLangIdx = SetupUi.LANGUAGE_CODES.indexOf(prefs.language).coerceAtLeast(0)
        btnLangSel.text = langLabels[curLangIdx]
        MotionTokens.attachPressSquash(btnLangSel, 0.97f)
        btnLangSel.setOnClickListener {
            trackDialog(
                ClientDialogs.showActionMenu(this, getString(R.string.language_section_label), langLabels) { pos ->
                    val tag = SetupUi.LANGUAGE_CODES[pos]
                    btnLangSel.text = langLabels[pos]
                    if (tag != prefs.language) {
                        prefs.language = tag
                        SetupUi.applyLanguage(tag)
                    }
                }
            )
        }
        updateController.bindViews {
            pickBridgeApk.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "*/*"))
        }

        refreshConnDependents()
        refreshDefaultSimOptions()

        rgDefault.setOnCheckedChangeListener { group, checkedId ->
            if (updatingDefaultSimUi) return@setOnCheckedChangeListener
            val slot = group.findViewById<RadioButton>(checkedId)?.tag as? Int ?: return@setOnCheckedChangeListener
            prefs.defaultSimSlot = slot
            dialSimSlot.v = slot
            refreshSimButtons()
            Toast.makeText(this, getString(R.string.toast_default_sim, slot + 1), Toast.LENGTH_SHORT).show()
        }

        val btnRoutingSel = findViewById<MaterialButton>(R.id.btnRoutingSelector)
        val curRouteIdx = routingModes.indexOf(prefs.routingMode).coerceAtLeast(0)
        btnRoutingSel.text = routingLabels[curRouteIdx]
        MotionTokens.attachPressSquash(btnRoutingSel, 0.97f)
        btnRoutingSel.setOnClickListener {
            trackDialog(
                ClientDialogs.showActionMenu(this, getString(R.string.settings_incoming_calls), routingLabels) { pos ->
                    val mode = routingModes[pos]
                    btnRoutingSel.text = routingLabels[pos]
                    prefs.routingMode = mode
                    ClientService.instance?.updateRoutingMode(mode)
                }
            )
        }

        findViewById<MaterialSwitch>(R.id.swCallSound).apply {
            isChecked = prefs.callSoundEnabled
            setOnCheckedChangeListener { _, checked ->
                if (updatingCallAlertUi) return@setOnCheckedChangeListener
                prefs.callSoundEnabled = checked
            }
        }
        findViewById<MaterialSwitch>(R.id.swCallVibrate).apply {
            isChecked = prefs.callVibrateEnabled
            setOnCheckedChangeListener { _, checked ->
                if (updatingCallAlertUi) return@setOnCheckedChangeListener
                prefs.callVibrateEnabled = checked
            }
        }

        findViewById<MaterialButton>(R.id.btnOpenSetup).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }

        val swChargeLimit = findViewById<MaterialSwitch>(R.id.swServerChargeLimit)
        swChargeLimit.isChecked = prefs.serverChargeLimitEnabled
        swChargeLimit.setOnCheckedChangeListener { _, checked ->
            if (updatingChargeLimitUi) return@setOnCheckedChangeListener
            if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.updateServerChargeLimit(checked) != true) {
                updatingChargeLimitUi = true
                swChargeLimit.isChecked = !checked
                updatingChargeLimitUi = false
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            } else {
                swChargeLimit.isEnabled = false
                swChargeLimit.alpha = 0.6f
            }
        }

        val swOemKiller = findViewById<MaterialSwitch>(R.id.swServerOemKiller)
        swOemKiller.isChecked = prefs.serverOemKillerDisabled
        swOemKiller.setOnCheckedChangeListener { _, checked ->
            if (updatingOemKillerUi) return@setOnCheckedChangeListener
            if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.updateServerOemKiller(checked) != true) {
                updatingOemKillerUi = true
                swOemKiller.isChecked = !checked
                updatingOemKillerUi = false
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            } else {
                swOemKiller.isEnabled = false
                swOemKiller.alpha = 0.6f
            }
        }

        findViewById<MaterialButton>(R.id.btnServerTerminal).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TerminalActivity::class.java))
            }
        }

        findViewById<MaterialButton>(R.id.btnRestartTailscale).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance == null) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                pendingAuthCancelSignal?.cancel()
                pendingAuthCancelSignal = DeviceAuthHelper.authenticate(
                    activity = this@MainActivity,
                    title = getString(R.string.restart_tailscale_auth_title),
                    subtitle = getString(R.string.restart_tailscale_auth_sub),
                    positiveLabel = getString(R.string.btn_restart_tailscale),
                    onSuccess = {
                        pendingAuthCancelSignal = null
                        if (ClientService.instance?.restartServerTailscale() == true) {
                            Toast.makeText(this@MainActivity, getString(R.string.toast_restart_tailscale_sent), Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                        }
                    },
                    onCancel = { err ->
                        pendingAuthCancelSignal = null
                        Toast.makeText(this@MainActivity, err ?: getString(R.string.auth_cancelled), Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }

        findViewById<MaterialButton>(R.id.btnRebootServer).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance == null) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val serverLabel = ClientService.lastTelemetry?.optString("device_model")?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: getString(R.string.btn_reboot_server_short)
                pendingAuthCancelSignal?.cancel()
                pendingAuthCancelSignal = DeviceAuthHelper.authenticate(
                    activity = this@MainActivity,
                    title = getString(R.string.restart_server_auth_title, serverLabel),
                    subtitle = getString(R.string.restart_server_auth_sub),
                    positiveLabel = getString(R.string.btn_reboot_server),
                    onSuccess = {
                        pendingAuthCancelSignal = null
                        if (ClientService.instance?.restartServerService() == true) {
                            Toast.makeText(this@MainActivity, getString(R.string.toast_reboot_server_sent), Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                        }
                    },
                    onCancel = { err ->
                        pendingAuthCancelSignal = null
                        Toast.makeText(this@MainActivity, err ?: getString(R.string.auth_cancelled), Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }

        // Collapsible Diagnostics, Server Management & Logs cards (collapsed by default) with fluid transitions
        val llDiagBody = findViewById<View>(R.id.llDiagnosticsBody)
        val ivDiagChev = findViewById<ImageView>(R.id.ivDiagnosticsChevron)
        findViewById<View>(R.id.llDiagnosticsHeader).setOnClickListener {
            val open = llDiagBody.visibility != View.VISIBLE
            MotionTokens.beginExpandTransition(llSettingsContent)
            llDiagBody.visibility = if (open) View.VISIBLE else View.GONE
            MotionTokens.animateChevron(ivDiagChev, open)
        }
        val llServerMgmtBody = findViewById<View>(R.id.llServerMgmtBody)
        val ivServerMgmtChev = findViewById<ImageView>(R.id.ivServerMgmtChevron)
        findViewById<View>(R.id.llServerMgmtHeader).setOnClickListener {
            val open = llServerMgmtBody.visibility != View.VISIBLE
            MotionTokens.beginExpandTransition(llSettingsContent)
            llServerMgmtBody.visibility = if (open) View.VISIBLE else View.GONE
            MotionTokens.animateChevron(ivServerMgmtChev, open)
        }
        val tvLogBody = findViewById<TextView>(R.id.tvClientLog)
        val ivLogChev = findViewById<ImageView>(R.id.ivLogsChevron)
        val llLogsControls = findViewById<View>(R.id.llLogsControls)
        val tgLogSource = findViewById<MaterialButtonToggleGroup>(R.id.tgLogSource)
        val btnRefreshServerLogs = findViewById<ImageButton>(R.id.btnRefreshServerLogs)
        val btnShareLogs = findViewById<View>(R.id.btnShareLogs)
        val btnClearLog = findViewById<View>(R.id.btnClearClientLog)

        val requestServerLogsNow: () -> Unit = {
            if (ClientService.instance?.requestServerLogs(80) == true) {
                if (lastServerLogsContent.isBlank()) tvLogBody.text = getString(R.string.logs_server_loading)
            } else {
                tvLogBody.text = lastServerLogsContent.ifBlank { getString(R.string.logs_server_offline) }
            }
        }
        tgLogSource.check(R.id.btnLogClient)
        tgLogSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            showingServerLogs = checkedId == R.id.btnLogServer
            val logsOpen = tvLogBody.visibility == View.VISIBLE
            btnClearLog.visibility = if (logsOpen && !showingServerLogs) View.VISIBLE else View.GONE
            btnRefreshServerLogs.visibility = if (showingServerLogs) View.VISIBLE else View.GONE
            if (showingServerLogs) {
                tvLogBody.text = lastServerLogsContent.ifBlank { getString(R.string.logs_server_loading) }
                if (logsOpen) requestServerLogsNow()
            } else {
                logDirtyWhileSelecting = false
                tvLogBody.text = logLines.joinToString("\n")
            }
        }
        btnRefreshServerLogs.setOnClickListener { v ->
            if (!MotionTokens.isReducedMotion(this)) {
                v.animate().cancel()
                v.rotation = 0f
                v.animate().rotation(360f).setDuration(MotionTokens.DUR_FLUID_NAV)
                    .setInterpolator(MotionTokens.EASE_OUT).start()
            }
            if (ClientService.instance?.requestServerLogs(80) != true) {
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            }
        }
        btnShareLogs.setOnClickListener {
            shareDiagnosticLogs()
        }
        btnClearLog.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            logLines.clear()
            logDirtyWhileSelecting = false
            if (!showingServerLogs) tvLogBody.text = ""
            Toast.makeText(this, getString(R.string.toast_logs_cleared), Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.llLogsHeader).setOnClickListener {
            val open = tvLogBody.visibility != View.VISIBLE
            MotionTokens.beginExpandTransition(llSettingsContent)
            if (open) {
                if (showingServerLogs) {
                    tvLogBody.text = lastServerLogsContent.ifBlank { getString(R.string.logs_server_loading) }
                    requestServerLogsNow()
                } else if ((logDirtyWhileSelecting || logDirtyWhileHidden) && !tvLogBody.hasSelection()) {
                    tvLogBody.text = logLines.joinToString("\n")
                    logDirtyWhileSelecting = false
                    logDirtyWhileHidden = false
                }
            }
            tvLogBody.visibility = if (open) View.VISIBLE else View.GONE
            llLogsControls.visibility = if (open) View.VISIBLE else View.GONE
            btnShareLogs.visibility = if (open) View.VISIBLE else View.GONE
            btnClearLog.visibility = if (open && !showingServerLogs) View.VISIBLE else View.GONE
            MotionTokens.animateChevron(ivLogChev, open)
        }

        findViewById<ImageButton>(R.id.btnChargeCompat).setOnClickListener {
            showChargeCompatWizard()
        }
        findViewById<MaterialButton>(R.id.btnDiagHealthCheck).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener { showConnectionHealthCheck() }
        }
        findViewById<MaterialButton>(R.id.btnDiagAudioCompat).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener { showAudioCompatWizard() }
        }
        findViewById<View>(R.id.tvAudioCompatAlert)?.apply {
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { showAudioCompatWizard() }
        }
        refreshAudioCompatAlertBanner()

        findViewById<MaterialButton>(R.id.btnDiagSmsIncoming).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                val slot = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
                val ok = ClientService.instance?.startDiagIncomingSms(
                    simSlot = slot,
                    address = getString(R.string.diag_sms_sender),
                    body = getString(R.string.diag_sms_body)
                ) == true
                if (ok) {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_diag_sms_sent), Toast.LENGTH_SHORT).show()
                } else {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<View>(R.id.rowProfileSelector).setOnClickListener {
            profilesController.showProfilesSheet()
        }
        findViewById<MaterialButton>(R.id.btnExportProfile).apply {
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { profilesController.showExportSheet() }
        }
        findViewById<MaterialButton>(R.id.btnImportProfile).apply {
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { profilesController.startImportFlow() }
        }
        refreshActiveProfileRow()

        refreshSettingsForProfileSwitch = {
            updatingAutoPriorityUi = true
            swAutoPriority.isChecked = prefs.autoPriorityEnabled
            updatingAutoPriorityUi = false
            refreshAutoPrioritySubtitle(prefs.autoPriorityEnabled)

            updatingCallAlertUi = true
            findViewById<MaterialSwitch>(R.id.swCallSound).isChecked = prefs.callSoundEnabled
            findViewById<MaterialSwitch>(R.id.swCallVibrate).isChecked = prefs.callVibrateEnabled
            updatingCallAlertUi = false

            findViewById<MaterialSwitch>(R.id.swAutoUpdate).isChecked = prefs.autoUpdateEnabled

            updatingChargeLimitUi = true
            swChargeLimit.isChecked = prefs.serverChargeLimitEnabled
            updatingChargeLimitUi = false
            updatingOemKillerUi = true
            swOemKiller.isChecked = prefs.serverOemKillerDisabled
            updatingOemKillerUi = false
            refreshServerChargeLimitSwitch()

            val routeIdx = routingModes.indexOf(prefs.routingMode).coerceAtLeast(0)
            btnRoutingSel.text = routingLabels[routeIdx]

            val themeBtnId = when (prefs.themeMode) {
                "dark" -> R.id.btnThemeDark
                "light" -> R.id.btnThemeLight
                else -> R.id.btnThemeAuto
            }
            tgTheme.check(themeBtnId)

            val langIdx = SetupUi.LANGUAGE_CODES.indexOf(prefs.language).coerceAtLeast(0)
            btnLangSel.text = langLabels[langIdx]
        }

        findViewById<MaterialButton>(R.id.btnSupportAuthor).setOnClickListener {
            trackDialog(DonationDialog.show(this))
        }
        findViewById<MaterialButton>(R.id.btnLicenses).setOnClickListener {
            val isRu = resources.configuration.locales[0]?.language.equals("ru", ignoreCase = true)
            trackDialog(
                LicensesDialog.show(
                    this,
                    LicensesDialog.ThemeColors(
                        surfaceHigh = ContextCompat.getColor(this, R.color.surface_high),
                        outline = ContextCompat.getColor(this, R.color.outline),
                        onSurface = ContextCompat.getColor(this, R.color.on_surface),
                        onSurfaceMuted = ContextCompat.getColor(this, R.color.on_surface_muted),
                        primary = ContextCompat.getColor(this, R.color.primary)
                    ),
                    isRussian = isRu
                )
            )
        }
    }

    private fun refreshActiveProfileRow() {
        val active = ClientProfileManager.getActiveProfile(this)
        findViewById<TextView>(R.id.tvActiveProfileName)?.text = active.name
    }

    private fun applyProfileSwitchOutcome(outcome: ClientProfileManager.SwitchOutcome) {
        db = ClientDb.getInstance(this)
        if (selectionTab != null) exitSelectionMode()
        lastDefaultSimUiKey = ""
        lastDialSimUiKey = ""
        lastSmsTabsUiKey = ""
        lastHistoryFiltersKey = ""
        dialSimSlot.v = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
        smsSimSlot = dialSimSlot.v
        historyFilterSim = null
        historyMissedOnly = false

        updatingClientEnabledUi = true
        swEnabled.isChecked = prefs.clientEnabled
        updatingClientEnabledUi = false

        val svc = ClientService.instance
        if (svc != null) {
            svc.reloadForProfileSwitch()
        } else if (prefs.clientEnabled && prefs.isConfigured()) {
            ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java))
        }

        refreshActiveProfileRow()
        refreshHeader()
        refreshActiveCallBanner()
        reloadConnUi?.invoke()
        refreshSettingsForProfileSwitch?.invoke()
        refreshSimButtons()
        refreshHistory()
        refreshSmsThreads()
        updateSmsNavBadge()
        refreshContacts(findViewById<EditText>(R.id.etContactSearch).text.toString())
        updateController.refreshUpdateVersions()

        if (outcome.languageChanged) {
            if (outcome.themeChanged) {
                val night = when (prefs.themeMode) {
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
                AppCompatDelegate.setDefaultNightMode(night)
            }
            val tag = prefs.language
            val locales = if (tag.isBlank()) LocaleListCompat.getEmptyLocaleList()
            else LocaleListCompat.forLanguageTags(tag)
            AppCompatDelegate.setApplicationLocales(locales)
        } else if (outcome.themeChanged) {
            val night = when (prefs.themeMode) {
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            AppCompatDelegate.setDefaultNightMode(night)
        }
    }

    private fun shareDiagnosticLogs() {
        val t = ClientService.lastTelemetry
        val header = buildString {
            appendLine("Tone Diagnostic Report")
            appendLine("Client: v${AppUpdater.installedVersionName(this@MainActivity)} | Server: v${t?.optString("app_version")?.ifBlank { "?" } ?: "?"}")
            appendLine("Active channel: ${TransportProfile.shortTitle(prefs.connectionMode)} (online=${ClientService.phoneOnline})")
            if (t != null) {
                appendLine("Battery: ${t.optInt("battery_pct", -1)}% (charging=${t.optBoolean("is_charging")}) | Net: ${t.optString("net_type")}")
            }
            appendLine()
            appendLine("--- Client logs ---")
            appendLine(logLines.joinToString("\n").ifBlank { "(empty)" })
            if (lastServerLogsContent.isNotBlank()) {
                appendLine()
                appendLine("--- Server logs ---")
                appendLine(lastServerLogsContent)
            }
        }
        val redacted = header
            .replace(Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}"""), "$1<redacted>")
            .replace(Regex("""(?i)((?:phone_token|client_token|api_token|token|password|secret)\s*[:=]\s*)[A-Za-z0-9._~+/=-]{8,}"""), "$1<redacted>")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.logs_share_subject))
            putExtra(Intent.EXTRA_TEXT, redacted)
        }
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.logs_share_chooser))) }
    }

    private fun showConnectionHealthCheck() {
        activeHealthCheckSheet?.dismiss()
        val sheet = HealthCheckSheet(
            activity = this,
            prefs = prefs,
            onOpenSetupWizard = { startActivity(Intent(this, SetupActivity::class.java)) }
        )
        activeHealthCheckSheet = sheet
        val dlg = sheet.show()
        trackDialog(dlg) {
            sheet.markDismissed()
            if (activeHealthCheckSheet === sheet) activeHealthCheckSheet = null
        }
    }

    private fun showAudioCompatWizard() {
        activeAudioCompatSheet?.dismiss()
        val sheet = AudioCompatSheet(activity = this, prefs = prefs)
        activeAudioCompatSheet = sheet
        val dlg = sheet.show()
        trackDialog(dlg) {
            sheet.markDismissed()
            if (activeAudioCompatSheet === sheet) activeAudioCompatSheet = null
        }
    }

    private fun refreshAudioCompatAlertBanner() {
        val alertView = findViewById<View>(R.id.tvAudioCompatAlert) ?: return
        alertView.visibility = if (ClientService.pendingHardAudioFailure) View.VISIBLE else View.GONE
    }

    private fun showChargeCompatWizard() {
        activeChargeCompatSheet?.dismiss()
        val sheet = ChargeCompatSheet(activity = this)
        activeChargeCompatSheet = sheet
        val dlg = sheet.show()
        trackDialog(dlg) {
            sheet.markDismissed()
            if (activeChargeCompatSheet === sheet) activeChargeCompatSheet = null
        }
    }

    private fun refreshServerChargeLimitSwitch() {
        val sw = findViewById<MaterialSwitch>(R.id.swServerChargeLimit)
        val chargePending = ClientService.pendingChargeLimitAction
        sw.isEnabled = !chargePending
        sw.alpha = if (chargePending) 0.6f else 1f
        if (!chargePending && sw.isChecked != prefs.serverChargeLimitEnabled) {
            updatingChargeLimitUi = true
            sw.isChecked = prefs.serverChargeLimitEnabled
            updatingChargeLimitUi = false
        }
        val t = ClientService.lastTelemetry
        val chargeMode = t?.optString("charge_limit_mode")?.trim().orEmpty()
        val chargePaused = t?.optBoolean("charge_limit_paused", false) == true
        val isCharging = t?.optBoolean("is_charging", false) == true
        val plugged = t?.optBoolean("battery_plugged", isCharging) == true
        val flow = t?.optString("charge_current_flow")?.trim().orEmpty()
        val ivChargeSub = findViewById<ImageView>(R.id.ivChargeLimitSubIcon)
        val tvChargeSub = findViewById<TextView>(R.id.tvChargeLimitSub)
        val subRes = when {
            !prefs.serverChargeLimitEnabled || t == null -> null
            chargePaused && chargeMode == "discharge" -> R.string.charge_sub_discharge
            chargePaused && chargeMode == "idle" -> R.string.charge_sub_idle
            !chargePaused && !plugged -> R.string.charge_sub_on_battery
            !chargePaused && plugged && flow == "IDLE_BYPASS" && !isCharging -> R.string.charge_sub_stalled
            !chargePaused -> R.string.charge_sub_charging
            chargeMode == "discharge" -> R.string.charge_sub_discharge
            chargeMode == "idle" -> R.string.charge_sub_idle
            else -> R.string.charge_sub_charging
        }
        val (lowerPct, upperPct) = ClientService.serverChargeProfile.limitsFromTelemetry(t)
        val dynamicTitle = getString(R.string.sw_server_charge_limit_fmt, upperPct)
        findViewById<TextView>(R.id.tvChargeLimitTitle).text = dynamicTitle
        sw.contentDescription = dynamicTitle
        if (subRes != null) {
            val ma = if (t != null && t.has("battery_current_ma") && !t.isNull("battery_current_ma")) {
                val v = t.optInt("battery_current_ma")
                " · ${if (v > 0) "+$v" else "$v"} mA"
            } else ""
            tvChargeSub.text = when (subRes) {
                R.string.charge_sub_discharge -> getString(subRes, lowerPct, ma)
                R.string.charge_sub_charging -> getString(subRes, upperPct, ma)
                else -> getString(subRes, ma)
            }
            val (iconRes, tintRes) = when (subRes) {
                R.string.charge_sub_discharge, R.string.charge_sub_idle -> R.drawable.ic_eco to R.color.success
                R.string.charge_sub_stalled -> R.drawable.ic_warning to R.color.sim2
                R.string.charge_sub_on_battery -> R.drawable.ic_battery_std to R.color.on_surface_muted
                else -> R.drawable.ic_bolt to R.color.primary
            }
            ivChargeSub.setImageResource(iconRes)
            ivChargeSub.imageTintList = ContextCompat.getColorStateList(this, tintRes)
            ivChargeSub.visibility = View.VISIBLE
        } else {
            ivChargeSub.visibility = View.GONE
            tvChargeSub.text = getString(R.string.sw_server_charge_limit_sub_off)
        }

        val oemRow = findViewById<View>(R.id.llOemKillerRow)
        val tvOemTitle = findViewById<TextView>(R.id.tvOemKillerTitle)
        val swOem = findViewById<MaterialSwitch>(R.id.swServerOemKiller)
        val oemName = t?.optString("oem_killer_name")?.trim().orEmpty()
        if (oemName.isNotEmpty()) {
            oemRow.visibility = View.VISIBLE
            tvOemTitle.text = getString(R.string.sw_server_oem_killer_named, oemName)
            val oemPending = ClientService.pendingOemKillerAction
            swOem.isEnabled = !oemPending
            swOem.alpha = if (oemPending) 0.6f else 1f
            if (!oemPending && swOem.isChecked != prefs.serverOemKillerDisabled) {
                updatingOemKillerUi = true
                swOem.isChecked = prefs.serverOemKillerDisabled
                updatingOemKillerUi = false
            }
        } else {
            oemRow.visibility = View.GONE
        }

        val strip = findViewById<View>(R.id.llServerTelemetryStrip)
        val devUp = t?.optLong("device_uptime_sec", -1L) ?: -1L
        val svcUp = t?.optLong("service_uptime_sec", -1L) ?: -1L
        if (ClientService.phoneOnline && devUp >= 0L && svcUp >= 0L) {
            val isRu = resources.configuration.locales[0]?.language.equals("ru", ignoreCase = true)
            val devModel = t?.optString("device_model")?.trim()?.takeIf { it.isNotEmpty() }
                ?: getString(R.string.server_device_fallback)
            findViewById<TextView>(R.id.tvServerDeviceModel).text = devModel
            findViewById<TextView>(R.id.tvServerUptimeSvc).text =
                getString(R.string.server_uptime_service_lbl, ClientLogic.formatUptime(svcUp, isRu))
            findViewById<TextView>(R.id.tvServerUptimePhone).text =
                getString(R.string.server_uptime_phone_lbl, ClientLogic.formatUptime(devUp, isRu))
            strip.visibility = View.VISIBLE
        } else {
            strip.visibility = View.GONE
        }
    }

    private fun launchQrScanner() {
        val opts = ScanOptions().apply {
            setCaptureActivity(PortraitCaptureActivity::class.java)
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.qr_prompt))
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        scanQrLauncher.launch(opts)
    }

    private fun applyScannedQr(raw: String) {
        PairQr.parseJson(raw).onSuccess { p ->
            val appCtx = applicationContext
            val appPrefs = ClientPrefs(appCtx)
            Toast.makeText(this, getString(R.string.toast_qr_exchanging, TransportProfile.shortTitle(p.mode)), Toast.LENGTH_SHORT).show()
            Thread {
                val res = PairClaimer.claim(p)
                res.onSuccess { g ->
                    appPrefs.connectionMode = g.mode
                    when (g.mode) {
                        "mqtt" -> {
                            appPrefs.mqttToken = g.token
                            appPrefs.mqttBrokerUrl = g.mqttBroker.ifBlank { p.mqttBroker }
                            appPrefs.turnUrl = g.turnUrl
                            appPrefs.turnUser = g.turnUser
                            appPrefs.turnPass = g.turnPass
                        }
                        "cf" -> {
                            appPrefs.cfWorkerUrl = g.addr.ifBlank { p.addr }
                            appPrefs.cfE2eKey = g.token
                            appPrefs.cfClientToken = g.cfClientToken
                        }
                        "vps" -> {
                            appPrefs.vpsUrl = g.addr.ifBlank { p.addr }
                            appPrefs.vpsE2eKey = g.token
                            appPrefs.vpsToken = g.vpsClientToken.ifBlank { g.cfClientToken }
                        }
                        else -> {
                            appPrefs.redmiAddr = g.addr.ifBlank { p.addr }
                            appPrefs.token = g.token
                        }
                    }
                    for (prof in g.profiles) {
                        if (prof.type == g.mode) continue
                        when (prof.type) {
                            "p2p" -> {
                                if (prof.addr.isNotBlank()) appPrefs.redmiAddr = prof.addr
                                if (prof.e2eKey.isNotBlank()) appPrefs.token = prof.e2eKey
                            }
                            "mqtt" -> {
                                if (prof.e2eKey.isNotBlank()) appPrefs.mqttToken = prof.e2eKey
                                if (prof.mqttBrokerUrl.isNotBlank()) appPrefs.mqttBrokerUrl = prof.mqttBrokerUrl
                                if (prof.turnUrl.isNotBlank()) appPrefs.turnUrl = prof.turnUrl
                                if (prof.turnUser.isNotBlank()) appPrefs.turnUser = prof.turnUser
                                if (prof.turnPass.isNotBlank()) appPrefs.turnPass = prof.turnPass
                            }
                            "cf" -> {
                                if (prof.addr.isNotBlank()) appPrefs.cfWorkerUrl = prof.addr
                                if (prof.relayClientToken.isNotBlank()) appPrefs.cfClientToken = prof.relayClientToken
                                if (prof.e2eKey.isNotBlank()) appPrefs.cfE2eKey = prof.e2eKey
                            }
                            "vps" -> {
                                if (prof.addr.isNotBlank()) appPrefs.vpsUrl = prof.addr
                                if (prof.relayClientToken.isNotBlank()) appPrefs.vpsToken = prof.relayClientToken
                                if (prof.e2eKey.isNotBlank()) appPrefs.vpsE2eKey = prof.e2eKey
                            }
                        }
                    }
                    if (g.profiles.isNotEmpty()) {
                        appPrefs.saveTransportProfiles(g.profiles)
                        appPrefs.activeProfileId = g.profiles.firstOrNull { it.type == g.mode }?.id ?: g.mode
                    } else {
                        appPrefs.syncLegacyFieldsIntoProfiles()
                    }
                    appPrefs.clientEnabled = true
                    runCatching {
                        ContextCompat.startForegroundService(
                            appCtx,
                            Intent(appCtx, ClientService::class.java).setAction("RECONNECT")
                        )
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    res.onSuccess {
                        reloadConnUi?.invoke()
                        updatingClientEnabledUi = true
                        swEnabled.isChecked = true
                        updatingClientEnabledUi = false
                        Toast.makeText(this, getString(R.string.toast_qr_paired), Toast.LENGTH_LONG).show()
                        fluidNav.selectTab(R.id.nav_call)
                    }.onFailure { err ->
                        Toast.makeText(this, localizePairError(err, R.string.toast_qr_error), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }.onFailure { err ->
            Toast.makeText(this, localizePairError(err, R.string.toast_qr_read_error), Toast.LENGTH_LONG).show()
        }
    }

    private fun localizePairError(err: Throwable, fallbackRes: Int): String = when (err) {
        is ru.gsmbridge.shared.PairQrShared.ParseException -> when (err.code) {
            ru.gsmbridge.shared.PairQrShared.ErrorCode.OUTDATED_QR -> getString(R.string.qr_err_outdated)
            ru.gsmbridge.shared.PairQrShared.ErrorCode.UNKNOWN_MODE -> getString(R.string.qr_err_unknown_mode)
            ru.gsmbridge.shared.PairQrShared.ErrorCode.MISSING_EXP -> getString(R.string.qr_err_missing_exp)
            ru.gsmbridge.shared.PairQrShared.ErrorCode.MISSING_ADDR -> getString(R.string.qr_err_missing_addr)
            ru.gsmbridge.shared.PairQrShared.ErrorCode.MISSING_KEY -> getString(R.string.qr_err_missing_key)
        }
        is PairClaimer.PairClaimException -> when (err.code) {
            PairClaimer.ErrorCode.INVALID_P2P_ADDR -> getString(R.string.pair_err_invalid_p2p)
            PairClaimer.ErrorCode.RESOLVE_FAILED -> getString(R.string.pair_err_resolve)
            PairClaimer.ErrorCode.NON_TAILSCALE_P2P -> getString(R.string.pair_err_non_tailscale)
            PairClaimer.ErrorCode.SERVER_CLOSED_PAIRING -> getString(R.string.pair_err_server_closed)
            PairClaimer.ErrorCode.QR_USED_OR_EXPIRED -> getString(R.string.pair_err_used_or_expired)
            PairClaimer.ErrorCode.UNREACHABLE -> getString(R.string.pair_err_unreachable, err.detail)
            PairClaimer.ErrorCode.TIMEOUT -> getString(R.string.pair_err_timeout, err.detail)
            PairClaimer.ErrorCode.EMPTY_RESPONSE -> getString(R.string.pair_err_empty)
        }
        else -> err.message ?: getString(fallbackRes)
    }

    private fun toggleTailscale(enable: Boolean) {
        val action = if (enable) "com.tailscale.ipn.CONNECT_VPN" else "com.tailscale.ipn.DISCONNECT_VPN"
        runCatching {
            sendBroadcast(Intent(action).setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"))
        }
    }

    private fun refreshHeader() {
        val dot = findViewById<View>(R.id.viewOnlineDot)
        val enabled = prefs.clientEnabled
        val online = enabled && ClientService.phoneOnline
        val dotColor = when {
            !enabled -> R.color.on_surface_muted
            ClientService.phoneOnline -> R.color.success
            ClientService.connected && prefs.connectionMode != "p2p" -> R.color.sim2
            else -> R.color.danger
        }
        dot.backgroundTintList = ContextCompat.getColorStateList(this, dotColor)
        val t = ClientService.lastTelemetry
        val status = when {
            !enabled -> getString(R.string.status_off)
            ClientService.phoneOnline -> TransportProfile.shortTitle(prefs.connectionMode)
            ClientService.connected && prefs.connectionMode == "vps" -> getString(R.string.status_vps_wait)
            ClientService.connected && prefs.connectionMode == "cf" -> getString(R.string.status_cf_wait)
            ClientService.connected && prefs.connectionMode == "mqtt" -> getString(R.string.status_mqtt_wait)
            else -> getString(R.string.status_offline)
        }
        findViewById<TextView>(R.id.tvHeaderStatus).text = status

        val llTelemetry = findViewById<View>(R.id.llHeaderTelemetry)
        val viewSpacer = findViewById<View>(R.id.viewHeaderSpacer)
        if (online && t != null && t.has("battery_pct")) {
            val pct = t.optInt("battery_pct")
            val isCharging = t.optBoolean("is_charging")
            val chargeLimitActive = t.optBoolean("charge_limit_enabled")
            val chargePaused = t.optBoolean("charge_limit_paused")
            val ivBat = findViewById<ImageView>(R.id.ivHeaderBatteryIcon)
            val (iconRes, tintRes) = when {
                chargeLimitActive && chargePaused -> R.drawable.ic_eco to R.color.success
                isCharging -> R.drawable.ic_bolt to R.color.primary
                pct in 0..ClientLogic.LOW_BATTERY_THRESHOLD_PCT -> R.drawable.ic_battery_std to R.color.danger_text
                else -> R.drawable.ic_battery_std to R.color.on_surface_muted
            }
            ivBat.setImageResource(iconRes)
            ivBat.imageTintList = ContextCompat.getColorStateList(this, tintRes)
            val netType = t.optString("net_type").trim().ifBlank { if (t.optBoolean("wifi_connected")) "Wi-Fi" else "" }
            findViewById<TextView>(R.id.tvHeaderTelemetry).text =
                if (netType.isNotEmpty()) "$pct% · $netType" else "$pct%"
            llTelemetry.visibility = View.VISIBLE
            viewSpacer.visibility = View.GONE
        } else {
            llTelemetry.visibility = View.GONE
            viewSpacer.visibility = View.VISIBLE
        }
        findViewById<TextView>(R.id.tvHeaderSims).text = prefs.activeSimSlots.joinToString(" | ") { prefs.formatSimShort(it) }
    }

    private fun makeSimPill(label: String, active: Boolean, fgRes: Int, bgRes: Int, minHeightDp: Int = 48): MaterialButton {
        val d = resources.displayMetrics.density
        return MaterialButton(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            minHeight = (minHeightDp * d).toInt()
            minimumHeight = minHeight
            insetTop = 0
            insetBottom = 0
            elevation = 0f
            stateListAnimator = null
            cornerRadius = (24 * d).toInt()
            setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
            backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, if (active) bgRes else R.color.surface)
            setTextColor(ContextCompat.getColor(this@MainActivity, if (active) fgRes else R.color.on_surface_muted))
        }
    }

    private fun renderSimGrid(
        container: LinearLayout,
        slots: List<Int>,
        selectedSlot: Int,
        labelFor: (Int) -> String,
        onClick: (Int) -> Unit
    ) {
        val d = resources.displayMetrics.density
        val gap = (6 * d).toInt()
        container.removeAllViews()
        val rows = slots.chunked(2)
        rows.forEachIndexed { rowIdx, rowSlots ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (rowIdx > 0) topMargin = gap }
            }
            rowSlots.forEachIndexed { colIdx, slot ->
                val (fg, bg) = simColors(slot)
                val btn = makeSimPill(labelFor(slot), active = slot == selectedSlot, fgRes = fg, bgRes = bg).apply {
                    layoutParams = LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply {
                        if (colIdx > 0) marginStart = gap
                    }
                    setOnClickListener { onClick(slot) }
                }
                row.addView(btn)
            }
            container.addView(row)
        }
    }

    private fun refreshDefaultSimOptions() {
        val rg = findViewById<RadioGroup>(R.id.rgDefaultSim)
        val slots = prefs.activeSimSlots
        val selected = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, slots)
        val key = slots.joinToString(",") { "$it:${prefs.simCarrier(it)}" } + "#$selected"
        if (key == lastDefaultSimUiKey && rg.childCount == slots.size) return
        lastDefaultSimUiKey = key
        updatingDefaultSimUi = true
        rg.removeAllViews()
        val d = resources.displayMetrics.density
        var checkId = View.NO_ID
        for (slot in slots) {
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                tag = slot
                text = prefs.formatSimEndpoint(slot)
                minHeight = (48 * d).toInt()
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                layoutParams = RadioGroup.LayoutParams(
                    RadioGroup.LayoutParams.MATCH_PARENT,
                    RadioGroup.LayoutParams.WRAP_CONTENT
                )
            }
            rg.addView(rb)
            if (slot == selected) checkId = rb.id
        }
        if (checkId != View.NO_ID) rg.check(checkId)
        updatingDefaultSimUi = false
    }

    private fun refreshSimButtons() {
        val slots = prefs.activeSimSlots
        dialSimSlot.v = ClientLogic.resolveSelectedSim(dialSimSlot.v, slots)
        val key = slots.joinToString(",") { "$it:${prefs.simCarrier(it)}" } + "#${dialSimSlot.v}"
        if (key != lastDialSimUiKey) {
            lastDialSimUiKey = key
            renderSimGrid(
                container = findViewById(R.id.llDialSims),
                slots = slots,
                selectedSlot = dialSimSlot.v,
                labelFor = { prefs.formatSimShort(it) },
                onClick = { slot -> dialSimSlot.v = slot; refreshSimButtons() }
            )
        }
        refreshDefaultSimOptions()
    }

    private fun runDb(block: () -> Unit) {
        if (isFinishing || isDestroyed || dbExec.isShutdown) return
        runCatching { dbExec.execute(block) }
    }

    private fun refreshSmsThreads() {
        val requestedSlot = smsSimSlot
        val query = smsSearchQuery.lowercase(Locale.getDefault())
        val activeSlots = prefs.activeSimSlots
        val prevSmsSnap = smsAdapter.currentSnapshot()
        runDb {
            val slots = ClientLogic.mergeSimSlots(activeSlots, db.listSmsSimSlots())
            val unreadBySlot = db.countUnreadSmsBySlot()
            val effSlot = ClientLogic.resolveSelectedSim(requestedSlot, slots)
            val rawItems = db.listSmsThreads(effSlot)
            val items = if (query.isEmpty()) rawItems else rawItems.filter { r ->
                r.optString("contact_name").lowercase(Locale.getDefault()).contains(query) ||
                    r.optString("address").lowercase(Locale.getDefault()).contains(query) ||
                    r.optString("last_body").lowercase(Locale.getDefault()).contains(query)
            }
            val (nextSmsSnap, smsDiff) = smsAdapter.computeUpdateOnWorker(items, prevSmsSnap)
            val totalUnread = unreadBySlot.values.sum()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (requestedSlot !in slots) smsSimSlot = effSlot
                val shownSlot = ClientLogic.resolveSelectedSim(smsSimSlot, slots)
                val tabsKey = slots.joinToString(",") { "$it:${unreadBySlot[it] ?: 0}" } + "#$shownSlot"
                if (tabsKey != lastSmsTabsUiKey) {
                    lastSmsTabsUiKey = tabsKey
                    renderSimGrid(
                        container = findViewById(R.id.llSmsSimTabs),
                        slots = slots,
                        selectedSlot = shownSlot,
                        labelFor = { s ->
                            val u = unreadBySlot[s] ?: 0
                            if (u > 0) "SIM ${s + 1} ($u)" else "SIM ${s + 1}"
                        },
                        onClick = { s ->
                            if (selectionTab == 1) exitSelectionMode()
                            smsSimSlot = s
                            refreshSmsThreads()
                        }
                    )
                }
                if (effSlot == shownSlot) {
                    findViewById<View>(R.id.rvSmsThreads).visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
                    findViewById<TextView>(R.id.tvSmsEmpty).visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                    smsAdapter.applyPrecomputed(prevSmsSnap, nextSmsSnap, smsDiff)
                    reconcileSelectionAfterListUpdate(1)
                }
                applySmsBadge(totalUnread)
            }
        }
    }

    private fun updateSmsNavBadge() {
        runDb {
            val total = db.countUnreadSms(null)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) applySmsBadge(total)
            }
        }
    }

    private fun applySmsBadge(total: Int) {
        fluidNav.setBadge(R.id.nav_sms, total)
    }

    private fun refreshContacts(q: String) {
        val prevContactsSnap = contactsAdapter.currentSnapshot()
        runDb {
            val rows = db.searchContacts(q)
            val (nextContactsSnap, contactsDiff) = contactsAdapter.computeUpdateOnWorker(rows, prevContactsSnap)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    contactsAdapter.applyPrecomputed(prevContactsSnap, nextContactsSnap, contactsDiff)
                    reconcileSelectionAfterListUpdate(2)
                    val showEmpty = rows.isEmpty()
                    findViewById<View>(R.id.rvContacts).visibility = if (showEmpty) View.GONE else View.VISIBLE
                    findViewById<View>(R.id.llContactsEmpty).visibility = if (showEmpty) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun refreshHistory() {
        val reqSim = historyFilterSim
        val fltMissed = historyMissedOnly
        val query = historySearchQuery.lowercase(Locale.getDefault())
        val activeSlots = prefs.activeSimSlots
        val prevEntries = historyAdapter.currentEntriesSnapshot()
        runDb {
            val slots = ClientLogic.mergeSimSlots(activeSlots, db.listCallSimSlots())
            val effSim = reqSim?.takeIf { it in slots }
            val rawRows = db.listCallsFiltered(effSim, fltMissed)
            val rows = if (query.isEmpty()) rawRows else rawRows.filter { r ->
                r.optString("contact_name").lowercase(Locale.getDefault()).contains(query) ||
                    r.optString("remote_number").lowercase(Locale.getDefault()).contains(query)
            }
            val (nextEntries, histDiff) = historyAdapter.computeUpdateOnWorker(rows, prevEntries)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (reqSim != null && reqSim !in slots) historyFilterSim = null
                renderHistoryFilters(slots, historyFilterSim, historyMissedOnly)
                if (effSim == historyFilterSim && fltMissed == historyMissedOnly) {
                    historyAdapter.applyPrecomputed(prevEntries, nextEntries, histDiff)
                    reconcileSelectionAfterListUpdate(0)
                    val showEmpty = rows.isEmpty()
                    findViewById<View>(R.id.rvHistory).visibility = if (showEmpty) View.GONE else View.VISIBLE
                    findViewById<View>(R.id.llHistoryEmpty).visibility = if (showEmpty) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun renderHistoryFilters(slots: List<Int>, activeSim: Int?, missedOnly: Boolean) {
        val filtersKey = "${slots.joinToString(",")}#$activeSim#$missedOnly"
        if (filtersKey == lastHistoryFiltersKey) return
        lastHistoryFiltersKey = filtersKey
        val container = findViewById<LinearLayout>(R.id.llHistoryFilters)
        val d = resources.displayMetrics.density
        val gap = (6 * d).toInt()
        container.removeAllViews()
        val addChip = { label: String, active: Boolean, fgRes: Int, bgRes: Int, isLast: Boolean, onClick: () -> Unit ->
            val btn = makeSimPill(label, active = active, fgRes = fgRes, bgRes = bgRes).apply {
                val useWeight = slots.size <= 2
                layoutParams = LinearLayout.LayoutParams(
                    if (useWeight) 0 else LinearLayout.LayoutParams.WRAP_CONTENT,
                    (48 * d).toInt(),
                    if (useWeight) 1f else 0f
                ).apply { if (!isLast) marginEnd = gap }
                setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
                setOnClickListener { onClick() }
            }
            container.addView(btn)
        }
        addChip(getString(R.string.filter_all), activeSim == null && !missedOnly, R.color.on_primary_container, R.color.primary_container, false) {
            if (selectionTab == 0) exitSelectionMode()
            historyFilterSim = null; historyMissedOnly = false; refreshHistory()
        }
        for (slot in slots) {
            val (fg, bg) = simColors(slot)
            addChip("SIM ${slot + 1}", activeSim == slot, fg, bg, false) {
                if (selectionTab == 0) exitSelectionMode()
                historyFilterSim = slot; historyMissedOnly = false; refreshHistory()
            }
        }
        addChip(getString(R.string.filter_missed), missedOnly, R.color.on_primary_container, R.color.primary_container, true) {
            if (selectionTab == 0) exitSelectionMode()
            historyFilterSim = null; historyMissedOnly = true; refreshHistory()
        }
    }

    private fun openSmsThread(simSlot: Int, address: String) {
        startActivity(Intent(this, SmsThreadActivity::class.java).apply {
            putExtra("sim_slot", simSlot)
            putExtra("address", address)
        })
    }

    private fun showAddContactDialog() = trackDialog(
        ClientDialogs.showContactEditor(
            activity = this,
            db = db,
            dbExec = dbExec,
            existingId = null,
            initialName = "",
            initialPhone = "",
            lockPhone = false,
            onSaved = ::onContactsModified
        )
    )

    private fun showContactActions(item: JSONObject) = ClientDialogs.showContactActions(
        activity = this,
        prefs = prefs,
        db = db,
        dbExec = dbExec,
        item = item,
        openSmsThread = ::openSmsThread,
        onContactChanged = ::onContactsModified,
        onActionPicked = { exitSelectionMode() },
        onDialogShown = { trackDialog(it) }
    )

    private fun showNewSmsDialog() = trackDialog(
        ClientDialogs.showNewSmsDialog(
            activity = this,
            prefs = prefs,
            smsSimSlot = smsSimSlot,
            openSmsThread = ::openSmsThread
        )
    )

    private fun showPendingUssdPopup() {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (activeDialog?.isShowing == true) return
        val dlg = ClientDialogs.showPendingUssdPopup(this, prefs) ?: return
        trackDialog(dlg) { showPendingUssdPopup() }
    }

    override fun onDestroy() {
        pendingAuthCancelSignal?.cancel()
        pendingAuthCancelSignal = null
        activeHealthCheckSheet?.dismiss()
        activeHealthCheckSheet = null
        activeAudioCompatSheet?.dismiss()
        activeAudioCompatSheet = null
        activeChargeCompatSheet?.dismiss()
        activeChargeCompatSheet = null
        activeDialog?.dismiss()
        activeDialog = null
        mainHandler.removeCallbacks(callBannerTick)
        mainHandler.removeCallbacks(historySearchDebounce)
        mainHandler.removeCallbacks(smsSearchDebounce)
        mainHandler.removeCallbacks(contactSearchDebounce)
        ClientService.removeEventListener(serviceEventListener)
        if (ClientService.onLog === logListener) ClientService.onLog = null
        logListener = null
        dbExec.shutdown()
        super.onDestroy()
    }
}
