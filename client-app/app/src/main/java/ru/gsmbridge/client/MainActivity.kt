package ru.gsmbridge.client

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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

    private lateinit var dialSimSlot: IntBox
    private var smsSimSlot = 0
    private var historyFilterSim: Int? = null
    private var historyMissedOnly = false
    private var lastDefaultSimUiKey = ""
    private var lastDialSimUiKey = ""
    private var lastSmsTabsUiKey = ""
    private var updatingDefaultSimUi = false
    private var updatingChargeLimitUi = false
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
                "connection", "telemetry" -> { refreshHeader(); refreshSimButtons(); refreshServerChargeLimitSwitch(); updateController.refreshUpdateVersions() }
                "update_available" -> updateController.refreshUpdateVersions()
                "ota_done" -> updateController.onOtaDone()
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
        db = ClientDb(this)
        prefs = ClientPrefs(this)
        updateController = ClientUpdateController(this, prefs)
        dialSimSlot = IntBox(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots))
        smsSimSlot = dialSimSlot.v

        if (savedInstanceState == null && (!prefs.setupCompleted || SetupActivity.needsSetup(this))) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        setupBottomNav()
        setupDialer()
        setupSms()
        setupContacts()
        setupHistory()
        setupSettings()

        swEnabled = findViewById(R.id.swClientEnabled)
        swEnabled.isChecked = prefs.clientEnabled
        swEnabled.setOnCheckedChangeListener { _, isChecked ->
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
        ClientService.onLog = { line ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                logView.append("$line\n")
                if (logView.length() > 12_000) logView.text = logView.text.takeLast(8_000)
            }
        }
        ClientService.addEventListener(serviceEventListener)

        val savedTab = savedInstanceState?.getInt("selected_tab", View.NO_ID) ?: View.NO_ID
        val openTabExtra = intent.getStringExtra("open_tab")
        if (prefs.isConfigured()) {
            if (prefs.clientEnabled && ClientService.instance == null) {
                ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java))
            }
            val initialTab = when (openTabExtra) {
                "settings" -> R.id.nav_settings
                null -> if (savedTab != View.NO_ID) savedTab else R.id.nav_call
                else -> R.id.nav_call
            }
            fluidNav.selectTab(initialTab, animate = false, notify = true)
        } else {
            val initialTab = if (openTabExtra == null && savedTab != View.NO_ID) savedTab else R.id.nav_settings
            fluidNav.selectTab(initialTab, animate = false, notify = true)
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
        updateController.refreshUpdateVersions()
        showPendingUssdPopup()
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

    private fun setDialpadOpen(open: Boolean, animate: Boolean = true) {
        if (dialpadOpen == open) return
        dialpadOpen = open
        val sheet = findViewById<View>(R.id.llDialpadSheet)
        val backdrop = findViewById<View>(R.id.dialpadBackdrop)
        val fab = findViewById<View>(R.id.fabDialpad)
        val reduced = !animate || MotionTokens.isReducedMotion(this)

        sheet.animate().cancel()
        backdrop.animate().cancel()
        fab.animate().cancel()

        if (open) {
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
        MotionTokens.attachPressSquash(btnDial, 0.96f)
        btnDial.setOnClickListener {
            val num = ClientLogic.normalizeDialNumber(et.text.toString())
            if (num.isNotEmpty()) {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(num, dialSimSlot.v) != true) {
                    MotionTokens.shakeError(btnDial)
                    Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                } else {
                    setDialpadOpen(false)
                }
            } else {
                MotionTokens.shakeError(et)
            }
        }
        val btnUssd = findViewById<MaterialButton>(R.id.btnOpenUssd)
        MotionTokens.attachPressSquash(btnUssd, 0.95f)
        btnUssd.setOnClickListener { showUssdSheet() }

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
        smsAdapter = SimpleRowAdapter(this) { row, item ->
            val addr = item.optString("address")
            val name = ClientLogic.optCleanString(item, "contact_name") ?: addr
            val unread = item.optInt("unread_count", 0)
            val isUnread = unread > 0
            row.title.text = name
            row.title.setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
            row.sub.text = item.optString("last_body")
            row.sub.setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
            row.sub.setTextColor(ContextCompat.getColor(this, if (isUnread) R.color.on_surface else R.color.on_surface_muted))
            row.meta.text = fmt.format(Date(item.optLong("last_ts")))
            row.meta.setTextColor(ContextCompat.getColor(this, if (isUnread) R.color.primary else R.color.on_surface_muted))
            row.meta.setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
            row.unreadBadge.visibility = if (isUnread) View.VISIBLE else View.GONE
            if (isUnread) row.unreadBadge.text = if (unread > 99) "99+" else unread.toString()
            row.avatar.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#"
            row.root.setOnClickListener { openSmsThread(smsSimSlot, addr) }
        }
        findViewById<RecyclerView>(R.id.rvSmsThreads).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = smsAdapter
        }
        val fabSms = findViewById<FloatingActionButton>(R.id.fabNewSms)
        MotionTokens.attachPressSquash(fabSms, 0.92f)
        fabSms.setOnClickListener { showNewSmsDialog() }
    }

    private fun setupContacts() {
        contactsAdapter = SimpleRowAdapter(this) { row, item ->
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
        findViewById<EditText>(R.id.etContactSearch).addTextChangedListener(object : TextWatcher {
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
        onHistoryChanged = ::refreshHistory
    )

    private fun setupSettings() {
        val tilAddr = findViewById<View>(R.id.tilRedmiAddr)
        val llMqtt = findViewById<View>(R.id.llClientMqttSettings)
        val etAddr = findViewById<EditText>(R.id.etRedmiAddr)
        val etTok = findViewById<EditText>(R.id.etClientToken)
        val etBroker = findViewById<EditText>(R.id.etClientMqttBroker)
        val etTurnUrl = findViewById<EditText>(R.id.etClientTurnUrl)
        val etTurnUser = findViewById<EditText>(R.id.etClientTurnUser)
        val etTurnPass = findViewById<EditText>(R.id.etClientTurnPass)
        val rgConn = findViewById<RadioGroup>(R.id.rgConnMode)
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
        var selectedMode = prefs.connectionMode
        val loadConnFields: (String?) -> Unit = { overrideMode ->
            if (overrideMode != null) selectedMode = overrideMode
            etBroker.setText(prefs.mqttBrokerUrl)
            etTurnUrl.setText(prefs.turnUrl)
            etTurnUser.setText(prefs.turnUser)
            etTurnPass.setText(prefs.turnPass)
            when (selectedMode) {
                "vps" -> {
                    tilAddr.visibility = View.VISIBLE
                    llMqtt.visibility = View.GONE
                    etAddr.hint = "VPS Relay URL (https://...)"
                    etAddr.setText(prefs.vpsUrl)
                    etTok.setText(prefs.vpsE2eKey)
                    btnUpdateBridge.visibility = View.GONE
                    tvUpdateHint.text = getString(R.string.hint_update_switch_p2p)
                }
                "mqtt" -> {
                    tilAddr.visibility = View.GONE
                    llMqtt.visibility = View.VISIBLE
                    etTok.setText(prefs.mqttToken)
                    btnUpdateBridge.visibility = View.GONE
                    tvUpdateHint.text = getString(R.string.hint_update_switch_p2p)
                }
                "cf" -> {
                    tilAddr.visibility = View.VISIBLE
                    llMqtt.visibility = View.GONE
                    etAddr.hint = "Cloudflare Worker URL (https://...)"
                    etAddr.setText(prefs.cfWorkerUrl)
                    etTok.setText(prefs.cfE2eKey)
                    btnUpdateBridge.visibility = View.GONE
                    tvUpdateHint.text = getString(R.string.hint_update_cf_auto)
                }
                else -> {
                    tilAddr.visibility = View.VISIBLE
                    llMqtt.visibility = View.GONE
                    etAddr.hint = "100.x.y.z:8765"
                    etAddr.setText(prefs.redmiAddr)
                    etTok.setText(prefs.token)
                    btnUpdateBridge.visibility = View.VISIBLE
                    tvUpdateHint.text = getString(R.string.hint_update_p2p)
                }
            }
            updateController.syncModeVisibility()
        }
        reloadConnUi = loadConnFields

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
        val spLang = findViewById<Spinner>(R.id.spLanguage)
        val langLabels = listOf(getString(R.string.lang_system), getString(R.string.lang_ru), getString(R.string.lang_en))
        spLang.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, langLabels)
        spLang.setSelection(SetupUi.LANGUAGE_CODES.indexOf(prefs.language).coerceAtLeast(0))
        spLang.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var init = false
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!init) { init = true; return }
                val tag = SetupUi.LANGUAGE_CODES[pos]
                if (tag != prefs.language) {
                    prefs.language = tag
                    SetupUi.applyLanguage(tag)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        updateController.bindViews {
            pickBridgeApk.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "*/*"))
        }

        findViewById<RadioButton>(
            when (selectedMode) {
                "vps" -> R.id.rbConnVps
                "mqtt" -> R.id.rbConnMqtt
                "cf" -> R.id.rbConnCf
                else -> R.id.rbConnP2p
            }
        ).isChecked = true
        loadConnFields(null)
        rgConn.setOnCheckedChangeListener { _, checkedId ->
            selectedMode = when (checkedId) {
                R.id.rbConnVps -> "vps"
                R.id.rbConnMqtt -> "mqtt"
                R.id.rbConnCf -> "cf"
                else -> "p2p"
            }
            loadConnFields(null)
        }
        refreshDefaultSimOptions()

        findViewById<MaterialButton>(R.id.btnConnect).setOnClickListener {
            val addr = etAddr.text.toString().trim()
            val tok = etTok.text.toString().trim()
            when (selectedMode) {
                "vps" -> {
                    if (addr.isEmpty() || tok.isEmpty() || prefs.vpsToken.isBlank()) {
                        Toast.makeText(this, getString(R.string.toast_vps_scan_qr), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    prefs.vpsUrl = addr
                    prefs.vpsE2eKey = tok
                }
                "mqtt" -> {
                    if (tok.isEmpty()) { etTok.error = getString(R.string.err_enter_qr_key); return@setOnClickListener }
                    prefs.mqttToken = tok
                    prefs.mqttBrokerUrl = etBroker.text.toString()
                    prefs.turnUrl = etTurnUrl.text.toString()
                    prefs.turnUser = etTurnUser.text.toString()
                    prefs.turnPass = etTurnPass.text.toString()
                }
                "cf" -> {
                    if (addr.isEmpty() || tok.isEmpty() || prefs.cfClientToken.isBlank()) {
                        Toast.makeText(this, getString(R.string.toast_cf_scan_qr), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    prefs.cfWorkerUrl = addr
                    prefs.cfE2eKey = tok
                }
                else -> {
                    if (addr.isEmpty()) { etAddr.error = getString(R.string.err_enter_addr); return@setOnClickListener }
                    if (tok.isEmpty()) { etTok.error = getString(R.string.err_enter_token); return@setOnClickListener }
                    prefs.redmiAddr = addr
                    prefs.token = tok
                }
            }
            prefs.connectionMode = selectedMode
            prefs.clientEnabled = true
            val wasEnabled = swEnabled.isChecked
            swEnabled.isChecked = true
            if (wasEnabled) {
                ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java).setAction("RECONNECT"))
            }
            Toast.makeText(this, getString(R.string.toast_saved_connecting), Toast.LENGTH_SHORT).show()
            fluidNav.selectTab(R.id.nav_call)
        }

        rgDefault.setOnCheckedChangeListener { group, checkedId ->
            if (updatingDefaultSimUi) return@setOnCheckedChangeListener
            val slot = group.findViewById<RadioButton>(checkedId)?.tag as? Int ?: return@setOnCheckedChangeListener
            prefs.defaultSimSlot = slot
            dialSimSlot.v = slot
            refreshSimButtons()
            Toast.makeText(this, getString(R.string.toast_default_sim, slot + 1), Toast.LENGTH_SHORT).show()
        }

        val spMode = findViewById<Spinner>(R.id.spRoutingMode)
        spMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, routingLabels)
        spMode.setSelection(routingModes.indexOf(prefs.routingMode).coerceAtLeast(0))
        spMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var init = false
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!init) { init = true; return }
                val mode = routingModes[pos]
                prefs.routingMode = mode
                ClientService.instance?.updateRoutingMode(mode)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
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

    private fun refreshServerChargeLimitSwitch() {
        val sw = findViewById<MaterialSwitch>(R.id.swServerChargeLimit)
        if (sw.isChecked != prefs.serverChargeLimitEnabled) {
            updatingChargeLimitUi = true
            sw.isChecked = prefs.serverChargeLimitEnabled
            updatingChargeLimitUi = false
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
            Toast.makeText(this, getString(R.string.toast_qr_exchanging, p.mode.uppercase()), Toast.LENGTH_SHORT).show()
            Thread {
                val res = PairClaimer.claim(p)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    res.onSuccess { g ->
                        prefs.connectionMode = g.mode
                        when (g.mode) {
                            "mqtt" -> {
                                prefs.mqttToken = g.token
                                prefs.mqttBrokerUrl = g.mqttBroker.ifBlank { p.mqttBroker }
                                prefs.turnUrl = g.turnUrl
                                prefs.turnUser = g.turnUser
                                prefs.turnPass = g.turnPass
                            }
                            "cf" -> {
                                prefs.cfWorkerUrl = g.addr.ifBlank { p.addr }
                                prefs.cfE2eKey = g.token
                                prefs.cfClientToken = g.cfClientToken
                            }
                            "vps" -> {
                                prefs.vpsUrl = g.addr.ifBlank { p.addr }
                                prefs.vpsE2eKey = g.token
                                prefs.vpsToken = g.vpsClientToken.ifBlank { g.cfClientToken }
                            }
                            else -> {
                                prefs.redmiAddr = g.addr.ifBlank { p.addr }
                                prefs.token = g.token
                            }
                        }
                        findViewById<RadioButton>(
                            when (g.mode) {
                                "mqtt" -> R.id.rbConnMqtt
                                "cf" -> R.id.rbConnCf
                                "vps" -> R.id.rbConnVps
                                else -> R.id.rbConnP2p
                            }
                        ).isChecked = true
                        reloadConnUi?.invoke(g.mode)
                        prefs.clientEnabled = true
                        val wasEnabled = swEnabled.isChecked
                        swEnabled.isChecked = true
                        if (wasEnabled) {
                            ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java).setAction("RECONNECT"))
                        }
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
            ClientService.phoneOnline -> getString(R.string.status_online)
            ClientService.connected && prefs.connectionMode == "vps" -> getString(R.string.status_vps_wait)
            ClientService.connected && prefs.connectionMode == "cf" -> getString(R.string.status_cf_wait)
            ClientService.connected && prefs.connectionMode == "mqtt" -> getString(R.string.status_mqtt_wait)
            else -> getString(R.string.status_offline)
        }
        val bat = if (enabled && t != null) " · ${t.optInt("battery_pct")}%${if (t.optBoolean("is_charging")) " ⚡" else ""}" else ""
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
        val activeSlots = prefs.activeSimSlots
        runDb {
            val slots = ClientLogic.mergeSimSlots(activeSlots, db.listSmsSimSlots())
            val unreadBySlot = db.countUnreadSmsBySlot()
            val effSlot = ClientLogic.resolveSelectedSim(requestedSlot, slots)
            val items = db.listSmsThreads(effSlot)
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
                if (!isFinishing && !isDestroyed) contactsAdapter.update(rows)
            }
        }
    }

    private fun refreshHistory() {
        val reqSim = historyFilterSim
        val fltMissed = historyMissedOnly
        val activeSlots = prefs.activeSimSlots
        runDb {
            val slots = ClientLogic.mergeSimSlots(activeSlots, db.listCallSimSlots())
            val effSim = reqSim?.takeIf { it in slots }
            val rows = db.listCallsFiltered(effSim, fltMissed)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (reqSim != null && reqSim !in slots) historyFilterSim = null
                renderHistoryFilters(slots, historyFilterSim, historyMissedOnly)
                if (effSim == historyFilterSim && fltMissed == historyMissedOnly) {
                    historyAdapter.updateWithHeaders(rows)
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

    private fun showAddContactDialog() = ClientDialogs.showContactEditor(
        activity = this,
        db = db,
        dbExec = dbExec,
        existingId = null,
        initialName = "",
        initialPhone = "",
        lockPhone = false,
        onSaved = ::onContactsModified
    )

    private fun showContactActions(item: JSONObject) = ClientDialogs.showContactActions(
        activity = this,
        prefs = prefs,
        db = db,
        dbExec = dbExec,
        item = item,
        openSmsThread = ::openSmsThread,
        onContactChanged = ::onContactsModified
    )

    private fun showNewSmsDialog() = ClientDialogs.showNewSmsDialog(
        activity = this,
        prefs = prefs,
        smsSimSlot = smsSimSlot,
        openSmsThread = ::openSmsThread
    )

    private fun showUssdSheet() = ClientDialogs.showUssdDialog(
        activity = this,
        prefs = prefs,
        initialSlot = dialSimSlot.v,
        dialDraft = findViewById<EditText>(R.id.etDialNumber).text.toString().trim(),
        renderSimGrid = ::renderSimGrid,
        onSlotSelected = { slot ->
            dialSimSlot.v = slot
            refreshSimButtons()
        }
    )

    private fun showPendingUssdPopup() = ClientDialogs.showPendingUssdPopup(this, prefs)

    override fun onDestroy() {
        callBannerHandler.removeCallbacks(callBannerTick)
        ClientService.removeEventListener(serviceEventListener)
        ClientService.onLog = null
        dbExec.shutdown()
        super.onDestroy()
    }
}
