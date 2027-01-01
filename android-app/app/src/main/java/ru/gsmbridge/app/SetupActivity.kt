package ru.gsmbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.telecom.TelecomManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import ru.gsmbridge.shared.SetupUi
import ru.gsmbridge.shared.SharedHelpers

class SetupActivity : AppCompatActivity() {

    private lateinit var config: BridgeConfig
    private lateinit var btnPerms: MaterialButton
    private lateinit var btnAutostart: MaterialButton
    private lateinit var btnBattery: MaterialButton
    private lateinit var btnDialer: MaterialButton
    private lateinit var btnPrivApp: MaterialButton
    private var requestedPermsOnce = false

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        requestedPermsOnce = savedInstanceState?.getBoolean(KEY_REQUESTED_PERMS, false) ?: false
        config = BridgeConfig(this)
        btnPerms = findViewById(R.id.btnSetupPerms)
        btnAutostart = findViewById(R.id.btnSetupAutostart)
        btnBattery = findViewById(R.id.btnSetupBattery)
        btnDialer = findViewById(R.id.btnSetupDialer)
        btnPrivApp = findViewById(R.id.btnSetupPrivApp)

        btnPerms.setOnClickListener {
            val missing = requiredPermissions().filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            when {
                missing.isNotEmpty() -> {
                    val permanentlyDenied = requestedPermsOnce && missing.none {
                        ActivityCompat.shouldShowRequestPermissionRationale(this, it)
                    }
                    if (permanentlyDenied) {
                        SetupUi.openAppDetails(this)
                    } else {
                        requestedPermsOnce = true
                        ActivityCompat.requestPermissions(this, missing.toTypedArray(), 301)
                    }
                }
                !areNotificationsAllowed(this) -> openNotificationSettings()
                else -> SetupUi.openAppDetails(this)
            }
        }

        btnAutostart.setOnClickListener {
            config.autostartOpened = true
            SetupUi.openOemAutostart(this)
        }

        btnBattery.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                })
            }.onFailure { SetupUi.openAppDetails(this) }
        }

        btnDialer.setOnClickListener {
            val rm = getSystemService(RoleManager::class.java)
            val launched = if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                runCatching {
                    @Suppress("DEPRECATION")
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), 302)
                }.isSuccess
            } else {
                false
            }
            if (!launched) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                }.onFailure { SetupUi.openAppDetails(this) }
            }
        }

        findViewById<MaterialButton>(R.id.btnSetupDone).setOnClickListener {
            config.setupCompleted = true
            finish()
        }

        refreshChecklist()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_REQUESTED_PERMS, requestedPermsOnce)
        super.onSaveInstanceState(outState)
    }

    private fun openNotificationSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            })
        }.onFailure { SetupUi.openAppDetails(this) }
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshChecklist()
    }

    private fun refreshChecklist() {
        val permsOk = hasAllRuntimePermissions(this)
        val batteryOk = isBatteryUnrestricted(this)
        val dialerOk = isDefaultDialer(this)
        val privOk = hasPrivAppAudioPerms(this)

        styleChecklistButton(
            btnPerms,
            permsOk,
            getString(R.string.setup_perms_done),
            getString(R.string.setup_perms_todo)
        )
        val rom = SharedHelpers.detectRomFamily()
        styleChecklistButton(
            btnAutostart,
            if (rom == "AOSP") true else config.autostartOpened,
            if (rom == "AOSP") getString(R.string.setup_autostart_aosp_done) else getString(R.string.setup_autostart_oem_done, rom),
            if (rom == "AOSP") getString(R.string.setup_autostart_aosp_todo) else getString(R.string.setup_autostart_oem_todo, rom)
        )
        styleChecklistButton(
            btnBattery,
            batteryOk,
            getString(R.string.setup_battery_done),
            getString(R.string.setup_battery_todo)
        )
        styleChecklistButton(
            btnDialer,
            dialerOk,
            getString(R.string.setup_dialer_done),
            getString(R.string.setup_dialer_todo)
        )
        styleChecklistButton(
            btnPrivApp,
            privOk,
            getString(R.string.setup_privapp_done),
            getString(R.string.setup_privapp_todo)
        )
    }

    companion object {
        private const val KEY_REQUESTED_PERMS = "requested_perms_once"

        fun requiredPermissions(): Array<String> = buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= 30) add(Manifest.permission.READ_PHONE_NUMBERS)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.ANSWER_PHONE_CALLS)
            add(Manifest.permission.READ_CALL_LOG)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.WRITE_CONTACTS)
            add(Manifest.permission.RECEIVE_SMS)
            add(Manifest.permission.SEND_SMS)
            add(Manifest.permission.READ_SMS)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()

        fun areNotificationsAllowed(context: Context): Boolean =
            NotificationManagerCompat.from(context).areNotificationsEnabled()

        fun hasAllRuntimePermissions(context: Context): Boolean =
            requiredPermissions().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            } && areNotificationsAllowed(context)

        fun isBatteryUnrestricted(context: Context): Boolean =
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

        fun isDefaultDialer(context: Context): Boolean {
            val rm = context.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER) && rm.isRoleHeld(RoleManager.ROLE_DIALER)) {
                return true
            }
            val tm = context.getSystemService(TelecomManager::class.java)
            return tm?.defaultDialerPackage == context.packageName
        }

        fun hasPrivAppAudioPerms(context: Context): Boolean {
            val capOk = ContextCompat.checkSelfPermission(context, Manifest.permission.CAPTURE_AUDIO_OUTPUT) == PackageManager.PERMISSION_GRANTED
            val routeOk = ContextCompat.checkSelfPermission(context, "android.permission.MODIFY_AUDIO_ROUTING") == PackageManager.PERMISSION_GRANTED
            return capOk && routeOk
        }

        fun needsSetup(context: Context): Boolean =
            !hasAllRuntimePermissions(context) ||
                !isBatteryUnrestricted(context) ||
                !isDefaultDialer(context) ||
                !hasPrivAppAudioPerms(context)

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
