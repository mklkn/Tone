package ru.gsmbridge.shared

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.google.android.material.button.MaterialButton

/** Shared setup/checklist UI helpers used by both Tone Server and Tone Client. */
object SetupUi {
    val LANGUAGE_CODES = listOf("", "ru", "en")

    fun applyLanguage(tag: String) {
        val locales = if (tag.isBlank()) LocaleListCompat.getEmptyLocaleList()
        else LocaleListCompat.forLanguageTags(tag)
        if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != locales.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    fun openAppDetails(context: Context) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            })
        }
    }

    fun openOemAutostart(context: Context) {
        val candidates = when (SharedHelpers.detectRomFamily()) {
            "MIUI/HyperOS" -> listOf(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            )
            "EMUI/MagicOS" -> listOf(
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")
            )
            "ColorOS/OxygenOS" -> listOf(
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")
            )
            "OriginOS/Funtouch" -> listOf(
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
            )
            "OneUI" -> listOf(
                ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")
            )
            else -> emptyList()
        }
        for (cn in candidates) {
            val ok = runCatching {
                context.startActivity(Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (ok) return
        }
        openAppDetails(context)
    }

    fun styleChecklistButton(
        button: MaterialButton,
        done: Boolean,
        doneLabel: String,
        todoLabel: String,
        primaryColor: Int,
        onPrimaryColor: Int,
        onSurfaceColor: Int,
        outlineColor: Int
    ) {
        button.text = if (done) "✓ $doneLabel" else todoLabel
        if (done) {
            button.backgroundTintList = ColorStateList.valueOf(primaryColor)
            button.setTextColor(onPrimaryColor)
            button.strokeWidth = 0
        } else {
            button.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            button.setTextColor(onSurfaceColor)
            button.strokeColor = ColorStateList.valueOf(outlineColor)
            button.strokeWidth = (1 * button.context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        }
    }
}
