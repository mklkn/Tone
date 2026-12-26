package ru.gsmbridge.client

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import ru.gsmbridge.shared.MotionTokens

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
    private var avatarPulse: ObjectAnimator? = null
    private var dtmfDialog: BottomSheetDialog? = null

    private val handler = Handler(Looper.getMainLooper())
    private val eventListener: (String) -> Unit = { ev ->
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (ev == "preconnect_failed") {
                val st = ClientService.activeCallState
                val msg = if (st == "ringing") R.string.toast_preconnect_failed_in else R.string.toast_preconnect_failed_out
                Toast.makeText(this, getString(msg), Toast.LENGTH_LONG).show()
                if (st == "idle") finishAndRemoveTask() else render()
            } else if (ev == "call" && ClientService.activeCallState == "idle") {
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
        tvState.fontFeatureSettings = "tnum"
        tvStats.fontFeatureSettings = "tnum"
        tvTitle.fontFeatureSettings = "tnum"

        btnMuteRedmi.setOnClickListener {
            val next = !ClientService.activeCallRedmiMicMuted
            ClientService.instance?.setPhoneMicMuted(next)
            render()
        }

        btnAnswer.setOnClickListener {
            if (ClientLogic.isToneRelayCallBlocked(prefs.connectionMode, prefs.turnUrl)) {
                Toast.makeText(this, getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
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
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render()
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    override fun onStop() {
        handler.removeCallbacks(tickRunnable)
        super.onStop()
    }

    private fun render() {
        val snap = ClientService.callSnapshot
        val st = snap.state
        if (st == "idle") {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            finishAndRemoveTask()
            return
        }
        val slot = snap.simSlot
        var simLabel = prefs.formatSimEndpoint(slot)
        ClientService.lastTelemetry?.optJSONArray("sims")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                if (s.optInt("sim_slot", -1) == slot) {
                    if (!s.isNull("signal_dbm")) {
                        simLabel = "$simLabel ${s.optInt("signal_dbm")} dBm"
                        break
                    }
                }
            }
        }
        tvSim.text = simLabel
        tvSim.setTextColor(ContextCompat.getColor(this, simColors(slot).first))

        val num = snap.number
        val contact = snap.contact
        val title = snap.callerName(this)
        tvTitle.text = title
        tvSub.text = if (contact.isNotBlank()) num else ""
        tvAvatar.text = title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

        val isIncomingRinging = st == "ringing"
        val isConnecting = st == "connecting"
        if (isIncomingRinging) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val blockedNoTurn = ClientLogic.isToneRelayCallBlocked(prefs.connectionMode, prefs.turnUrl)
        btnAnswer.visibility = if (isIncomingRinging) View.VISIBLE else View.GONE
        btnAnswer.isEnabled = isIncomingRinging && !blockedNoTurn
        btnAnswer.alpha = if (isIncomingRinging && blockedNoTurn) 0.35f else 1f
        llActive.visibility = if (isIncomingRinging) View.GONE else View.VISIBLE
        btnMuteRedmi.visibility = if (isIncomingRinging) View.GONE else View.VISIBLE
        updateAvatarPulse(isIncomingRinging || isConnecting)

        val effectiveState = snap.effectiveState()
        val answeredOnServer = st == "active" && !ClientService.webrtcInitiatedByThisClient
        tvState.text = if (answeredOnServer) {
            getString(R.string.call_state_answered_on_server)
        } else {
            ClientService.formatCallState(this, effectiveState, snap.effectiveConnectedBaseMs())
        }
        val muted = snap.muted
        btnMute.setIconResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        btnMute.backgroundTintList = ContextCompat.getColorStateList(this, if (muted) R.color.primary_container else R.color.surface_high)
        val muteFg = ContextCompat.getColorStateList(this, if (muted) R.color.on_primary_container else R.color.on_surface)
        btnMute.setTextColor(muteFg)
        btnMute.iconTint = muteFg
        val held = snap.held
        val canHold = (st == "active" || st == "holding") && !snap.callId.orEmpty().startsWith("diag:")
        btnHold.isEnabled = canHold
        btnHold.alpha = if (canHold) 1f else 0.4f
        btnHold.backgroundTintList = ContextCompat.getColorStateList(this, if (held) R.color.primary_container else R.color.surface_high)
        val holdFg = ContextCompat.getColorStateList(this, if (held) R.color.on_primary_container else R.color.on_surface)
        btnHold.setTextColor(holdFg)
        btnHold.iconTint = holdFg
        val redmiMuted = snap.redmiMicMuted
        btnMuteRedmi.text = getString(if (redmiMuted) R.string.call_btn_server_mic_muted else R.string.call_btn_mute_server_mic)
        btnMuteRedmi.setTextColor(ContextCompat.getColor(this, if (redmiMuted) R.color.on_primary_container else R.color.on_surface_muted))
        btnMuteRedmi.backgroundTintList = ContextCompat.getColorStateList(this, if (redmiMuted) R.color.primary_container else R.color.bg)

        tvStats.text = when {
            isIncomingRinging && blockedNoTurn -> getString(R.string.call_blocked_no_turn)
            isIncomingRinging || answeredOnServer -> ""
            else -> ClientService.lastStatsText
        }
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
        val d = resources.displayMetrics.density
        val dlg = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@IncomingCallActivity, R.color.surface))
                cornerRadii = floatArrayOf(24 * d, 24 * d, 24 * d, 24 * d, 0f, 0f, 0f, 0f)
            }
            setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (24 * d).toInt())
        }
        val handle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (4 * d).toInt()).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                bottomMargin = (14 * d).toInt()
            }
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@IncomingCallActivity, R.color.outline))
                cornerRadius = 2 * d
            }
        }
        root.addView(handle)
        val rows = listOf(listOf("1","2","3"), listOf("4","5","6"), listOf("7","8","9"), listOf("*","0","#"))
        for (row in rows) {
            val lr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (digit in row) {
                val b = MaterialButton(this).apply {
                    text = digit
                    textSize = 22f
                    isAllCaps = false
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = (28 * d).toInt()
                    elevation = 0f
                    stateListAnimator = null
                    setTextColor(ContextCompat.getColor(this@IncomingCallActivity, R.color.on_surface))
                    backgroundTintList = ContextCompat.getColorStateList(this@IncomingCallActivity, R.color.surface_high)
                    layoutParams = LinearLayout.LayoutParams(0, (58 * d).toInt(), 1f).apply {
                        val m = (5 * d).toInt()
                        setMargins(m, m, m, m)
                    }
                    MotionTokens.attachPressSquash(this, 0.93f)
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        ClientService.instance?.sendDtmf(digit)
                    }
                }
                lr.addView(b)
            }
            root.addView(lr)
        }
        dlg.setContentView(root)
        dtmfDialog?.dismiss()
        dtmfDialog = dlg
        dlg.setOnDismissListener {
            if (dtmfDialog === dlg) dtmfDialog = null
        }
        dlg.show()
    }

    private fun updateAvatarPulse(active: Boolean) {
        if (!active || MotionTokens.isReducedMotion(this)) {
            avatarPulse?.cancel()
            avatarPulse = null
            tvAvatar.scaleX = 1f
            tvAvatar.scaleY = 1f
            tvAvatar.alpha = 1f
            return
        }
        if (avatarPulse?.isRunning == true) return
        avatarPulse = ObjectAnimator.ofPropertyValuesHolder(
            tvAvatar,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.86f)
        ).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = MotionTokens.EASE_OUT
            start()
        }
    }

    override fun onDestroy() {
        dtmfDialog?.dismiss()
        dtmfDialog = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        avatarPulse?.cancel()
        avatarPulse = null
        handler.removeCallbacks(tickRunnable)
        ClientService.removeEventListener(eventListener)
        super.onDestroy()
    }
}
