package ru.gsmbridge.client

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import ru.gsmbridge.shared.SetupUi
import ru.gsmbridge.shared.SharedHelpers

class SetupActivity : AppCompatActivity() {

    private lateinit var prefs: ClientPrefs
    private lateinit var btnPerms: MaterialButton
    private lateinit var btnOverlay: MaterialButton
    private lateinit var btnFullScreen: MaterialButton
    private lateinit var btnBattery: MaterialButton
    private lateinit var btnAutostart: MaterialButton
    private var permRequestCount = 0
    private var permRequestStartedMs = 0L
    private var permDeniedPermanently = false

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        permRequestCount = savedInstanceState?.getInt("perm_req_count", 0) ?: 0
        permDeniedPermanently = savedInstanceState?.getBoolean("perm_denied_perm", false) ?: false

        prefs = ClientPrefs(this)
        btnPerms = findViewById(R.id.btnSetupClientPerms)
        btnOverlay = findViewById(R.id.btnSetupClientOverlay)
        btnFullScreen = findViewById(R.id.btnSetupClientFullScreen)
        btnBattery = findViewById(R.id.btnSetupClientBattery)
        btnAutostart = findViewById(R.id.btnSetupClientAutostart)

        btnPerms.setOnClickListener {
            val missing = requiredPermissions().filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                SetupUi.openAppDetails(this)
            } else if (permDeniedPermanently ||
                (permRequestCount >= 2 && missing.all { !ActivityCompat.shouldShowRequestPermissionRationale(this, it) })
            ) {
                SetupUi.openAppDetails(this)
            } else {
                permRequestCount++
                permRequestStartedMs = SystemClock.elapsedRealtime()
                ActivityCompat.requestPermissions(this, missing.toTypedArray(), 310)
            }
        }

        btnOverlay.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }.onFailure { SetupUi.openAppDetails(this) }
        }

        if (Build.VERSION.SDK_INT >= 34) {
            btnFullScreen.visibility = View.VISIBLE
            btnFullScreen.setOnClickListener {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                }.onFailure { SetupUi.openAppDetails(this) }
            }
        }

        btnBattery.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }.onFailure { SetupUi.openAppDetails(this) }
        }

        btnAutostart.setOnClickListener {
            prefs.autostartOpened = true
            SetupUi.openOemAutostart(this)
        }

        findViewById<MaterialButton>(R.id.btnSetupClientDone).setOnClickListener {
            prefs.setupCompleted = true
            finish()
        }

        refreshChecklist()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("perm_req_count", permRequestCount)
        outState.putBoolean("perm_denied_perm", permDeniedPermanently)
    }

    override fun onResume() {
        super.onResume()
        if (hasAllRuntimePermissions(this)) permDeniedPermanently = false
        refreshChecklist()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 310) {
            val missing = requiredPermissions().filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                permDeniedPermanently = false
            } else {
                val noneShowRationale = missing.all { !ActivityCompat.shouldShowRequestPermissionRationale(this, it) }
                val instantAutoDeny = (SystemClock.elapsedRealtime() - permRequestStartedMs) < 350L
                if (noneShowRationale && (permRequestCount >= 2 || instantAutoDeny)) {
                    permDeniedPermanently = true
                    if (instantAutoDeny) SetupUi.openAppDetails(this)
                }
            }
        }
        refreshChecklist()
    }

    private fun refreshChecklist() {
        val permsOk = hasAllRuntimePermissions(this)
        val overlayOk = Settings.canDrawOverlays(this)
        val batteryOk = isBatteryUnrestricted(this)

        styleChecklistButton(
            btnPerms,
            permsOk,
            getString(R.string.setup_perms_done),
            getString(R.string.setup_perms_todo)
        )
        styleChecklistButton(
            btnOverlay,
            overlayOk,
            getString(R.string.setup_overlay_done),
            getString(R.string.setup_overlay_todo)
        )
        if (Build.VERSION.SDK_INT >= 34) {
            val fullOk = getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
            styleChecklistButton(
                btnFullScreen,
                fullOk,
                getString(R.string.setup_fullscreen_done),
                getString(R.string.setup_fullscreen_todo)
            )
        }
        styleChecklistButton(
            btnBattery,
            batteryOk,
            getString(R.string.setup_battery_done),
            getString(R.string.setup_battery_todo)
        )
        val rom = SharedHelpers.detectRomFamily()
        styleChecklistButton(
            btnAutostart,
            if (rom == "AOSP") true else prefs.autostartOpened,
            if (rom == "AOSP") getString(R.string.setup_autostart_aosp_done) else getString(R.string.setup_autostart_oem_done, rom),
            if (rom == "AOSP") getString(R.string.setup_autostart_aosp_todo) else getString(R.string.setup_autostart_oem_todo, rom)
        )
    }

    companion object {
        fun requiredPermissions(): List<String> {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 31) perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            return perms
        }

        fun hasAllRuntimePermissions(context: Context): Boolean =
            requiredPermissions().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }

        fun isBatteryUnrestricted(context: Context): Boolean =
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

        fun needsSetup(context: Context): Boolean {
            if (!hasAllRuntimePermissions(context)) return true
            if (!Settings.canDrawOverlays(context)) return true
            if (!isBatteryUnrestricted(context)) return true
            if (Build.VERSION.SDK_INT >= 34 && context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() != true) {
                return true
            }
            return false
        }

        fun styleChecklistButton(button: MaterialButton, done: Boolean, doneLabel: String, todoLabel: String) {
            val ctx = button.context
            SetupUi.styleChecklistButton(
                button = button,
                done = done,
                doneLabel = doneLabel,
                todoLabel = todoLabel,
                primaryColor = ContextCompat.getColor(ctx, R.color.setup_done_bg),
                onPrimaryColor = ContextCompat.getColor(ctx, R.color.setup_done_text),
                onSurfaceColor = ContextCompat.getColor(ctx, R.color.on_surface),
                outlineColor = ContextCompat.getColor(ctx, R.color.outline),
                doneStrokeColor = ContextCompat.getColor(ctx, R.color.setup_done_stroke)
            )
        }
    }
}
