package ru.gsmbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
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
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch
import ru.gsmbridge.shared.SetupUi

class MainActivity : AppCompatActivity() {

    private lateinit var config: BridgeConfig
    private lateinit var tvStatus: TextView
    private lateinit var tvPairInfo: TextView
    private lateinit var tvLog: TextView
    private lateinit var etServerUrl: EditText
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
    private lateinit var tilVpsUrl: View
    private lateinit var llMqttSettings: View
    private lateinit var llCfSettings: View

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        config = BridgeConfig(this)
        tvStatus = findViewById(R.id.tvStatus)
        tvPairInfo = findViewById(R.id.tvPairInfo)
        tvLog = findViewById(R.id.tvLog)
        etServerUrl = findViewById(R.id.etServerUrl)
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
        tilVpsUrl = findViewById(R.id.tilVpsUrl)
        llMqttSettings = findViewById(R.id.llMqttSettings)
        llCfSettings = findViewById(R.id.llCfSettings)

        etServerUrl.setText(config.serverBaseUrl)
        etToken.setText(config.bearerToken)
        etMqttBroker.setText(config.mqttBrokerUrl)
        etTurnUrl.setText(config.turnUrl)
        etTurnUser.setText(config.turnUser)
        etTurnPass.setText(config.turnPass)
        etCfWorkerUrl.setText(config.cfWorkerUrl)
        etCfPhoneToken.setText(config.cfPhoneToken)
        when (config.mode) {
            "vps" -> rbVps.isChecked = true
            "mqtt" -> rbMqtt.isChecked = true
            "cf" -> rbCf.isChecked = true
            else -> rbP2p.isChecked = true
        }
        updateModeVisibility()

        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, checkedId ->
            config.mode = when (checkedId) {
                R.id.rbVps -> "vps"
                R.id.rbMqtt -> "mqtt"
                R.id.rbCf -> "cf"
                else -> "p2p"
            }
            updateModeVisibility()
            refreshPairInfo()
        }

        findViewById<Button>(R.id.btnCfGenToken).setOnClickListener {
            val sec = BridgeConfig.generateToken()
            etCfPhoneToken.setText(sec)
            config.cfPhoneToken = sec
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Tone CF PHONE_TOKEN", sec))
            Toast.makeText(this, getString(R.string.toast_cf_token_copied), Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnCfHelp).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.cf_help_title))
                .setMessage(getString(R.string.cf_help_msg))
                .setPositiveButton(getString(R.string.btn_ok), null)
                .show()
        }

        findViewById<Button>(R.id.btnShowQr).setOnClickListener {
            saveFormFields()
            showPairQrDialog()
        }

        findViewById<Button>(R.id.btnCopyPair).setOnClickListener {
            saveFormFields()
            val text = when (config.mode) {
                "mqtt" -> "MODE: MQTT+E2E\nTOKEN: ${config.bearerToken}" +
                    (if (config.mqttBrokerUrl.isNotBlank()) "\nBROKER: ${config.mqttBrokerUrl}" else "") +
                    (if (config.turnUrl.isNotBlank()) {
                        "\nTURN: ${config.turnUrl}" +
                            (if (config.turnUser.isNotBlank()) "\nTURN_USER: ${config.turnUser}" else "") +
                            (if (config.turnPass.isNotBlank()) "\nTURN_PASS: ${config.turnPass}" else "")
                    } else "")
                "vps" -> "MODE: VPS\nURL: ${config.serverBaseUrl}"
                "cf" -> "MODE: CLOUDFLARE\nURL: ${config.cfWorkerUrl}\n(Pair client via one-time QR)"
                else -> {
                    val ip = BridgeConfig.detectTailscaleIp()
                    if (ip == null) {
                        Toast.makeText(this, getString(R.string.toast_tailscale_missing), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    "IP: $ip:${config.p2pPort}\nTOKEN: ${config.bearerToken}"
                }
            }
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Tone Server Pair", text))
            Toast.makeText(this, getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
        }

        if (!config.setupCompleted) {
            startActivity(Intent(this, SetupActivity::class.java))
        } else {
            requestRuntimePermissions()
        }

        BridgeService.onLog = { line -> appendLogSafe(line) }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            saveFormFields()
            val startOrRestart = {
                config.serviceEnabled = true
                if (BridgeService.isRunning) {
                    stopService(Intent(this, BridgeService::class.java))
                }
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
                refreshPairInfo()
                refreshStatus()
            }
            if (BridgeService.isRunning && BridgeInCallService.currentCall != null) {
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.active_call_title))
                    .setMessage(getString(R.string.active_call_msg))
                    .setPositiveButton(getString(R.string.btn_restart)) { _, _ -> startOrRestart() }
                    .setNegativeButton(getString(R.string.btn_cancel), null)
                    .show()
            } else {
                startOrRestart()
            }
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            config.serviceEnabled = false
            stopService(Intent(this, BridgeService::class.java))
            refreshStatus()
        }

        findViewById<Button>(R.id.btnSyncNow).setOnClickListener {
            if (!BridgeService.isRunning) {
                Toast.makeText(this, getString(R.string.toast_start_first), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_SYNC_NOW))
        }

        findViewById<Button>(R.id.btnTestRx).setOnClickListener {
            tvLog.append("=== RX test (3s)... ===\n")
            Thread { CallAudioSelfTest.runRxSelfTest { l -> appendLogSafe(l) } }.start()
        }

        findViewById<Button>(R.id.btnTestTx).setOnClickListener {
            tvLog.append("=== TX test (48k stereo -> TELEPHONY_TX)... ===\n")
            Thread { CallAudioSelfTest.runTxSelfTest(this) { l -> appendLogSafe(l) } }.start()
        }

        findViewById<MaterialSwitch>(R.id.swHwDlMute).apply {
            isChecked = config.hwDlMuteEnabled
            setOnCheckedChangeListener { _, checked ->
                config.hwDlMuteEnabled = checked
                if (!checked) {
                    BridgeInCallService.resetHalMutes(this@MainActivity)
                    if (BridgeInCallService.currentCall != null) {
                        BridgeInCallService.instance?.setPhoneMicMuted(false)
                    }
                    tvLog.append("HAL DL/UL_Mute disabled (reset to 0)\n")
                } else {
                    if (BridgeInCallService.currentCall != null && config.routingMode != "phone_and_pc") {
                        runCatching {
                            val am = getSystemService(AUDIO_SERVICE) as AudioManager
                            am.setParameters("Set_SpeechCall_DL_Mute=1")
                            am.setParameters("Set_SpeechCall_UL_Mute=1")
                        }
                        BridgeInCallService.instance?.setPhoneMicMuted(true)
                    }
                    tvLog.append("HAL DL/UL_Mute enabled\n")
                }
            }
        }

        findViewById<Button>(R.id.btnTestSilentRx).setOnClickListener {
            tvLog.append("=== Silence test (DL_Mute=0 vs DL_Mute=1)... ===\n")
            Thread { CallAudioSelfTest.runSilentRxCheck(this) { l -> appendLogSafe(l) } }.start()
        }

        findViewById<Button>(R.id.btnOpenSetup).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }

        findViewById<MaterialSwitch>(R.id.swChargeLimit).apply {
            isChecked = config.chargeLimitEnabled
            setOnCheckedChangeListener { _, checked ->
                config.chargeLimitEnabled = checked
                if (checked) BridgeService.resetChargeLimitSupport()
                tvLog.append("Charge limit 60-80%: ${if (checked) "enabled (applies on next cycle)" else "disabled"}\n")
                if (!checked) {
                    Thread {
                        val (ok, detail) = RootHelper.setChargingEnabled(true)
                        if (ok) appendLogSafe("Charging enabled: $detail")
                    }.start()
                }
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

        refreshPairInfo()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun selectedMode(): String = when {
        rbVps.isChecked -> "vps"
        rbMqtt.isChecked -> "mqtt"
        rbCf.isChecked -> "cf"
        else -> "p2p"
    }

    private fun saveFormFields() {
        config.mode = selectedMode()
        config.serverBaseUrl = etServerUrl.text.toString()
        val tok = etToken.text.toString().trim()
        if (tok.isNotEmpty()) config.bearerToken = tok
        config.mqttBrokerUrl = etMqttBroker.text.toString()
        config.turnUrl = etTurnUrl.text.toString()
        config.turnUser = etTurnUser.text.toString()
        config.turnPass = etTurnPass.text.toString()
        config.cfWorkerUrl = etCfWorkerUrl.text.toString()
        config.cfPhoneToken = etCfPhoneToken.text.toString()
    }

    private fun updateModeVisibility() {
        val m = selectedMode()
        tilVpsUrl.visibility = if (m == "vps") View.VISIBLE else View.GONE
        llMqttSettings.visibility = if (m == "mqtt") View.VISIBLE else View.GONE
        llCfSettings.visibility = if (m == "cf") View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btnCopyPair).text = when (m) {
            "mqtt" -> getString(R.string.btn_copy_mqtt)
            "cf" -> getString(R.string.btn_copy_cf)
            "vps" -> getString(R.string.btn_copy_vps)
            else -> getString(R.string.btn_copy_p2p)
        }
    }

    private fun pairPreconditionError(): String? {
        if (config.mode == "vps") return null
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
            if (!BridgeService.wssConnected || BridgeService.activeCfClientToken.isBlank()) {
                return getString(R.string.pair_err_cf_offline)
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

        var timer: CountDownTimer? = null
        var dlgRef: AlertDialog? = null
        val refreshQr: () -> Unit = {
            val needsPair = config.mode != "vps"
            val activeSvc = BridgeService.instance
            val err = pairPreconditionError()
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                dlgRef?.dismiss()
            } else {
                val ip = if (config.mode == "p2p") BridgeConfig.detectTailscaleIp() else null
                timer?.cancel()
                val p2pAddr = if (ip != null) "$ip:${config.p2pPort}" else ""
                val pairKey = if (needsPair) activeSvc!!.startPairSession(config.mode).first else ""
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
                timer = object : CountDownTimer(PairQr.QR_TTL_MS, 1000L) {
                    override fun onTick(ms: Long) {
                        val s = (ms / 1000L).toInt()
                        tvTimer.text = getString(R.string.pair_timer_left, s / 60, s % 60)
                        tvTimer.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                    }
                    override fun onFinish() {
                        tvTimer.text = getString(R.string.pair_timer_expired)
                        tvTimer.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.danger))
                    }
                }.start()
            }
        }

        refreshQr()
        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.pair_dialog_title))
            .setView(box)
            .setPositiveButton(getString(R.string.btn_close), null)
            .setNeutralButton(getString(R.string.btn_refresh_qr), null)
            .setNegativeButton(getString(R.string.btn_rotate_key), null)
            .create()
        dlgRef = dlg
        BridgeService.onPairRedeemed = {
            runOnUiThread {
                timer?.cancel()
                if (!isFinishing && !isDestroyed && dlg.isShowing) {
                    tvTimer.text = getString(R.string.pair_redeemed)
                    tvTimer.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                }
            }
        }
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { refreshQr() }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                val newToken = BridgeConfig.generateToken()
                config.bearerToken = newToken
                etToken.setText(newToken)
                refreshPairInfo()
                if (BridgeService.isRunning) {
                    stopService(Intent(this, BridgeService::class.java))
                    ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
                }
                Toast.makeText(this, getString(R.string.toast_key_rotated), Toast.LENGTH_SHORT).show()
                dlg.dismiss()
            }
        }
        dlg.setOnDismissListener {
            timer?.cancel()
            BridgeService.onPairRedeemed = null
        }
        dlg.show()
    }

    private fun refreshPairInfo() {
        tvPairInfo.text = when (config.mode) {
            "mqtt" -> getString(R.string.pair_info_mqtt, config.mqttBrokerUrl.ifBlank { "EMQX + HiveMQ" }, config.bearerToken.takeLast(6))
            "cf" -> getString(R.string.pair_info_cf, config.cfWorkerUrl.ifBlank { getString(R.string.not_set) }, config.bearerToken.takeLast(6))
            "vps" -> getString(R.string.pair_info_vps, config.serverBaseUrl.ifBlank { getString(R.string.not_set) }, config.bearerToken.takeLast(6))
            else -> {
                val ip = BridgeConfig.detectTailscaleIp() ?: getString(R.string.ip_not_found)
                getString(R.string.pair_info_p2p, ip, config.p2pPort, config.bearerToken)
            }
        }
    }

    private fun refreshStatus() {
        val sims = DualSimManager(this).getActiveSubscriptions().size
        val capOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAPTURE_AUDIO_OUTPUT) == PackageManager.PERMISSION_GRANTED
        val routeOk = ContextCompat.checkSelfPermission(this, "android.permission.MODIFY_AUDIO_ROUTING") == PackageManager.PERMISSION_GRANTED
        val rom = ru.gsmbridge.shared.SharedHelpers.detectRomFamily()
        val hal = if (ru.gsmbridge.shared.SharedHelpers.isMediaTekHal()) "MTK HAL" else "AOSP Audio"
        val no = getString(R.string.status_no)
        tvStatus.text = getString(
            R.string.status_line,
            config.mode.uppercase(),
            if (BridgeService.isRunning) "ON" else "OFF",
            if (BridgeService.pcOnline) getString(R.string.status_client_on) else getString(R.string.status_client_off),
            sims,
            if (capOk) "OK" else no,
            if (routeOk) "OK" else no,
            rom,
            hal
        )
    }

    private fun requestRuntimePermissions() {
        val missing = SetupActivity.requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
    }

    private fun appendLogSafe(line: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            tvLog.append(line + "\n")
            if (tvLog.length() > 12_000) tvLog.text = tvLog.text.takeLast(8_000)
            refreshStatus()
        }
    }

    override fun onDestroy() {
        BridgeService.onLog = null
        super.onDestroy()
    }
}
