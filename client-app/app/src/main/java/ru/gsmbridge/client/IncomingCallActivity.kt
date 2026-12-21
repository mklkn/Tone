package ru.gsmbridge.client

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton

class IncomingCallActivity : AppCompatActivity() {

    private lateinit var prefs: ClientPrefs
    private lateinit var tvSim: TextView
    private lateinit var tvAvatar: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvState: TextView
    private lateinit var tvStats: TextView
    private lateinit var llActive: LinearLayout
    private lateinit var btnAnswer: MaterialButton
    private lateinit var btnMute: MaterialButton
    private lateinit var btnRoute: MaterialButton
    private lateinit var btnHold: MaterialButton
    private lateinit var btnMuteRedmi: MaterialButton
    private lateinit var tvAudioDevice: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val eventListener: (String) -> Unit = { ev ->
        runOnUiThread {
            if (ev == "call" && ClientService.activeCallState == "idle") {
                finishAndRemoveTask()
            } else {
                render()
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_incoming_call)
        prefs = ClientPrefs(this)

        tvSim = findViewById(R.id.tvCallSimBadge)
        tvAvatar = findViewById(R.id.tvCallAvatar)
        tvTitle = findViewById(R.id.tvCallTitle)
        tvSub = findViewById(R.id.tvCallSub)
        tvState = findViewById(R.id.tvCallState)
        tvStats = findViewById(R.id.tvCallRtcStats)
        llActive = findViewById(R.id.llActiveControls)
        btnAnswer = findViewById(R.id.btnCallAnswer)
        btnMute = findViewById(R.id.btnCallMute)
        btnRoute = findViewById(R.id.btnCallRoute)
        btnHold = findViewById(R.id.btnCallHold)
        btnMuteRedmi = findViewById(R.id.btnMuteRedmi)
        tvAudioDevice = findViewById(R.id.tvCallAudioDevice)

        btnMuteRedmi.setOnClickListener {
            val next = !ClientService.activeCallRedmiMicMuted
            ClientService.instance?.setPhoneMicMuted(next)
            render()
        }

        btnAnswer.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ClientService.instance?.answerCurrent()
            render()
        }
        findViewById<MaterialButton>(R.id.btnCallHangup).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ClientService.instance?.rejectOrHangup()
            finishAndRemoveTask()
        }
        btnMute.setOnClickListener {
            ClientService.instance?.setMuted(!ClientService.activeCallMuted)
            render()
        }
        btnRoute.setOnClickListener {
            val r = ClientService.instance?.cycleAudioRoute() ?: return@setOnClickListener
            applyRouteIcon(r)
        }
        btnHold.setOnClickListener {
            ClientService.instance?.setHold(!ClientService.activeCallHeld)
            render()
        }
        findViewById<MaterialButton>(R.id.btnCallDtmf).setOnClickListener { showDtmfSheet() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (ClientService.activeCallState == "idle") finishAndRemoveTask()
                else moveTaskToBack(true)
            }
        })

        ClientService.addEventListener(eventListener)
        render()
        handler.post(tickRunnable)
    }

    private fun render() {
        val st = ClientService.activeCallState
        if (st == "idle") {
            finishAndRemoveTask()
            return
        }
        val slot = ClientService.activeCallSim
        var simLabel = prefs.formatSimEndpoint(slot)
        ClientService.lastTelemetry?.optJSONArray("sims")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                if (s.optInt("sim_slot", -1) == slot) {
                    val net = s.optString("network_type", "")
                    val dbm = if (!s.isNull("signal_dbm")) "${s.optInt("signal_dbm")} dBm" else ""
                    val extra = listOf(net, dbm).filter { it.isNotBlank() && !it.startsWith("UNKNOWN") }.joinToString(" ")
                    if (extra.isNotBlank()) simLabel = "$simLabel · $extra"
                }
            }
        }
        tvSim.text = simLabel
        tvSim.setTextColor(ContextCompat.getColor(this, if (slot == 1) R.color.sim2 else R.color.sim1))

        val num = ClientService.activeCallNumber
        val contact = ClientService.activeCallContact
        val title = ClientService.callCallerName(this)
        tvTitle.text = title
        tvSub.text = if (contact.isNotBlank()) num else ""
        tvAvatar.text = title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

        val isIncomingRinging = st == "ringing"
        btnAnswer.visibility = if (isIncomingRinging) View.VISIBLE else View.GONE
        llActive.visibility = if (isIncomingRinging) View.GONE else View.VISIBLE
        btnMuteRedmi.visibility = if (isIncomingRinging) View.GONE else View.VISIBLE

        val effectiveState = if (ClientService.activeCallHeld && st == "active") "holding" else st
        tvState.text = ClientService.formatCallState(this, effectiveState, ClientService.effectiveCallConnectedBaseMs())
        val muted = ClientService.activeCallMuted
        btnMute.setIconResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        btnMute.backgroundTintList = ContextCompat.getColorStateList(this, if (muted) R.color.primary_container else R.color.surface_high)
        val muteFg = ContextCompat.getColorStateList(this, if (muted) R.color.on_primary_container else R.color.on_surface)
        btnMute.setTextColor(muteFg)
        btnMute.iconTint = muteFg
        val held = ClientService.activeCallHeld
        btnHold.backgroundTintList = ContextCompat.getColorStateList(this, if (held) R.color.primary_container else R.color.surface_high)
        val holdFg = ContextCompat.getColorStateList(this, if (held) R.color.on_primary_container else R.color.on_surface)
        btnHold.setTextColor(holdFg)
        btnHold.iconTint = holdFg
        val redmiMuted = ClientService.activeCallRedmiMicMuted
        btnMuteRedmi.text = getString(if (redmiMuted) R.string.call_btn_server_mic_muted else R.string.call_btn_mute_server_mic)
        btnMuteRedmi.setTextColor(ContextCompat.getColor(this, if (redmiMuted) R.color.on_primary_container else R.color.on_surface_muted))
        btnMuteRedmi.backgroundTintList = ContextCompat.getColorStateList(this, if (redmiMuted) R.color.primary_container else R.color.bg)

        tvStats.text = if (isIncomingRinging) "" else ClientService.lastStatsText
        if (isIncomingRinging) {
            val bt = ClientService.instance?.previewHeadset()
            if (bt != null && bt.first) {
                tvAudioDevice.text = "Bluetooth: ${bt.second}"
                tvAudioDevice.visibility = View.VISIBLE
            } else {
                tvAudioDevice.visibility = View.GONE
            }
        } else {
            ClientService.instance?.currentAudioRoute()?.let { applyRouteIcon(it) }
        }
    }

    private fun applyRouteIcon(r: AudioRoute) {
        val svc = ClientService.instance
        val btActive = r == AudioRoute.HEADSET && svc?.isBluetoothHeadsetActive() == true
        val devName = svc?.currentAudioDeviceName()
        btnRoute.text = if (btActive) "BT" else when (r) {
            AudioRoute.HEADSET -> getString(R.string.route_headset)
            AudioRoute.EARPIECE -> getString(R.string.route_earpiece)
            AudioRoute.SPEAKER -> getString(R.string.route_speaker)
        }
        btnRoute.setIconResource(when (r) {
            AudioRoute.HEADSET -> if (btActive) R.drawable.ic_bluetooth else R.drawable.ic_headset
            AudioRoute.SPEAKER -> R.drawable.ic_speaker
            AudioRoute.EARPIECE -> R.drawable.ic_call
        })
        if (btActive && !devName.isNullOrBlank()) {
            tvAudioDevice.text = "Bluetooth: $devName"
            tvAudioDevice.visibility = View.VISIBLE
        } else if (r == AudioRoute.HEADSET && !devName.isNullOrBlank()) {
            tvAudioDevice.text = devName
            tvAudioDevice.visibility = View.VISIBLE
        } else {
            tvAudioDevice.visibility = View.GONE
        }
    }

    private fun showDtmfSheet() {
        val dlg = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@IncomingCallActivity, R.color.surface))
            setPadding(32, 32, 32, 48)
        }
        val rows = listOf(listOf("1","2","3"), listOf("4","5","6"), listOf("7","8","9"), listOf("*","0","#"))
        for (row in rows) {
            val lr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (d in row) {
                val b = Button(this).apply {
                    text = d
                    textSize = 22f
                    setTextColor(ContextCompat.getColor(this@IncomingCallActivity, R.color.on_surface))
                    setBackgroundColor(ContextCompat.getColor(this@IncomingCallActivity, R.color.surface_high))
                    layoutParams = LinearLayout.LayoutParams(0, 150, 1f).apply { setMargins(8, 8, 8, 8) }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        ClientService.instance?.sendDtmf(d)
                    }
                }
                lr.addView(b)
            }
            root.addView(lr)
        }
        dlg.setContentView(root)
        dlg.show()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        ClientService.removeEventListener(eventListener)
        super.onDestroy()
    }
}
