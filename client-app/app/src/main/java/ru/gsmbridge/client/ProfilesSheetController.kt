package ru.gsmbridge.client

import android.app.Dialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.graphics.ColorUtils
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import ru.gsmbridge.shared.MotionTokens
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns Material 3 bottom sheets for switching/creating/renaming/deleting Tone Client profiles,
 * encrypted/sanitized profile export, and validated SAF profile import.
 */
internal class ProfilesSheetController(
    private val activity: AppCompatActivity,
    private val onProfileChanged: (ClientProfileManager.SwitchOutcome) -> Unit,
    private val onShowDialog: (Dialog) -> Unit,
    private val launchCreateDocument: (suggestedFilename: String, onUri: (Uri?) -> Unit) -> Unit,
    private val launchOpenDocument: (onUri: (Uri?) -> Unit) -> Unit
) {
    private var childDialog: Dialog? = null

    private fun showChildDialog(dlg: Dialog) {
        if (childDialog !== dlg) childDialog?.dismiss()
        childDialog = dlg
        dlg.setOnDismissListener {
            if (childDialog === dlg) childDialog = null
        }
    }

    private fun dismissChildDialog() {
        childDialog?.dismiss()
        childDialog = null
    }

    private fun syncActiveProfileNameView() {
        val active = ClientProfileManager.getActiveProfile(activity)
        activity.findViewById<TextView>(R.id.tvActiveProfileName)?.text = active.name
    }

    // -------------------------------------------------------------------------
    // Sheet 1: Profiles switcher & manager
    // -------------------------------------------------------------------------

    fun showProfilesSheet() {
        val d = activity.resources.displayMetrics.density
        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val primaryContainer = ContextCompat.getColor(activity, R.color.primary_container)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)

        val (sheet, root) = createSheetContainer(activity.getString(R.string.settings_profiles))
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(listContainer)

        lateinit var renderList: () -> Unit
        renderList = {
            listContainer.removeAllViews()
            val profiles = ClientProfileManager.listProfiles(activity)
            val active = ClientProfileManager.getActiveProfile(activity)
            syncActiveProfileNameView()

            val activeBg = ColorUtils.compositeColors(
                ColorUtils.setAlphaComponent(primaryContainer, (0.45f * 255).toInt()),
                surfaceColor
            )
            val radiusPx = 16 * d

            profiles.forEachIndexed { idx, meta ->
                val isActive = meta.id == active.id
                val (channels, turnCount) = ClientProfileManager.getProfileSummary(activity, meta)
                val summaryPart = formatSummaryPart(channels, turnCount)
                val subtitle = if (isActive) {
                    activity.getString(R.string.profile_active_prefix, summaryPart)
                } else {
                    summaryPart
                }

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = (64 * d).toInt()
                    setPadding((14 * d).toInt(), (10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt())
                    background = GradientDrawable().apply {
                        setColor(if (isActive) activeBg else surfaceHigh)
                        cornerRadius = radiusPx
                        setStroke(
                            if (isActive) (1.5f * d).toInt().coerceAtLeast(2) else (1 * d).toInt().coerceAtLeast(1),
                            if (isActive) primaryColor else outlineColor
                        )
                    }
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                        }
                    }
                    clipToOutline = true
                    if (!isActive) {
                        isClickable = true
                        isFocusable = true
                        applySelectableForeground(this)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = (8 * d).toInt()
                    }
                }

                // Radio dot indicator (filled green when active, hollow ring when inactive)
                val radioDot = View(activity).apply {
                    background = RadioDotDrawable(
                        active = isActive,
                        primaryColor = primaryColor,
                        inactiveColor = onSurfaceMuted,
                        density = d
                    )
                    layoutParams = LinearLayout.LayoutParams((18 * d).toInt(), (18 * d).toInt()).apply {
                        marginEnd = (12 * d).toInt()
                    }
                }
                row.addView(radioDot)

                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (4 * d).toInt()
                    }
                }
                textCol.addView(TextView(activity).apply {
                    text = meta.name
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                textCol.addView(TextView(activity).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(onSurfaceMuted)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (2 * d).toInt() }
                })
                row.addView(textCol)

                val btnMenu = ImageButton(activity).apply {
                    setImageDrawable(MoreVertDrawable(onSurfaceMuted, d))
                    contentDescription = activity.getString(R.string.cd_profile_menu)
                    scaleType = ImageView.ScaleType.CENTER
                    applyBorderlessRipple(this)
                    layoutParams = LinearLayout.LayoutParams((48 * d).toInt(), (48 * d).toInt())
                    setOnClickListener { anchor ->
                        val popup = PopupMenu(activity, anchor)
                        popup.menu.add(0, 1, 0, R.string.profile_menu_rename)
                        popup.menu.add(0, 2, 1, R.string.profile_menu_export)
                        if (profiles.size > 1) {
                            popup.menu.add(0, 3, 2, R.string.profile_menu_delete)
                        }
                        popup.setOnMenuItemClickListener { item ->
                            when (item.itemId) {
                                1 -> {
                                    showRenameDialog(meta) { renderList() }
                                    true
                                }
                                2 -> {
                                    sheet.dismiss()
                                    showExportSheet(preselectedProfileId = meta.id)
                                    true
                                }
                                3 -> {
                                    confirmDeleteProfile(meta, isActive, sheet) { renderList() }
                                    true
                                }
                                else -> false
                            }
                        }
                        popup.show()
                    }
                }
                row.addView(btnMenu)

                if (!isActive) {
                    row.setOnClickListener {
                        if (ClientService.activeCallState != "idle") {
                            Toast.makeText(activity, R.string.toast_finish_call_before_profile_switch, Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        val outcome = ClientProfileManager.switchProfile(activity, meta.id) ?: return@setOnClickListener
                        sheet.dismiss()
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.toast_profile_switched, outcome.meta.name),
                            Toast.LENGTH_SHORT
                        ).show()
                        onProfileChanged(outcome)
                    }
                }

                listContainer.addView(row)
            }
        }
        renderList()

        // Bottom CTA: + Create profile
        val btnCreate = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.profile_create_btn)
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimaryContainer)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary_container)
            icon = ContextCompat.getDrawable(activity, R.drawable.ic_add)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * d).toInt()
            iconSize = (18 * d).toInt()
            iconTint = ContextCompat.getColorStateList(activity, R.color.on_primary_container)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            ).apply { topMargin = (14 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener {
                if (ClientService.activeCallState != "idle") {
                    Toast.makeText(activity, R.string.toast_finish_call_before_profile_switch, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val outcome = ClientProfileManager.createEmptyProfile(
                    activity,
                    activity.getString(R.string.profile_default_base_name)
                )
                sheet.dismiss()
                Toast.makeText(
                    activity,
                    activity.getString(R.string.toast_profile_created, outcome.meta.name),
                    Toast.LENGTH_SHORT
                ).show()
                onProfileChanged(outcome)
            }
        }
        root.addView(btnCreate)

        showSheet(sheet)
    }

    private fun showRenameDialog(meta: ClientProfileMeta, onRenamed: () -> Unit) {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)

        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (12 * d).toInt(), (20 * d).toInt(), (4 * d).toInt())
        }
        val til = TextInputLayout(activity).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(14 * d, 14 * d, 14 * d, 14 * d)
            boxStrokeColor = primaryColor
            hint = activity.getString(R.string.profile_rename_hint)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val et = TextInputEditText(til.context).apply {
            textSize = 15f
            setTextColor(onSurface)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(40))
            setText(meta.name)
            setSelection(text?.length ?: 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        til.addView(et)
        wrap.addView(til)

        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.profile_rename_title)
            .setView(wrap)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val raw = et.text?.toString().orEmpty()
                val updated = ClientProfileManager.renameProfile(
                    context = activity,
                    id = meta.id,
                    rawNewName = raw,
                    fallbackBase = activity.getString(R.string.profile_default_base_name)
                )
                if (updated != null) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.toast_profile_renamed, updated.name),
                        Toast.LENGTH_SHORT
                    ).show()
                    syncActiveProfileNameView()
                    onRenamed()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()
        dlg.show()
        showChildDialog(dlg)
    }

    private fun confirmDeleteProfile(
        meta: ClientProfileMeta,
        isActive: Boolean,
        parentSheet: BottomSheetDialog,
        onDeleted: () -> Unit
    ) {
        if (isActive && ClientService.activeCallState != "idle") {
            Toast.makeText(activity, R.string.toast_finish_call_before_profile_switch, Toast.LENGTH_SHORT).show()
            return
        }
        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.profile_delete_title)
            .setMessage(activity.getString(R.string.profile_delete_msg, meta.name))
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                if (isActive && ClientService.activeCallState != "idle") {
                    Toast.makeText(activity, R.string.toast_finish_call_before_profile_switch, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val outcome = ClientProfileManager.deleteProfile(activity, meta.id)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.toast_profile_deleted, meta.name),
                    Toast.LENGTH_SHORT
                ).show()
                if (outcome != null) {
                    if (outcome.languageChanged || outcome.themeChanged) {
                        parentSheet.dismiss()
                    } else {
                        onDeleted()
                    }
                    onProfileChanged(outcome)
                } else {
                    syncActiveProfileNameView()
                    onDeleted()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()
        dlg.show()
        showChildDialog(dlg)
    }

    // -------------------------------------------------------------------------
    // Sheet 2: Export profile
    // -------------------------------------------------------------------------

    fun showExportSheet(preselectedProfileId: String? = null) {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)

        val profiles = ClientProfileManager.listProfiles(activity)
        val active = ClientProfileManager.getActiveProfile(activity)
        var selected = profiles.firstOrNull { it.id == preselectedProfileId } ?: active

        val (sheet, root) = createSheetContainer(activity.getString(R.string.profile_export_title))
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.profile_export_select_label)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * d).toInt() }
        })

        val btnSelectProfile = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = selected.name
            isAllCaps = false
            textSize = 14f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(onSurface)
            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
            cornerRadius = (14 * d).toInt()
            icon = ContextCompat.getDrawable(activity, R.drawable.ic_chevron_down)
            iconGravity = MaterialButton.ICON_GRAVITY_END
            iconTint = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            )
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener {
                if (profiles.size <= 1) return@setOnClickListener
                val dlg = ClientDialogs.showActionMenu(
                    context = activity,
                    title = activity.getString(R.string.profile_export_select_label),
                    items = profiles.map { it.name }
                ) { pos ->
                    profiles.getOrNull(pos)?.let { picked ->
                        selected = picked
                        text = picked.name
                    }
                }
                showChildDialog(dlg)
            }
        }
        root.addView(btnSelectProfile)

        // Switch: Include keys and passwords
        val secretsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * d).toInt() }
        }
        val secretsLabelCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (10 * d).toInt()
            }
        }
        secretsLabelCol.addView(TextView(activity).apply {
            text = activity.getString(R.string.profile_export_include_secrets)
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurface)
        })
        secretsLabelCol.addView(TextView(activity).apply {
            text = activity.getString(R.string.profile_export_include_secrets_sub)
            textSize = 12f
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * d).toInt() }
        })
        val swIncludeSecrets = MaterialSwitch(activity).apply {
            isChecked = true
            minimumHeight = (48 * d).toInt()
            jumpDrawablesToCurrentState()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        secretsRow.addView(secretsLabelCol)
        secretsRow.addView(swIncludeSecrets)
        root.addView(secretsRow)

        // Password fields container
        val passBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * d).toInt() }
        }
        val (tilPass, etPass) = makePasswordField(
            hint = activity.getString(R.string.profile_export_pass_hint),
            imeAction = EditorInfo.IME_ACTION_NEXT,
            primaryColor = primaryColor,
            onSurface = onSurface,
            d = d
        )
        val (tilConfirm, etConfirm) = makePasswordField(
            hint = activity.getString(R.string.profile_export_pass_confirm_hint),
            imeAction = EditorInfo.IME_ACTION_DONE,
            primaryColor = primaryColor,
            onSurface = onSurface,
            d = d
        )
        passBox.addView(tilPass)
        passBox.addView(tilConfirm)
        root.addView(passBox)

        swIncludeSecrets.setOnCheckedChangeListener { _, checked ->
            passBox.visibility = if (checked) View.VISIBLE else View.GONE
            if (!checked) {
                tilPass.error = null
                tilConfirm.error = null
            }
        }

        var exporting = false
        val btnSave = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.profile_export_save_btn)
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimaryContainer)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary_container)
            icon = ContextCompat.getDrawable(activity, R.drawable.ic_export)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * d).toInt()
            iconSize = (18 * d).toInt()
            iconTint = ContextCompat.getColorStateList(activity, R.color.on_primary_container)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            ).apply { topMargin = (10 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
        }

        fun setBusy(busy: Boolean) {
            exporting = busy
            btnSave.isEnabled = !busy
            btnSelectProfile.isEnabled = !busy
            swIncludeSecrets.isEnabled = !busy
            etPass.isEnabled = !busy
            etConfirm.isEnabled = !busy
            sheet.setCancelable(!busy)
            btnSave.text = activity.getString(
                if (busy) R.string.profile_export_working else R.string.profile_export_save_btn
            )
        }

        btnSave.setOnClickListener {
            if (exporting) return@setOnClickListener
            val includeSecrets = swIncludeSecrets.isChecked
            val pwd = etPass.text?.toString()?.trim().orEmpty()
            val confirm = etConfirm.text?.toString()?.trim().orEmpty()
            tilPass.error = null
            tilConfirm.error = null
            if (includeSecrets) {
                if (pwd.length < ClientProfileCodec.MIN_PASSWORD_LENGTH) {
                    tilPass.error = activity.getString(
                        R.string.profile_export_pass_too_short,
                        ClientProfileCodec.MIN_PASSWORD_LENGTH
                    )
                    MotionTokens.shakeError(tilPass)
                    return@setOnClickListener
                }
                if (pwd != confirm) {
                    tilConfirm.error = activity.getString(R.string.profile_export_pass_mismatch)
                    MotionTokens.shakeError(tilConfirm)
                    return@setOnClickListener
                }
            }
            val targetProfile = selected
            val suggestedFilename = buildExportFilename(targetProfile.name)
            launchCreateDocument(suggestedFilename) { uri ->
                if (uri == null || activity.isFinishing || activity.isDestroyed) return@launchCreateDocument
                setBusy(true)
                val appCtx = activity.applicationContext
                val appVer = AppUpdater.installedVersionName(appCtx)
                val appVerCode = installedVersionCode(appCtx)
                Thread({
                    val res = runCatching {
                        val json = ClientProfileManager.exportProfileJson(
                            context = appCtx,
                            profileId = targetProfile.id,
                            appVersion = appVer,
                            appVersionCode = appVerCode,
                            includeSecrets = includeSecrets,
                            password = if (includeSecrets) pwd else null
                        ) ?: error("Profile not found")
                        val out = runCatching { appCtx.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                            ?: appCtx.contentResolver.openOutputStream(uri)
                            ?: error("Cannot open output stream")
                        out.use { stream ->
                            stream.write(json.toByteArray(Charsets.UTF_8))
                            stream.flush()
                        }
                    }
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        setBusy(false)
                        res.onSuccess {
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.toast_profile_exported, targetProfile.name),
                                Toast.LENGTH_LONG
                            ).show()
                            sheet.dismiss()
                        }.onFailure { err ->
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.err_profile_io, err.message ?: "?"),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }, "profile-export").start()
            }
        }
        root.addView(btnSave)

        showSheet(sheet)
    }

    // -------------------------------------------------------------------------
    // Sheet 3: Import profile
    // -------------------------------------------------------------------------

    fun startImportFlow() {
        launchOpenDocument { uri ->
            if (uri == null || activity.isFinishing || activity.isDestroyed) return@launchOpenDocument
            val appCtx = activity.applicationContext
            Thread({
                val readRes = runCatching { readBoundedBytes(appCtx, uri, ClientProfileCodec.MAX_FILE_BYTES + 1) }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    val bytes = readRes.getOrElse { err ->
                        showImportErrorDialog(activity.getString(R.string.err_profile_io, err.message ?: "?"))
                        return@runOnUiThread
                    }
                    val (preview, err) = ClientProfileCodec.inspectBytes(bytes)
                    if (err != null || preview == null) {
                        showImportErrorDialog(localizeImportError(err ?: ClientProfileCodec.ImportError.InvalidFile))
                        return@runOnUiThread
                    }
                    showImportSheet(bytes, preview)
                }
            }, "profile-import-inspect").start()
        }
    }

    private fun showImportErrorDialog(message: String) {
        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.profile_import_title)
            .setMessage(message)
            .setPositiveButton(R.string.btn_close, null)
            .create()
        onShowDialog(dlg)
        dlg.show()
    }

    private fun showImportSheet(
        rawBytes: ByteArray,
        preview: ClientProfileCodec.ProfileFilePreview
    ) {
        val d = activity.resources.displayMetrics.density
        val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)
        val warnColor = ContextCompat.getColor(activity, R.color.sim2)

        val existing = ClientProfileManager.listProfiles(activity)
        val active = ClientProfileManager.getActiveProfile(activity)
        val defaultBase = activity.getString(R.string.profile_default_base_name)
        val fileProfileName = preview.name.ifBlank { defaultBase }
        val resolvedNewName = ProfileNameResolver.previewNameForNew(existing, fileProfileName, defaultBase)

        val (sheet, root) = createSheetContainer(activity.getString(R.string.profile_import_title))
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        // Preview card
        val previewCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(surfaceHigh)
                cornerRadius = 12 * d
                setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
            }
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
        previewCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.profile_import_file_label)
            textSize = 11.5f
            setTextColor(onSurfaceMuted)
        })
        previewCard.addView(TextView(activity).apply {
            text = fileProfileName
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurface)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * d).toInt() }
        })
        previewCard.addView(TextView(activity).apply {
            text = "${activity.getString(R.string.profile_import_channels_label)}: ${formatSummaryPart(preview.channels, preview.turnCount)}"
            textSize = 12.5f
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        })
        previewCard.addView(TextView(activity).apply {
            text = activity.getString(
                if (preview.hasEncryptedSecrets) R.string.profile_import_secrets_encrypted
                else R.string.profile_import_secrets_excluded
            )
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (preview.hasEncryptedSecrets) primaryColor else warnColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        })
        root.addView(previewCard)

        // Optional password field when secrets are encrypted
        var tilPass: TextInputLayout? = null
        var etPass: TextInputEditText? = null
        if (preview.hasEncryptedSecrets) {
            val (til, et) = makePasswordField(
                hint = activity.getString(R.string.profile_import_pass_hint),
                imeAction = EditorInfo.IME_ACTION_DONE,
                primaryColor = primaryColor,
                onSurface = onSurface,
                d = d
            )
            tilPass = til
            etPass = et
            root.addView(til)
        }

        // Mode RadioGroup
        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.profile_import_mode_label)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt(); bottomMargin = (6 * d).toInt() }
        })

        val rgMode = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val rbNew = RadioButton(activity).apply {
            id = View.generateViewId()
            minimumHeight = (56 * d).toInt()
            setPadding((6 * d).toInt(), (8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt())
            text = buildTwoLineLabel(
                title = activity.getString(R.string.profile_import_mode_new),
                subtitle = activity.getString(R.string.profile_import_mode_new_sub, resolvedNewName),
                titleColor = onSurface,
                subColor = onSurfaceMuted
            )
            layoutParams = RadioGroup.LayoutParams(
                RadioGroup.LayoutParams.MATCH_PARENT,
                RadioGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val rbOverwrite = RadioButton(activity).apply {
            id = View.generateViewId()
            minimumHeight = (56 * d).toInt()
            setPadding((6 * d).toInt(), (8 * d).toInt(), (4 * d).toInt(), (8 * d).toInt())
            text = buildTwoLineLabel(
                title = activity.getString(R.string.profile_import_mode_overwrite),
                subtitle = activity.getString(R.string.profile_import_mode_overwrite_sub, active.name),
                titleColor = onSurface,
                subColor = onSurfaceMuted
            )
            layoutParams = RadioGroup.LayoutParams(
                RadioGroup.LayoutParams.MATCH_PARENT,
                RadioGroup.LayoutParams.WRAP_CONTENT
            )
        }
        rgMode.addView(rbNew)
        rgMode.addView(rbOverwrite)
        rgMode.check(rbNew.id)
        root.addView(rgMode)

        var importing = false
        val btnImport = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.profile_import_btn)
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimaryContainer)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary_container)
            icon = ContextCompat.getDrawable(activity, R.drawable.ic_import)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = (8 * d).toInt()
            iconSize = (18 * d).toInt()
            iconTint = ContextCompat.getColorStateList(activity, R.color.on_primary_container)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            ).apply { topMargin = (14 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
        }

        fun setBusy(busy: Boolean) {
            importing = busy
            btnImport.isEnabled = !busy
            rbNew.isEnabled = !busy
            rbOverwrite.isEnabled = !busy
            etPass?.isEnabled = !busy
            sheet.setCancelable(!busy)
            btnImport.text = activity.getString(
                if (busy) R.string.profile_import_working else R.string.profile_import_btn
            )
        }

        btnImport.setOnClickListener {
            if (importing) return@setOnClickListener
            if (ClientService.activeCallState != "idle") {
                Toast.makeText(activity, R.string.toast_finish_call_before_profile_switch, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val pwd = etPass?.text?.toString()?.trim()
            tilPass?.error = null
            if (preview.hasEncryptedSecrets && pwd.isNullOrEmpty()) {
                tilPass?.error = activity.getString(R.string.err_profile_password_required)
                tilPass?.let { MotionTokens.shakeError(it) }
                return@setOnClickListener
            }
            val createNew = rgMode.checkedRadioButtonId == rbNew.id
            setBusy(true)
            val appCtx = activity.applicationContext
            Thread({
                val (res, err) = if (createNew) {
                    ClientProfileManager.importAsNewProfile(appCtx, rawBytes, pwd, defaultBase)
                } else {
                    ClientProfileManager.importOverwriteActive(appCtx, rawBytes, pwd)
                }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    setBusy(false)
                    if (err != null || res == null) {
                        val effectiveErr = err ?: ClientProfileCodec.ImportError.InvalidFile
                        when (effectiveErr) {
                            ClientProfileCodec.ImportError.WrongPassword -> {
                                tilPass?.error = activity.getString(R.string.err_profile_wrong_password)
                                tilPass?.let { MotionTokens.shakeError(it) }
                            }
                            ClientProfileCodec.ImportError.PasswordRequired -> {
                                tilPass?.error = activity.getString(R.string.err_profile_password_required)
                                tilPass?.let { MotionTokens.shakeError(it) }
                            }
                            else -> {
                                Toast.makeText(activity, localizeImportError(effectiveErr), Toast.LENGTH_LONG).show()
                            }
                        }
                        return@runOnUiThread
                    }
                    sheet.dismiss()
                    val msg = buildString {
                        append(
                            if (createNew) {
                                activity.getString(R.string.toast_profile_imported_new, res.outcome.meta.name)
                            } else {
                                activity.getString(R.string.toast_profile_imported_overwrite, res.outcome.meta.name)
                            }
                        )
                        if (!res.secretsIncluded) {
                            append("\n")
                            append(activity.getString(R.string.toast_profile_imported_no_secrets))
                        }
                        if (res.sanitizedCount > 0) {
                            append("\n")
                            append(activity.getString(R.string.toast_profile_imported_sanitized, res.sanitizedCount))
                        }
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    onProfileChanged(res.outcome)
                }
            }, "profile-import-apply").start()
        }
        root.addView(btnImport)

        showSheet(sheet)
    }

    // -------------------------------------------------------------------------
    // Shared UI & formatting helpers
    // -------------------------------------------------------------------------

    private fun createSheetContainer(title: String): Pair<BottomSheetDialog, LinearLayout> {
        val d = activity.resources.displayMetrics.density
        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)

        val sheet = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadii = floatArrayOf(24 * d, 24 * d, 24 * d, 24 * d, 0f, 0f, 0f, 0f)
            }
            setPadding((20 * d).toInt(), (10 * d).toInt(), (20 * d).toInt(), (20 * d).toInt())
        }

        // Grabber pill (40x4dp)
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(outlineColor)
                cornerRadius = 2 * d
            }
            alpha = 0.7f
            layoutParams = LinearLayout.LayoutParams((40 * d).toInt(), (4 * d).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (10 * d).toInt()
            }
        })

        // Title + 48x48dp close button
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * d).toInt() }
        }
        header.addView(TextView(activity).apply {
            text = title
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        })
        header.addView(ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(onSurfaceMuted)
            contentDescription = activity.getString(R.string.cd_close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
            applyBorderlessRipple(this)
            layoutParams = LinearLayout.LayoutParams((48 * d).toInt(), (48 * d).toInt())
            setOnClickListener { sheet.dismiss() }
        })
        root.addView(header)

        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                dismissChildDialog()
            }
        })
        val scroll = NestedScrollView(activity).apply {
            isFillViewport = true
            addView(root)
        }
        sheet.setContentView(scroll)
        sheet.setOnShowListener {
            val bottomSheet = sheet.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
            sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            sheet.behavior.skipCollapsed = true
        }
        return sheet to root
    }

    private fun showSheet(sheet: BottomSheetDialog) {
        dismissChildDialog()
        onShowDialog(sheet)
        sheet.show()
    }

    private fun makePasswordField(
        hint: String,
        imeAction: Int,
        primaryColor: Int,
        onSurface: Int,
        d: Float
    ): Pair<TextInputLayout, TextInputEditText> {
        val til = TextInputLayout(activity).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(14 * d, 14 * d, 14 * d, 14 * d)
            boxStrokeColor = primaryColor
            this.hint = hint
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            setEndIconTintList(ContextCompat.getColorStateList(activity, R.color.on_surface_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * d).toInt() }
        }
        val et = TextInputEditText(til.context).apply {
            textSize = 14.5f
            setTextColor(onSurface)
            isSingleLine = true
            imeOptions = imeAction
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (til.error != null) til.error = null
                }
            })
        }
        til.addView(et)
        return til to et
    }

    private fun buildTwoLineLabel(
        title: String,
        subtitle: String,
        titleColor: Int,
        subColor: Int
    ): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(title)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(titleColor), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val subStart = sb.length + 1
        sb.append("\n").append(subtitle)
        sb.setSpan(RelativeSizeSpan(0.84f), subStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(subColor), subStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    private fun formatSummaryPart(channels: List<String>, turnCount: Int): String {
        if (channels.isEmpty() && turnCount <= 0) {
            return activity.getString(R.string.profile_not_configured)
        }
        val parts = mutableListOf<String>()
        if (channels.isNotEmpty()) parts.add(channels.joinToString(" · "))
        if (turnCount > 0) parts.add(activity.getString(R.string.profile_turn_count, turnCount))
        return parts.joinToString(" · ")
    }

    private fun localizeImportError(err: ClientProfileCodec.ImportError): String = when (err) {
        ClientProfileCodec.ImportError.TooLarge -> activity.getString(R.string.err_profile_too_large)
        ClientProfileCodec.ImportError.InvalidFile -> activity.getString(R.string.err_profile_invalid_file)
        is ClientProfileCodec.ImportError.UnsupportedVersion ->
            activity.getString(R.string.err_profile_unsupported_version, err.minSchema)
        ClientProfileCodec.ImportError.PasswordRequired -> activity.getString(R.string.err_profile_password_required)
        ClientProfileCodec.ImportError.WrongPassword -> activity.getString(R.string.err_profile_wrong_password)
    }

    private fun readBoundedBytes(context: android.content.Context, uri: Uri, maxBytes: Int): ByteArray {
        val stream = context.contentResolver.openInputStream(uri)
            ?: error("Cannot open selected file")
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        }
    }

    private fun installedVersionCode(context: android.content.Context): Int = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        PackageInfoCompat.getLongVersionCode(pi).toInt()
    }.getOrDefault(1)

    private fun buildExportFilename(profileName: String): String {
        val transliterated = transliterateToAscii(profileName.lowercase(Locale.ROOT))
        val slug = transliterated
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(32)
            .trim('-')
            .ifEmpty { "profile" }
        val dateStr = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        return "tone-profile-$slug-$dateStr.tone.json"
    }

    private fun transliterateToAscii(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped = CYRILLIC_MAP[ch]
            if (mapped != null) sb.append(mapped) else sb.append(ch)
        }
        return sb.toString()
    }

    private fun applySelectableForeground(view: View) {
        val tv = TypedValue()
        if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
            view.foreground = ContextCompat.getDrawable(activity, tv.resourceId)
        }
    }

    private fun applyBorderlessRipple(view: View) {
        val tv = TypedValue()
        if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true) && tv.resourceId != 0) {
            view.setBackgroundResource(tv.resourceId)
        }
    }

    private class RadioDotDrawable(
        private val active: Boolean,
        primaryColor: Int,
        inactiveColor: Int,
        private val density: Float
    ) : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = if (active) primaryColor else inactiveColor
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = primaryColor
        }

        override fun draw(canvas: Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            val outerR = (minOf(bounds.width(), bounds.height()) / 2f) - strokePaint.strokeWidth / 2f
            canvas.drawCircle(cx, cy, outerR, strokePaint)
            if (active) {
                canvas.drawCircle(cx, cy, outerR * 0.52f, fillPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class MoreVertDrawable(color: Int, private val density: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = color
        }

        override fun getIntrinsicWidth(): Int = (24 * density).toInt()
        override fun getIntrinsicHeight(): Int = (24 * density).toInt()

        override fun draw(canvas: Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            val r = 1.9f * density
            val step = 5.2f * density
            canvas.drawCircle(cx, cy - step, r, paint)
            canvas.drawCircle(cx, cy, r, paint)
            canvas.drawCircle(cx, cy + step, r, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private val CYRILLIC_MAP = mapOf(
            'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d",
            'е' to "e", 'ё' to "e", 'ж' to "zh", 'з' to "z", 'и' to "i",
            'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n",
            'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t",
            'у' to "u", 'ф' to "f", 'х' to "h", 'ц' to "ts", 'ч' to "ch",
            'ш' to "sh", 'щ' to "sch", 'ъ' to "", 'ы' to "y", 'ь' to "",
            'э' to "e", 'ю' to "yu", 'я' to "ya"
        )
    }
}
