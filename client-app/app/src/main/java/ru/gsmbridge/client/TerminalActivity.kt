package ru.gsmbridge.client

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SharedHelpers

/**
 * Biometric/PIN-gated remote shell console for Tone Server.
 * Streams chunked stdout/stderr over the active E2E transport and supports process kill.
 */
class TerminalActivity : AppCompatActivity() {

    private lateinit var tvOut: TextView
    private lateinit var tvStatus: TextView
    private lateinit var svOut: ScrollView
    private lateinit var etCmd: EditText
    private lateinit var swRoot: MaterialSwitch
    private lateinit var btnKill: MaterialButton
    private lateinit var btnRun: ImageButton

    private var authenticated = false
    private var authPromptActive = false
    private var cancelledInOnStop = false
    private var authCancelSignal: CancellationSignal? = null
    private var activeExecId: String? = null
    private val outputBuf = StringBuilder()

    private val connectionListener: (String) -> Unit = { ev ->
        if (ev == "connection") {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) refreshConnectionState()
            }
        }
    }

    private val shellListener: (String, String, Boolean, Int?, Boolean, Boolean) -> Unit =
        { execId, chunk, isExit, exitCode, timedOut, truncated ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (activeExecId != null && activeExecId != execId) return@runOnUiThread
                if (chunk.isNotEmpty()) appendOutput(chunk)
                if (isExit) {
                    val flags = buildString {
                        if (timedOut) append(" · ").append(getString(R.string.terminal_flag_timeout))
                        if (truncated) append(" · ").append(getString(R.string.terminal_flag_truncated))
                    }
                    appendOutput("\n${getString(R.string.terminal_exit_fmt, exitCode ?: -1, flags)}\n")
                    activeExecId = null
                    setRunningUi(false)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_terminal)

        tvOut = findViewById(R.id.tvTermOut)
        tvStatus = findViewById(R.id.tvTermStatus)
        svOut = findViewById(R.id.svTermOut)
        etCmd = findViewById(R.id.etTermCmd)
        swRoot = findViewById(R.id.swTermRoot)
        btnKill = findViewById(R.id.btnTermKill)
        btnRun = findViewById(R.id.btnTermRun)
        svOut.visibility = View.INVISIBLE

        findViewById<ImageButton>(R.id.btnTermBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnTermClear).setOnClickListener {
            if (!authenticated) return@setOnClickListener
            outputBuf.setLength(0)
            tvOut.text = ""
        }
        findViewById<ImageButton>(R.id.btnTermCopy).setOnClickListener {
            if (!authenticated) return@setOnClickListener
            val txt = outputBuf.toString().trim()
            if (txt.isEmpty()) return@setOnClickListener
            SharedHelpers.copySensitiveToClipboard(this, "Tone Terminal", txt)
            Toast.makeText(this, getString(R.string.terminal_copied), Toast.LENGTH_SHORT).show()
        }

        btnRun.setOnClickListener { submitCommand(etCmd.text.toString()) }
        etCmd.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitCommand(etCmd.text.toString())
                true
            } else false
        }
        MotionTokens.attachPressSquash(btnKill, 0.94f)
        btnKill.setOnClickListener {
            val id = activeExecId ?: return@setOnClickListener
            val sent = ClientService.connected && ClientService.phoneOnline &&
                ClientService.instance?.killRemoteShell(id) == true
            if (sent) {
                tvStatus.text = getString(R.string.terminal_stopping)
            } else {
                activeExecId = null
                setRunningUi(false)
                tvStatus.text = getString(R.string.status_offline)
            }
        }

        setupPresets()
        appendOutput(getString(R.string.terminal_banner) + "\n")
    }

    override fun onStart() {
        super.onStart()
        if (cancelledInOnStop && activeExecId != null) {
            activeExecId = null
            appendOutput("\n${getString(R.string.terminal_detached)}\n")
            setRunningUi(false)
        }
        ClientService.addShellListener(shellListener)
        ClientService.addEventListener(connectionListener)
        refreshConnectionState()
        if (!authenticated && !authPromptActive) {
            authenticateOrFinish()
        }
    }

    override fun onStop() {
        ClientService.removeShellListener(shellListener)
        ClientService.removeEventListener(connectionListener)
        cancelledInOnStop = true
        authCancelSignal?.cancel()
        authCancelSignal = null
        authPromptActive = false
        setAuthenticatedUi(false)
        super.onStop()
    }

    private fun setAuthenticatedUi(ok: Boolean) {
        authenticated = ok
        svOut.visibility = if (ok) View.VISIBLE else View.INVISIBLE
    }

    private fun refreshConnectionState() {
        val online = ClientService.connected && ClientService.phoneOnline
        if (!online) {
            if (activeExecId != null) {
                activeExecId = null
                appendOutput("\n${getString(R.string.terminal_disconnected)}\n")
            }
            setRunningUi(false)
            tvStatus.text = getString(R.string.status_offline)
        } else if (activeExecId == null) {
            tvStatus.text = getString(R.string.terminal_ready)
        }
    }

    private fun setupPresets() {
        val presets = listOf(
            "uptime",
            "dumpsys battery",
            "ip -4 a",
            "pidof com.tailscale.ipn",
            "logcat -d -t 40"
        )
        val container = findViewById<LinearLayout>(R.id.llTermPresets)
        val d = resources.displayMetrics.density
        presets.forEachIndexed { idx, cmd ->
            val chip = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = cmd
                textSize = 11.5f
                isAllCaps = false
                minHeight = (36 * d).toInt()
                minimumHeight = minHeight
                minWidth = 0
                minimumWidth = 0
                insetTop = 0
                insetBottom = 0
                cornerRadius = (18 * d).toInt()
                setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
                setTextColor(ContextCompat.getColor(this@TerminalActivity, R.color.on_surface))
                strokeColor = ContextCompat.getColorStateList(this@TerminalActivity, R.color.outline)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * d).toInt()
                ).apply { if (idx > 0) marginStart = (6 * d).toInt() }
                setOnClickListener {
                    if (!authenticated) return@setOnClickListener
                    etCmd.setText(cmd)
                    etCmd.setSelection(cmd.length)
                }
            }
            container.addView(chip)
        }
    }

    private fun authenticateOrFinish() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isDeviceSecure != true) {
            setAuthenticatedUi(true)
            return
        }
        val prompt = try {
            val b = BiometricPrompt.Builder(this)
                .setTitle(getString(R.string.terminal_auth_title))
                .setSubtitle(getString(R.string.terminal_auth_sub))
            if (Build.VERSION.SDK_INT >= 30) {
                b.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                b.setDeviceCredentialAllowed(true)
            }
            b.build()
        } catch (_: Throwable) {
            Toast.makeText(this, getString(R.string.terminal_auth_cancelled), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        cancelledInOnStop = false
        authCancelSignal?.cancel()
        val signal = CancellationSignal()
        authCancelSignal = signal
        authPromptActive = true
        prompt.authenticate(
            signal,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    authPromptActive = false
                    authCancelSignal = null
                    setAuthenticatedUi(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    authPromptActive = false
                    authCancelSignal = null
                    if (cancelledInOnStop || isFinishing || isDestroyed) return
                    Toast.makeText(this@TerminalActivity, errString ?: getString(R.string.terminal_auth_cancelled), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        )
    }

    private fun submitCommand(raw: String) {
        if (!authenticated) return
        val cmd = raw.trim()
        if (cmd.isEmpty()) return
        if (activeExecId != null) {
            Toast.makeText(this, getString(R.string.terminal_busy), Toast.LENGTH_SHORT).show()
            return
        }
        if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance == null) {
            Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        val useRoot = swRoot.isChecked
        val id = ClientService.instance?.execRemoteShell(cmd, useRoot) ?: return
        activeExecId = id
        etCmd.setText("")
        appendOutput("\n${if (useRoot) "#" else "$"} $cmd\n")
        setRunningUi(true)
    }

    private fun setRunningUi(running: Boolean) {
        btnKill.visibility = if (running) View.VISIBLE else View.GONE
        btnRun.isEnabled = !running
        btnRun.alpha = if (running) 0.45f else 1f
        tvStatus.text = getString(if (running) R.string.terminal_running else R.string.terminal_ready)
    }

    private fun appendOutput(text: String) {
        outputBuf.append(text)
        if (outputBuf.length > 120_000) {
            outputBuf.delete(0, outputBuf.length - 100_000)
        }
        tvOut.text = outputBuf.toString()
        svOut.post { svOut.scrollTo(0, tvOut.bottom) }
    }
}
