package ru.gsmbridge.client

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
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
import androidx.appcompat.app.AlertDialog
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONObject
import ru.gsmbridge.shared.FluidNavBar
import ru.gsmbridge.shared.LicensesDialog
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SetupUi
import ru.gsmbridge.shared.TransportProfile
import java.text.SimpleDateFormat
import java.util.Date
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
    private var updatingDefaultSimUi = false
    private var updatingChargeLimitUi = false
    private var updatingOemKillerUi = false
    private var updatingClientEnabledUi = false
    private var activeDialog: AlertDialog? = null
    private var logListener: ((String) -> Unit)? = null
    private val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
    private val routingModes = listOf("pc_only_silent", "phone_and_pc", "reject_if_pc_offline")
    private val routingLabels by lazy {
        listOf(
            getString(R.string.routing_pc_only),
            getString(R.string.routing_both),
            getString(R.string.routing_reject_offline)
        )
    }
    private val dbExec = Executors.newSingleThreadExecutor()
    private val callBannerHandler = Handler(Looper.getMainLooper())
    private val callBannerTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || ClientService.activeCallState == "idle") return
            refreshActiveCallBanner()
            callBannerHandler.postDelayed(this, 1000)
        }
    }
    private lateinit var updateController: ClientUpdateController
    private val pickBridgeApk = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) updateController.uploadBridgeApk(uri)
    }
    private var reloadConnUi: ((String?) -> Unit)? = null
    private var syncConnModeFromService: (() -> Unit)? = null
    private var connController: ConnectionChannelsController? = null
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
                "connection", "telemetry", "profiles" -> {
                    refreshHeader()
                    refreshSimButtons()
                    refreshServerChargeLimitSwitch()
                    syncConnModeFromService?.invoke()
                    refreshConnBackupStatus()
                    updateController.refreshUpdateVersions()
                }
                "update_available" -> updateController.refreshUpdateVersions()
                "ota_progress" -> updateController.syncOtaProgress()
                "ota_done" -> updateController.onOtaDone()
                "switch_notice" -> {
                    ClientService.consumeSwitchNotice()?.let { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        reloadConnUi?.invoke(null)
                        refreshConnBackupStatus()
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
        setContentView(R.layout.activity_main)
        db = ClientDb.getInstance(this)
        prefs = ClientPrefs(this)
        updateController = ClientUpdateController(this, prefs)
        dialSimSlot = IntBox(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots))
        smsSimSlot = dialSimSlot.v

        if (savedInstanceState == null && (!prefs.setupCompleted || SetupActivity.needsSetup(this))) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        setupBottomNav()
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { v, insets ->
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
        setupSettings()

        swEnabled = findViewById(R.id.swClientEnabled)
        swEnabled.isChecked = prefs.clientEnabled
        swEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (updatingClientEnabledUi) return@setOnCheckedChangeListener
            prefs.clientEnabled = isChecked
            if (isChecked) {
                if (!prefs.isConfigured()) {
                    fluidNav.selectTab(R.id.nav_settings)
                    Toast.makeText(this, getString(R.string.toast_enter_addr_token), Toast.LENGTH_SHORT).show()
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
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (dialpadOpen) {
                    setDialpadOpen(false)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
        findViewById<View>(R.id.llActiveCallBanner).setOnClickListener {
            startActivity(ClientService.openCallIntent(this))
        }

        val logView = findViewById<TextView>(R.id.tvClientLog)
        val listener: (String) -> Unit = { line ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                logView.append("$line\n")
                if (logView.length() > 12_000) logView.text = logView.text.takeLast(8_000)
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

    override fun onResume() {
        super.onResume()
        refreshSmsThreads()
        updateSmsNavBadge()
        refreshHistory()
        refreshActiveCallBanner()
        refreshServerChargeLimitSwitch()
        syncConnModeFromService?.invoke()
        refreshConnBackupStatus()
        updateController.refreshUpdateVersions()
        updateController.syncOtaProgress()
        drainPendingNotices()
        window.decorView.post { showPendingUssdPopup() }
    }

    private fun trackDialog(dialog: AlertDialog?, onDismiss: (() -> Unit)? = null) {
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
        reloadConnUi?.invoke(null)
        refreshConnBackupStatus()
    }

    private fun drainPendingNotices() {
        ClientService.consumeSwitchNotice()?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            reloadConnUi?.invoke(null)
            refreshConnBackupStatus()
        }
        ClientService.consumeServerActionNotice()?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
        ClientService.consumeProvisionResult()?.let { handleProvisionResult(it) }
    }

    override fun onPause() {
        callBannerHandler.removeCallbacks(callBannerTick)
        super.onPause()
    }

    private fun refreshActiveCallBanner() {
        val banner = findViewById<View>(R.id.llActiveCallBanner)
        val snap = ClientService.callSnapshot
        callBannerHandler.removeCallbacks(callBannerTick)
        if (snap.state == "idle") {
            banner.visibility = View.GONE
            return
        }
        val caller = snap.callerName(this)
        val stateLabel = ClientService.formatCallState(this, snap.effectiveState(), snap.effectiveConnectedBaseMs())
        findViewById<TextView>(R.id.tvActiveCallBanner).text = getString(R.string.active_call_banner_fmt, caller, stateLabel)
        banner.visibility = View.VISIBLE
        callBannerHandler.postDelayed(callBannerTick, 1000)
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
        }
    }

    private fun updateNavBarVisibility() {
        val hide = imeVisible || dialpadOpen
        fluidNav.visibility = if (hide) View.GONE else View.VISIBLE
    }

    private fun setDialpadOpen(open: Boolean, animate: Boolean = true) {
        if (dialpadOpen == open) return
        dialpadOpen = open
        updateNavBarVisibility()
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
                fab.animate().scaleX(0.75f).scaleY(0.75f).alpha(0f)
                    .setDuration(MotionTokens.DUR_FAST).setInterpolator(MotionTokens.EASE_IN)
                    .withEndAction { if (dialpadOpen) fab.visibility = View.GONE }.start()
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
            fab.visibility = View.VISIBLE
            if (reduced) {
                backdrop.visibility = View.GONE
                sheet.visibility = View.GONE
                sheet.translationY = 0f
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
                fab.scaleX = 0.8f
                fab.scaleY = 0.8f
                fab.alpha = 0f
                fab.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(MotionTokens.DUR_BASE).setInterpolator(MotionTokens.EASE_OUT).start()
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
            } else if (ClientLogic.isToneRelayCallBlocked(prefs.connectionMode, prefs.turnUrl)) {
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

    private fun setupSms() {
        smsAdapter = SimpleRowAdapter(
            context = this,
            keyExtractor = {
                val slot = it.optInt("sim_slot", smsSimSlot)
                val tk = it.optString("thread_key").ifBlank { ClientLogic.notificationKey(it.optString("address")) }
                "$slot:$tk"
            }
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
            row.meta.text = fmt.format(Date(item.optLong("last_ts")))
            row.meta.setTextColor(ContextCompat.getColor(this, if (isUnread) R.color.primary else R.color.on_surface_muted))
            row.meta.setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
            row.unreadBadge.visibility = if (isUnread) View.VISIBLE else View.GONE
            if (isUnread) row.unreadBadge.text = if (unread > 99) "99+" else unread.toString()
            row.avatar.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#"
            row.root.setOnClickListener { openSmsThread(itemSlot, addr) }
        }
        findViewById<RecyclerView>(R.id.rvSmsThreads).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = smsAdapter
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
                refreshSmsThreads()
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
            keyExtractor = { "${it.optString("contact_id")}:${it.optString("phone_norm")}" }
        ) { row, item ->
            val name = item.optString("display_name")
            val num = item.optString("phone_display")
            row.title.text = name
            row.sub.text = num
            row.meta.text = ""
            row.avatar.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
            row.actionBtn.visibility = View.VISIBLE
            row.actionBtn.setOnClickListener { openSmsThread(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots), num) }
            row.root.setOnClickListener {
                findViewById<EditText>(R.id.etDialNumber).setText(num)
                fluidNav.selectTab(R.id.nav_call)
                setDialpadOpen(true)
            }
            row.root.setOnLongClickListener {
                showContactActions(item)
                true
            }
        }
        findViewById<RecyclerView>(R.id.rvContacts).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = contactsAdapter
        }
        val fabContact = findViewById<FloatingActionButton>(R.id.fabAddContact)
        MotionTokens.attachPressSquash(fabContact, 0.92f)
        fabContact.setOnClickListener { showAddContactDialog() }
        val etContactSearch = findViewById<EditText>(R.id.etContactSearch)
        attachSearchClear(etContactSearch, findViewById(R.id.btnClearContactSearch))
        etContactSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = refreshContacts(s?.toString() ?: "")
        })
    }

    private fun setupHistory() {
        historyAdapter = HistoryAdapter(
            context = this,
            prefs = prefs,
            fmt = fmt,
            onTap = { item ->
                val remote = item.optString("remote_number")
                val slot = item.optInt("sim_slot", 0)
                findViewById<EditText>(R.id.etDialNumber).setText(remote)
                dialSimSlot.v = ClientLogic.resolveSelectedSim(slot, prefs.activeSimSlots)
                refreshSimButtons()
                setDialpadOpen(true)
            },
            onLongPress = { item -> showHistoryActions(item) }
        )
        findViewById<RecyclerView>(R.id.rvHistory).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = historyAdapter
        }
        val etHistorySearch = findViewById<EditText>(R.id.etHistorySearch)
        attachSearchClear(etHistorySearch, findViewById(R.id.btnClearHistorySearch))
        etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                historySearchQuery = s?.toString()?.trim().orEmpty()
                refreshHistory()
            }
        })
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
        onDialogShown = { trackDialog(it) }
    )

    private fun setupSettings() {
        val rgDefault = findViewById<RadioGroup>(R.id.rgDefaultSim)
        val btnUpdateBridge = findViewById<MaterialButton>(R.id.btnUpdateBridge)
        val tvUpdateHint = findViewById<TextView>(R.id.tvUpdateHint)

        findViewById<MaterialButton>(R.id.btnScanQr).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                launchQrScanner()
            } else {
                requestCameraPerm.launch(Manifest.permission.CAMERA)
            }
        }

        val refreshConnDependents: () -> Unit = {
            val mode = prefs.connectionMode
            when (mode) {
                "p2p" -> {
                    btnUpdateBridge.visibility = View.VISIBLE
                    tvUpdateHint.text = getString(R.string.hint_update_p2p)
                }
                "cf" -> {
                    btnUpdateBridge.visibility = View.GONE
                    tvUpdateHint.text = getString(R.string.hint_update_cf_auto)
                }
                else -> {
                    btnUpdateBridge.visibility = View.GONE
                    tvUpdateHint.text = getString(R.string.hint_update_switch_p2p)
                }
            }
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
        findViewById<TextView>(R.id.tvConnDragHint).apply {
            val rawHint = getString(R.string.conn_drag_hint)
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
                    android.text.style.RelativeSizeSpan(1.35f),
                    eqIdx,
                    eqIdx + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                text = span
            }
        }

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
            transitionRoot = llSettingsContent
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
            ClientDialogs.showActionMenu(this, getString(R.string.language_section_label), langLabels) { pos ->
                val tag = SetupUi.LANGUAGE_CODES[pos]
                btnLangSel.text = langLabels[pos]
                if (tag != prefs.language) {
                    prefs.language = tag
                    SetupUi.applyLanguage(tag)
                }
            }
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
            ClientDialogs.showActionMenu(this, getString(R.string.settings_incoming_calls), routingLabels) { pos ->
                val mode = routingModes[pos]
                btnRoutingSel.text = routingLabels[pos]
                prefs.routingMode = mode
                ClientService.instance?.updateRoutingMode(mode)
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
                trackDialog(
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(getString(R.string.restart_tailscale_confirm_title))
                        .setMessage(getString(R.string.restart_tailscale_confirm_msg))
                        .setPositiveButton(R.string.btn_restart_tailscale) { _, _ ->
                            ClientService.instance?.restartServerTailscale()
                            Toast.makeText(this@MainActivity, getString(R.string.toast_restart_tailscale_sent), Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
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
                trackDialog(
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(getString(R.string.reboot_server_auth_title))
                        .setMessage(getString(R.string.reboot_server_confirm_msg))
                        .setPositiveButton(R.string.btn_reboot_server) { _, _ ->
                            if (ClientService.instance?.restartServerService() == true) {
                                Toast.makeText(this@MainActivity, getString(R.string.toast_reboot_server_sent), Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
                )
            }
        }

        // Collapsible Diagnostics & Logs cards (both collapsed by default) with fluid transitions
        val llDiagBody = findViewById<View>(R.id.llDiagnosticsBody)
        val ivDiagChev = findViewById<ImageView>(R.id.ivDiagnosticsChevron)
        findViewById<View>(R.id.llDiagnosticsHeader).setOnClickListener {
            val open = llDiagBody.visibility != View.VISIBLE
            MotionTokens.beginExpandTransition(llSettingsContent)
            llDiagBody.visibility = if (open) View.VISIBLE else View.GONE
            MotionTokens.animateChevron(ivDiagChev, open)
        }
        val tvLogBody = findViewById<View>(R.id.tvClientLog)
        val ivLogChev = findViewById<ImageView>(R.id.ivLogsChevron)
        findViewById<View>(R.id.llLogsHeader).setOnClickListener {
            val open = tvLogBody.visibility != View.VISIBLE
            MotionTokens.beginExpandTransition(llSettingsContent)
            tvLogBody.visibility = if (open) View.VISIBLE else View.GONE
            MotionTokens.animateChevron(ivLogChev, open)
        }

        findViewById<MaterialButton>(R.id.btnDiagHealthCheck).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener { showConnectionHealthCheck() }
        }

        findViewById<MaterialButton>(R.id.btnDiagIncoming).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (ClientLogic.isToneRelayCallBlocked(prefs.connectionMode, prefs.turnUrl)) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                } else if (ClientService.instance?.startDiagIncomingCall() != true) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnDiagOutgoing).apply {
            MotionTokens.attachPressSquash(this, 0.96f)
            setOnClickListener {
                if (ClientLogic.isToneRelayCallBlocked(prefs.connectionMode, prefs.turnUrl)) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                } else if (ClientService.instance?.startDiagOutgoingCall() != true) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnSupportAuthor).setOnClickListener {
            DonationDialog.show(this)
        }
        findViewById<MaterialButton>(R.id.btnLicenses).setOnClickListener {
            val isRu = resources.configuration.locales[0]?.language.equals("ru", ignoreCase = true)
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
        }
    }

    private fun refreshConnBackupStatus() {
        connController?.refresh(forceFullRebind = false)
    }

    private fun showConnectionHealthCheck() {
        ClientService.instance?.probeToneRelayAsync(force = false)
        val lines = mutableListOf<String>()
        val mode = prefs.connectionMode
        val modeTitle = TransportProfile.shortTitle(mode)
        lines.add(
            when {
                ClientService.phoneOnline -> getString(R.string.diag_health_link_ok, modeTitle)
                ClientService.connected -> getString(R.string.diag_health_link_wait, modeTitle)
                else -> getString(R.string.diag_health_link_off, modeTitle)
            }
        )
        lines.add(
            when {
                mode == "p2p" -> getString(R.string.diag_health_calls_p2p)
                mode == "cf" || mode == "vps" -> getString(R.string.diag_health_calls_relay, modeTitle)
                ClientLogic.isToneRelayCallBlocked(mode, prefs.turnUrl) -> getString(R.string.diag_health_calls_turn_missing)
                else -> getString(R.string.diag_health_calls_turn_ok)
            }
        )
        val t = ClientService.lastTelemetry
        lines.add(
            when {
                !ClientService.phoneOnline || t == null || !t.has("priv_audio_ready") ->
                    getString(R.string.diag_health_audio_unknown)
                t.optBoolean("priv_audio_ready") ->
                    getString(R.string.diag_health_audio_ok)
                else ->
                    getString(R.string.diag_health_audio_missing)
            }
        )
        if (ClientService.phoneOnline && t != null && t.has("battery_pct")) {
            val pct = t.optInt("battery_pct")
            val temp = t.optDouble("battery_temp_c", 0.0)
            val chargeMode = t.optString("charge_limit_mode").trim()
            val paused = t.optBoolean("charge_limit_paused", false)
            val ma = if (t.has("battery_current_ma") && !t.isNull("battery_current_ma")) " (${t.optInt("battery_current_ma")} mA)" else ""
            val modeText = when {
                paused && chargeMode == "discharge" -> getString(R.string.charge_status_discharge, ma)
                paused && chargeMode == "idle" -> getString(R.string.charge_status_idle, ma)
                t.optBoolean("is_charging") -> getString(R.string.charge_status_charging, ma)
                else -> "${String.format(Locale.US, "%.1f", temp)}°C"
            }
            val icon = if (pct <= 15 || temp >= 42.0) "!" else "✓"
            lines.add(getString(R.string.diag_health_power_fmt, icon, pct, modeText))
        }
        val missingPerms = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missingPerms.add("Mic")
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add("Notifications")
        }
        lines.add(
            if (missingPerms.isEmpty()) getString(R.string.diag_health_perms_ok)
            else getString(R.string.diag_health_perms_missing, missingPerms.joinToString(", "))
        )
        val cOk = ClientService.clientMqttProbeOk
        val cMs = ClientService.clientMqttProbeMs
        if (cOk != null) {
            val probeLabel = if (cOk && cMs > 0L) "${cMs} ms" else getString(R.string.conn_relay_probe_err)
            lines.add(getString(R.string.diag_health_probe_fmt, probeLabel))
        }
        trackDialog(
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.diag_health_title))
                .setMessage(lines.joinToString("\n\n"))
                .setPositiveButton(getString(R.string.btn_close), null)
                .show()
        )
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
        val baseTitle = getString(R.string.sw_server_charge_limit)
        val t = ClientService.lastTelemetry
        val chargeMode = t?.optString("charge_limit_mode")?.trim().orEmpty()
        val chargePaused = t?.optBoolean("charge_limit_paused", false) == true
        val isCharging = t?.optBoolean("is_charging", false) == true
        val statusRes = when {
            !prefs.serverChargeLimitEnabled || t == null -> null
            chargePaused && chargeMode == "discharge" -> R.string.charge_status_discharge
            chargePaused && chargeMode == "idle" -> R.string.charge_status_idle
            !chargePaused && (isCharging || chargeMode.isNotEmpty()) -> R.string.charge_status_charging
            chargeMode == "discharge" -> R.string.charge_status_discharge
            chargeMode == "idle" -> R.string.charge_status_idle
            else -> null
        }
        if (statusRes != null) {
            val ma = if (t != null && t.has("battery_current_ma") && !t.isNull("battery_current_ma")) {
                " (${t.optInt("battery_current_ma")} mA)"
            } else ""
            val suffix = getString(statusRes, ma)
            val full = "$baseTitle | $suffix"
            val span = android.text.SpannableString(full)
            val muted = ContextCompat.getColor(this, R.color.on_surface_muted)
            span.setSpan(
                android.text.style.ForegroundColorSpan(muted),
                baseTitle.length,
                full.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            span.setSpan(
                android.text.style.RelativeSizeSpan(0.86f),
                baseTitle.length,
                full.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sw.text = span
        } else {
            sw.text = baseTitle
        }
        val swOem = findViewById<MaterialSwitch>(R.id.swServerOemKiller)
        val oemName = ClientService.lastTelemetry?.optString("oem_killer_name")?.trim().orEmpty()
        if (oemName.isNotEmpty()) {
            swOem.visibility = View.VISIBLE
            swOem.text = getString(R.string.sw_server_oem_killer_named, oemName)
            val oemPending = ClientService.pendingOemKillerAction
            swOem.isEnabled = !oemPending
            swOem.alpha = if (oemPending) 0.6f else 1f
            if (!oemPending && swOem.isChecked != prefs.serverOemKillerDisabled) {
                updatingOemKillerUi = true
                swOem.isChecked = prefs.serverOemKillerDisabled
                updatingOemKillerUi = false
            }
        } else {
            swOem.visibility = View.GONE
        }
        val tvUptime = findViewById<TextView>(R.id.tvServerUptime)
        val devUp = t?.optLong("device_uptime_sec", -1L) ?: -1L
        val svcUp = t?.optLong("service_uptime_sec", -1L) ?: -1L
        if (ClientService.phoneOnline && devUp >= 0L && svcUp >= 0L) {
            val isRu = resources.configuration.locales[0]?.language.equals("ru", ignoreCase = true)
            val devModel = t?.optString("device_model")?.trim()?.takeIf { it.isNotEmpty() }
                ?: getString(R.string.server_device_fallback)
            tvUptime.text = getString(
                R.string.server_uptime_fmt,
                ClientLogic.formatUptime(svcUp, isRu),
                devModel,
                ClientLogic.formatUptime(devUp, isRu)
            )
            tvUptime.visibility = View.VISIBLE
        } else {
            tvUptime.visibility = View.GONE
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
            Toast.makeText(this, getString(R.string.toast_qr_exchanging, p.mode.uppercase()), Toast.LENGTH_SHORT).show()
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
                    res.onSuccess { g ->
                        reloadConnUi?.invoke(g.mode)
                        updatingClientEnabledUi = true
                        swEnabled.isChecked = true
                        updatingClientEnabledUi = false
                        refreshConnBackupStatus()
                        Toast.makeText(this, getString(R.string.toast_qr_paired), Toast.LENGTH_LONG).show()
                        fluidNav.selectTab(R.id.nav_call)
                    }.onFailure { err ->
                        Toast.makeText(this, err.message ?: getString(R.string.toast_qr_error), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }.onFailure { err ->
            Toast.makeText(this, err.message ?: getString(R.string.toast_qr_read_error), Toast.LENGTH_LONG).show()
        }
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
            ClientService.phoneOnline -> "${getString(R.string.status_online)} · ${TransportProfile.shortTitle(prefs.connectionMode)}"
            ClientService.connected && prefs.connectionMode == "vps" -> getString(R.string.status_vps_wait)
            ClientService.connected && prefs.connectionMode == "cf" -> getString(R.string.status_cf_wait)
            ClientService.connected && prefs.connectionMode == "mqtt" -> getString(R.string.status_mqtt_wait)
            else -> getString(R.string.status_offline)
        }
        val bat = if (enabled && t != null) {
            " · " + ClientLogic.formatBatteryBadge(
                batteryPct = t.optInt("battery_pct"),
                isCharging = t.optBoolean("is_charging"),
                chargeLimitActive = t.optBoolean("charge_limit_enabled"),
                chargePaused = t.optBoolean("charge_limit_paused")
            )
        } else ""
        val netType = if (enabled && t != null) {
            t.optString("net_type").trim().ifBlank { if (t.optBoolean("wifi_connected")) "Wi-Fi" else "" }
        } else ""
        val net = if (netType.isNotEmpty()) " · $netType" else ""
        findViewById<TextView>(R.id.tvHeaderStatus).text = "$status$bat$net"
        findViewById<TextView>(R.id.tvHeaderSims).text = prefs.activeSimSlots.joinToString("  |  ") { prefs.formatSimShort(it) }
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
                        onClick = { s -> smsSimSlot = s; refreshSmsThreads() }
                    )
                }
                if (effSlot == shownSlot) {
                    findViewById<View>(R.id.rvSmsThreads).visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
                    findViewById<TextView>(R.id.tvSmsEmpty).visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                    smsAdapter.update(items)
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
        runDb {
            val rows = db.searchContacts(q)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    contactsAdapter.update(rows)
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
        runDb {
            val slots = ClientLogic.mergeSimSlots(activeSlots, db.listCallSimSlots())
            val effSim = reqSim?.takeIf { it in slots }
            val rawRows = db.listCallsFiltered(effSim, fltMissed)
            val rows = if (query.isEmpty()) rawRows else rawRows.filter { r ->
                r.optString("contact_name").lowercase(Locale.getDefault()).contains(query) ||
                    r.optString("remote_number").lowercase(Locale.getDefault()).contains(query)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (reqSim != null && reqSim !in slots) historyFilterSim = null
                renderHistoryFilters(slots, historyFilterSim, historyMissedOnly)
                if (effSim == historyFilterSim && fltMissed == historyMissedOnly) {
                    historyAdapter.updateWithHeaders(rows)
                    val showEmpty = rows.isEmpty()
                    findViewById<View>(R.id.rvHistory).visibility = if (showEmpty) View.GONE else View.VISIBLE
                    findViewById<View>(R.id.llHistoryEmpty).visibility = if (showEmpty) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun renderHistoryFilters(slots: List<Int>, activeSim: Int?, missedOnly: Boolean) {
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
            historyFilterSim = null; historyMissedOnly = false; refreshHistory()
        }
        for (slot in slots) {
            val (fg, bg) = simColors(slot)
            addChip("SIM ${slot + 1}", activeSim == slot, fg, bg, false) {
                historyFilterSim = slot; historyMissedOnly = false; refreshHistory()
            }
        }
        addChip(getString(R.string.filter_missed), missedOnly, R.color.on_primary_container, R.color.primary_container, true) {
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
        activeDialog?.dismiss()
        activeDialog = null
        callBannerHandler.removeCallbacks(callBannerTick)
        ClientService.removeEventListener(serviceEventListener)
        if (ClientService.onLog === logListener) ClientService.onLog = null
        logListener = null
        dbExec.shutdown()
        super.onDestroy()
    }
}
