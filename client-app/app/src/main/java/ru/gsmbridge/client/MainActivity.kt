package ru.gsmbridge.client

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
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
import androidx.activity.result.contract.ActivityResultContracts
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONObject
import ru.gsmbridge.shared.SetupUi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var db: ClientDb
    private lateinit var prefs: ClientPrefs
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var swEnabled: MaterialSwitch
    private lateinit var smsAdapter: SimpleRowAdapter
    private lateinit var contactsAdapter: SimpleRowAdapter
    private lateinit var historyAdapter: HistoryAdapter

    private lateinit var dialSimSlot: IntBox
    private var smsSimSlot = 0
    private var historyFilterSim: Int? = null
    private var historyMissedOnly = false
    private var lastDefaultSimUiKey = ""
    private var lastDialSimUiKey = ""
    private var lastSmsTabsUiKey = ""
    private var updatingDefaultSimUi = false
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
    private var reloadConnUi: (() -> Unit)? = null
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
                "connection", "telemetry" -> { refreshHeader(); refreshSimButtons(); updateController.refreshUpdateVersions() }
                "ota_done" -> updateController.onOtaDone()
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
                    bottomNav.selectedItemId = R.id.nav_settings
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

        findViewById<ImageButton>(R.id.btnHeaderSync).setOnClickListener {
            ClientService.instance?.requestSync()
            Toast.makeText(this, getString(R.string.toast_syncing), Toast.LENGTH_SHORT).show()
        }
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

        if (prefs.isConfigured()) {
            if (prefs.clientEnabled && ClientService.instance == null) {
                ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java))
            }
            bottomNav.selectedItemId = when (intent.getStringExtra("open_tab")) {
                "history" -> R.id.nav_history
                "settings" -> R.id.nav_settings
                else -> R.id.nav_call
            }
        } else {
            bottomNav.selectedItemId = R.id.nav_settings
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.getStringExtra("open_tab")) {
            "history" -> {
                bottomNav.selectedItemId = R.id.nav_history
                refreshHistory()
            }
            "settings" -> bottomNav.selectedItemId = R.id.nav_settings
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSmsThreads()
        updateSmsNavBadge()
        refreshHistory()
        refreshActiveCallBanner()
        updateController.refreshUpdateVersions()
    }

    override fun onPause() {
        callBannerHandler.removeCallbacks(callBannerTick)
        super.onPause()
    }

    private fun refreshActiveCallBanner() {
        val banner = findViewById<View>(R.id.llActiveCallBanner)
        val st = ClientService.activeCallState
        callBannerHandler.removeCallbacks(callBannerTick)
        if (st == "idle") {
            banner.visibility = View.GONE
            return
        }
        val caller = ClientService.callCallerName(this)
        val effectiveState = if (ClientService.activeCallHeld && st == "active") "holding" else st
        val stateLabel = ClientService.formatCallState(this, effectiveState, ClientService.effectiveCallConnectedBaseMs())
        findViewById<TextView>(R.id.tvActiveCallBanner).text = getString(R.string.active_call_banner_fmt, caller, stateLabel)
        banner.visibility = View.VISIBLE
        callBannerHandler.postDelayed(callBannerTick, 1000)
    }

    private fun setupBottomNav() {
        bottomNav = findViewById(R.id.bottomNav)
        val panels = mapOf(
            R.id.nav_call to findViewById<View>(R.id.panelCall),
            R.id.nav_sms to findViewById<View>(R.id.panelSms),
            R.id.nav_contacts to findViewById<View>(R.id.panelContacts),
            R.id.nav_history to findViewById<View>(R.id.panelHistory),
            R.id.nav_settings to findViewById<View>(R.id.panelSettings)
        )
        bottomNav.setOnItemSelectedListener { item ->
            panels.forEach { (id, v) -> v.visibility = if (id == item.itemId) View.VISIBLE else View.GONE }
            if (item.itemId == R.id.nav_sms) refreshSmsThreads()
            if (item.itemId == R.id.nav_history) refreshHistory()
            true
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
            setOnClickListener {
                val s = et.text.toString()
                if (s.isNotEmpty()) et.setText(s.dropLast(1)).also { et.setSelection(et.text.length) }
            }
            setOnLongClickListener { et.setText(""); true }
        }
        findViewById<MaterialButton>(R.id.btnDial).setOnClickListener {
            val num = ClientLogic.normalizeDialNumber(et.text.toString())
            if (num.isNotEmpty()) {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(num, dialSimSlot.v) != true) {
                    Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            }
        }
        findViewById<MaterialButton>(R.id.btnOpenUssd).setOnClickListener { showUssdSheet() }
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
        findViewById<FloatingActionButton>(R.id.fabNewSms).setOnClickListener { showNewSmsDialog() }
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
                bottomNav.selectedItemId = R.id.nav_call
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
        findViewById<FloatingActionButton>(R.id.fabAddContact).setOnClickListener { showAddContactDialog() }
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
                bottomNav.selectedItemId = R.id.nav_call
            },
            onLongPress = { item -> showHistoryActions(item) }
        )
        findViewById<RecyclerView>(R.id.rvHistory).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = historyAdapter
        }
    }

    private fun showHistoryActions(item: JSONObject) {
        val remote = item.optString("remote_number")
        val rawSlot = item.optInt("sim_slot", 0)
        val slot = ClientLogic.resolveSelectedSim(rawSlot, prefs.activeSimSlots)
        val callId = item.optString("call_id")
        dbExec.execute {
            val existing = db.lookupContact(remote)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val contactActionLabel = getString(if (existing != null) R.string.contact_action_edit else R.string.contact_action_create)
                val actions = arrayOf(
                    getString(R.string.history_action_call, slot + 1),
                    getString(R.string.history_action_sms, slot + 1),
                    contactActionLabel,
                    getString(R.string.history_action_copy),
                    getString(R.string.history_action_delete)
                )
                AlertDialog.Builder(this)
                    .setTitle(existing?.optString("display_name")?.takeIf { it.isNotBlank() } ?: ClientLogic.optCleanString(item, "contact_name") ?: remote)
                    .setItems(actions) { _, which ->
                        when (which) {
                            0 -> {
                                if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(remote, slot) != true) {
                                    Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                                }
                            }
                            1 -> openSmsThread(slot, remote)
                            2 -> if (existing != null) {
                                showContactEditorDialog(
                                    existingId = existing.optString("contact_id"),
                                    initialName = existing.optString("display_name"),
                                    initialPhone = existing.optString("phone_display").ifBlank { remote },
                                    lockPhone = true
                                )
                            } else {
                                showContactEditorDialog(
                                    existingId = null,
                                    initialName = "",
                                    initialPhone = remote,
                                    lockPhone = false
                                )
                            }
                            3 -> {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Phone", remote))
                                Toast.makeText(this, getString(R.string.toast_copied_val, remote), Toast.LENGTH_SHORT).show()
                            }
                            4 -> {
                                dbExec.execute {
                                    db.deleteCall(callId)
                                    runOnUiThread {
                                        if (!isFinishing && !isDestroyed) refreshHistory()
                                    }
                                }
                            }
                        }
                    }
                    .show()
            }
        }
    }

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
        val loadConnFields = {
            etBroker.setText(prefs.mqttBrokerUrl)
            etTurnUrl.setText(prefs.turnUrl)
            etTurnUser.setText(prefs.turnUser)
            etTurnPass.setText(prefs.turnPass)
            when (prefs.connectionMode) {
                "vps" -> {
                    tilAddr.visibility = View.VISIBLE
                    llMqtt.visibility = View.GONE
                    etAddr.hint = "https://example.com"
                    etAddr.setText(prefs.vpsUrl)
                    etTok.setText(prefs.vpsToken)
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
            when (prefs.connectionMode) {
                "vps" -> R.id.rbConnVps
                "mqtt" -> R.id.rbConnMqtt
                "cf" -> R.id.rbConnCf
                else -> R.id.rbConnP2p
            }
        ).isChecked = true
        loadConnFields()
        rgConn.setOnCheckedChangeListener { _, checkedId ->
            prefs.connectionMode = when (checkedId) {
                R.id.rbConnVps -> "vps"
                R.id.rbConnMqtt -> "mqtt"
                R.id.rbConnCf -> "cf"
                else -> "p2p"
            }
            loadConnFields()
        }
        refreshDefaultSimOptions()

        findViewById<MaterialButton>(R.id.btnConnect).setOnClickListener {
            val addr = etAddr.text.toString().trim()
            val tok = etTok.text.toString().trim()
            when (prefs.connectionMode) {
                "vps" -> {
                    if (addr.isEmpty()) { etAddr.error = getString(R.string.err_enter_addr); return@setOnClickListener }
                    if (tok.isEmpty()) { etTok.error = getString(R.string.err_enter_token); return@setOnClickListener }
                    prefs.vpsUrl = addr
                    prefs.vpsToken = tok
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
            prefs.clientEnabled = true
            val wasEnabled = swEnabled.isChecked
            swEnabled.isChecked = true
            if (wasEnabled) {
                ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java).setAction("RECONNECT"))
            }
            Toast.makeText(this, getString(R.string.toast_saved_connecting), Toast.LENGTH_SHORT).show()
            bottomNav.selectedItemId = R.id.nav_call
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

        findViewById<MaterialButton>(R.id.btnSupportAuthor).setOnClickListener {
            DonationDialog.show(this)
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
            if (p.mode == "vps") {
                prefs.connectionMode = "vps"
                prefs.vpsUrl = p.addr
                findViewById<RadioButton>(R.id.rbConnVps).isChecked = true
                reloadConnUi?.invoke()
                Toast.makeText(this, getString(R.string.toast_vps_qr_saved), Toast.LENGTH_LONG).show()
                findViewById<EditText>(R.id.etClientToken).requestFocus()
                return@onSuccess
            }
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
                            else -> {
                                prefs.redmiAddr = g.addr.ifBlank { p.addr }
                                prefs.token = g.token
                            }
                        }
                        findViewById<RadioButton>(
                            when (g.mode) {
                                "mqtt" -> R.id.rbConnMqtt
                                "cf" -> R.id.rbConnCf
                                else -> R.id.rbConnP2p
                            }
                        ).isChecked = true
                        reloadConnUi?.invoke()
                        prefs.clientEnabled = true
                        val wasEnabled = swEnabled.isChecked
                        swEnabled.isChecked = true
                        if (wasEnabled) {
                            ContextCompat.startForegroundService(this, Intent(this, ClientService::class.java).setAction("RECONNECT"))
                        }
                        Toast.makeText(this, getString(R.string.toast_qr_paired), Toast.LENGTH_LONG).show()
                        bottomNav.selectedItemId = R.id.nav_call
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
        val wifi = if (enabled && t != null && t.optBoolean("wifi_connected")) " · Wi-Fi" else ""
        findViewById<TextView>(R.id.tvHeaderStatus).text = "$status$bat$wifi"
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

    private fun refreshSmsThreads() {
        val requestedSlot = smsSimSlot
        val activeSlots = prefs.activeSimSlots
        dbExec.execute {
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
        dbExec.execute {
            val total = db.countUnreadSms(null)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) applySmsBadge(total)
            }
        }
    }

    private fun applySmsBadge(total: Int) {
        val badge = bottomNav.getOrCreateBadge(R.id.nav_sms)
        badge.backgroundColor = ContextCompat.getColor(this, R.color.primary)
        badge.badgeTextColor = ContextCompat.getColor(this, R.color.on_primary)
        badge.isVisible = total > 0
        badge.number = total
    }

    private fun refreshContacts(q: String) {
        dbExec.execute {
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
        dbExec.execute {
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

    private fun showAddContactDialog() = showContactEditorDialog(
        existingId = null,
        initialName = "",
        initialPhone = "",
        lockPhone = false
    )

    private fun showContactEditorDialog(
        existingId: String?,
        initialName: String,
        initialPhone: String,
        lockPhone: Boolean
    ) {
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (10 * d).toInt(), (20 * d).toInt(), 0)
        }
        val etName = EditText(this).apply {
            hint = getString(R.string.contact_hint_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(initialName)
            setSelection(text.length)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
        }
        val etPhone = EditText(this).apply {
            hint = getString(R.string.contact_hint_phone)
            inputType = InputType.TYPE_CLASS_PHONE
            setText(initialPhone)
            isEnabled = !lockPhone
            setTextColor(ContextCompat.getColor(this@MainActivity, if (lockPhone) R.color.on_surface_muted else R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
        }
        box.addView(etName)
        box.addView(etPhone)
        AlertDialog.Builder(this)
            .setTitle(getString(if (existingId != null) R.string.contact_edit_title else R.string.contact_new_title))
            .setView(box)
            .setPositiveButton(getString(R.string.btn_save)) { _, _ ->
                val name = etName.text.toString().trim()
                val phone = if (lockPhone) initialPhone.trim() else ClientLogic.normalizePhone(etPhone.text.toString())
                if (name.isEmpty() || phone.isEmpty()) {
                    Toast.makeText(this, getString(R.string.toast_fill_name_phone), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                dbExec.execute {
                    if (existingId != null) {
                        db.updateContactName(existingId, name)
                        ClientService.instance?.upsertContactOnServer(name, phone, existingId)
                    } else {
                        db.addLocalContact(name, phone)
                        ClientService.instance?.upsertContactOnServer(name, phone)
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            refreshContacts(findViewById<EditText>(R.id.etContactSearch).text.toString())
                            refreshHistory()
                            refreshSmsThreads()
                        }
                    }
                }
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun showContactActions(item: JSONObject) {
        val cid = item.optString("contact_id")
        val name = item.optString("display_name")
        val num = item.optString("phone_display")
        val actions = arrayOf(
            getString(R.string.contact_action_call),
            getString(R.string.contact_action_sms),
            getString(R.string.contact_action_edit),
            getString(R.string.contact_action_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(name.ifBlank { num })
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        val slot = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
                        if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(num, slot) != true) {
                            Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                        }
                    }
                    1 -> openSmsThread(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots), num)
                    2 -> showContactEditorDialog(
                        existingId = cid,
                        initialName = name,
                        initialPhone = num,
                        lockPhone = true
                    )
                    3 -> {
                        AlertDialog.Builder(this)
                            .setTitle(getString(R.string.contact_delete_title))
                            .setMessage(getString(R.string.contact_delete_msg, name, num))
                            .setPositiveButton(getString(R.string.btn_delete)) { _, _ ->
                                dbExec.execute {
                                    db.deleteContact(cid)
                                    runOnUiThread {
                                        if (!isFinishing && !isDestroyed) {
                                            refreshContacts(findViewById<EditText>(R.id.etContactSearch).text.toString())
                                            refreshHistory()
                                            refreshSmsThreads()
                                        }
                                    }
                                }
                            }
                            .setNegativeButton(getString(R.string.btn_cancel), null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showNewSmsDialog() {
        val et = EditText(this).apply {
            hint = getString(R.string.sms_new_hint)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.sms_new_title, prefs.formatSimShort(smsSimSlot)))
            .setView(et)
            .setPositiveButton(getString(R.string.btn_open_chat)) { _, _ ->
                val addr = ClientLogic.normalizeSmsAddress(et.text.toString())
                if (addr.isNotEmpty()) openSmsThread(smsSimSlot, addr)
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun showUssdSheet() {
        val dlg = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.surface))
            setPadding(40, 32, 40, 48)
        }
        val title = TextView(this).apply {
            text = "USSD (${prefs.formatSimShort(dialSimSlot.v)})"
            textSize = 17f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
        }
        val et = EditText(this).apply {
            hint = "*100#"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
        }
        val tvHistory = TextView(this).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_muted))
            setPadding(0, 20, 0, 0)
            text = getString(R.string.ussd_loading)
        }
        dbExec.execute {
            val formatted = db.listUssd(6).joinToString("\n\n") { u ->
                val resp = u.optString("response").takeIf { it.isNotBlank() && it != "null" } ?: u.optString("status")
                "${u.optString("code")} [SIM ${u.optInt("sim_slot") + 1}]: $resp"
            }.ifBlank { getString(R.string.ussd_empty) }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && dlg.isShowing) tvHistory.text = formatted
            }
        }
        val btn = MaterialButton(this).apply {
            text = getString(R.string.ussd_run)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_primary))
            backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.primary)
            setOnClickListener {
                val code = et.text.toString().trim()
                if (code.isNotEmpty()) {
                    if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance == null) {
                        Toast.makeText(this@MainActivity, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    ClientService.instance?.sendUssd(code, dialSimSlot.v)
                    Toast.makeText(this@MainActivity, getString(R.string.ussd_sent, code), Toast.LENGTH_SHORT).show()
                    dlg.dismiss()
                }
            }
        }
        root.addView(title); root.addView(et); root.addView(btn); root.addView(tvHistory)
        dlg.setContentView(root)
        dlg.show()
    }

    override fun onDestroy() {
        callBannerHandler.removeCallbacks(callBannerTick)
        ClientService.removeEventListener(serviceEventListener)
        ClientService.onLog = null
        dbExec.shutdown()
        super.onDestroy()
    }
}
