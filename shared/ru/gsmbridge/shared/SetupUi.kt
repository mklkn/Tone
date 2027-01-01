package ru.gsmbridge.shared

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.google.android.material.button.MaterialButton

/** Shared setup/checklist UI helpers used by both Tone Server and Tone Client. */
object SetupUi {
    val LANGUAGE_CODES = listOf("", "ru", "en")

    fun applyTheme(mode: String) {
        val night = when (mode) {
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(night)
    }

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
        outlineColor: Int,
        doneStrokeColor: Int = primaryColor
    ) {
        button.text = if (done) "✓ $doneLabel" else todoLabel
        val strokePx = (1 * button.context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        if (done) {
            button.backgroundTintList = ColorStateList.valueOf(primaryColor)
            button.setTextColor(onPrimaryColor)
            if (doneStrokeColor != primaryColor) {
                button.strokeColor = ColorStateList.valueOf(doneStrokeColor)
                button.strokeWidth = strokePx
            } else {
                button.strokeWidth = 0
            }
        } else {
            button.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            button.setTextColor(onSurfaceColor)
            button.strokeColor = ColorStateList.valueOf(outlineColor)
            button.strokeWidth = strokePx
        }
    }

    /** Shows a Tone-styled context menu with large, bright, tactile rounded buttons and optional leading icons. */
    fun showActionMenu(
        context: Context,
        title: String,
        items: List<String>,
        surfaceHighColor: Int,
        outlineColor: Int,
        onSurfaceColor: Int,
        dangerBgColor: Int,
        dangerTextColor: Int,
        destructiveIndices: Set<Int> = emptySet(),
        iconResIds: List<Int>? = null,
        iconTintColors: List<Int?>? = null,
        onSelect: (Int) -> Unit
    ): AlertDialog {
        val d = context.resources.displayMetrics.density
        val padH = (20 * d).toInt()
        val gap = (10 * d).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, (12 * d).toInt(), padH, (18 * d).toInt())
        }
        val dlg = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(box)
            .create()

        items.forEachIndexed { idx, label ->
            val isDestructive = idx in destructiveIndices
            val iconRes = iconResIds?.getOrNull(idx) ?: 0
            val customTint = iconTintColors?.getOrNull(idx)
            val btn = MaterialButton(context).apply {
                text = label
                textSize = 16.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                insetTop = 0
                insetBottom = 0
                minHeight = (54 * d).toInt()
                minimumHeight = minHeight
                cornerRadius = (14 * d).toInt()
                elevation = 0f
                stateListAnimator = null
                setPadding((18 * d).toInt(), (12 * d).toInt(), (18 * d).toInt(), (12 * d).toInt())
                backgroundTintList = ColorStateList.valueOf(if (isDestructive) dangerBgColor else surfaceHighColor)
                setTextColor(if (isDestructive) dangerTextColor else onSurfaceColor)
                strokeColor = ColorStateList.valueOf(if (isDestructive) Color.TRANSPARENT else outlineColor)
                strokeWidth = if (isDestructive) 0 else (1 * d).toInt().coerceAtLeast(1)
                if (iconRes != 0) {
                    setIconResource(iconRes)
                    iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                    iconSize = (20 * d).toInt()
                    iconPadding = (12 * d).toInt()
                    iconTint = ColorStateList.valueOf(
                        customTint ?: if (isDestructive) dangerTextColor else onSurfaceColor
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = gap }
                MotionTokens.attachPressSquash(this, 0.97f)
                setOnClickListener {
                    dlg.dismiss()
                    onSelect(idx)
                }
            }
            box.addView(btn)
        }
        dlg.show()
        return dlg
    }
}
