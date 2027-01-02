package ru.gsmbridge.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import ru.gsmbridge.shared.ChargeCompatCandidate
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeCompatEngine
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.MotionTokens
import java.util.Locale

/**
 * Semi-automatic Cross-Device Battery Charge Limit Compatibility & Diagnosis Wizard (Material 3 Bottom Sheet).
 */
internal class ChargeCompatSheet(
    private val activity: AppCompatActivity
) {
    private var dialog: BottomSheetDialog? = null
    private var dismissed = false
    private var selectedSymptom: String? = null
    private var candidateIndex = 0
    private val triedKeys = LinkedHashSet<String>()
    private var rollbackProfile: ChargeControlProfile? = null
    private var manualExpanded = false
    private var limitsDirty = false
    private var updatingLimitInputs = false
    private var autoTuneAwaitStart = false
    private var wasAutoTuning = false
    private var autoTuneTimeoutNotice: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoTuneTimeoutTask = Runnable {
        if (!dismissed && autoTuneAwaitStart) {
            autoTuneAwaitStart = false
            autoTuneTimeoutNotice = activity.getString(R.string.charge_compat_autotune_no_reply)
            updateLive()
        }
    }
    private val symptomTiles = LinkedHashMap<String, CompatSheetUi.SymptomTile>()

    private lateinit var rootView: LinearLayout
    private lateinit var tvSheetTitle: TextView
    private lateinit var etLowerLimit: EditText
    private lateinit var etUpperLimit: EditText
    private lateinit var btnApplyLimits: MaterialButton
    private lateinit var banner: CompatSheetUi.BannerWidgets
    private lateinit var summaryDetails: CompatSheetUi.SummaryDetailsWidgets
    private lateinit var suggestion: CompatSheetUi.SuggestionWidgets
    private lateinit var manual: CompatSheetUi.ManualSectionWidgets
    private lateinit var tvDeviceInfo: TextView
    private lateinit var tvProfileSummary: TextView
    private lateinit var tvNodesSummary: TextView
    private lateinit var btnAutoTune: MaterialButton
    private lateinit var tvAutoTuneNote: TextView
    private lateinit var btnRollback: MaterialButton

    fun show(): BottomSheetDialog {
        val d = activity.resources.displayMetrics.density
        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)

        val sheet = BottomSheetDialog(activity)
        val root = CompatSheetUi.createRoot(activity)
        rootView = root
        val curInit = ClientService.serverChargeProfile.normalized()
        tvSheetTitle = CompatSheetUi.addHeader(
            activity,
            root,
            sheet,
            activity.getString(R.string.charge_compat_title_fmt, curInit.lowerLimitPct, curInit.upperLimitPct),
            activity.getString(R.string.charge_compat_subtitle)
        )

        banner = CompatSheetUi.addBannerCard(activity, root, R.string.charge_compat_btn_restore_now)
        banner.actionBtn.setOnClickListener {
            val ok = ClientService.instance?.forceRestoreServerCharging() == true
            Toast.makeText(
                activity,
                activity.getString(if (ok) R.string.charge_compat_toast_restored else R.string.toast_server_offline),
                Toast.LENGTH_SHORT
            ).show()
        }

        // Custom charge range card (From % / To % with −/+ steppers and direct numeric typing)
        val limitsCard = CompatSheetUi.createSurfaceHighCard(activity)
        limitsCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.charge_compat_limits_title)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * d).toInt() }
        })

        fun readTypedLimits(): Pair<Int, Int> {
            val cur = ClientService.serverChargeProfile.normalized()
            val rawLow = etLowerLimit.text?.toString()?.trim()?.toIntOrNull() ?: cur.lowerLimitPct
            val rawHigh = etUpperLimit.text?.toString()?.trim()?.toIntOrNull() ?: cur.upperLimitPct
            return rawLow to rawHigh
        }

        fun syncApplyLimitsButtonStyle(enabled: Boolean) {
            btnApplyLimits.isEnabled = enabled
            if (enabled) {
                btnApplyLimits.backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
                btnApplyLimits.setTextColor(onPrimary)
                btnApplyLimits.strokeWidth = 0
                btnApplyLimits.alpha = 1f
            } else {
                btnApplyLimits.backgroundTintList = ContextCompat.getColorStateList(activity, R.color.surface)
                btnApplyLimits.setTextColor(onSurfaceMuted)
                btnApplyLimits.strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                btnApplyLimits.strokeWidth = (1 * d).toInt().coerceAtLeast(1)
                btnApplyLimits.alpha = 0.55f
            }
        }

        fun setLimitInputs(low: Int, high: Int, markDirty: Boolean) {
            updatingLimitInputs = true
            etLowerLimit.setText(low.toString())
            etLowerLimit.setSelection(etLowerLimit.text.length)
            etUpperLimit.setText(high.toString())
            etUpperLimit.setSelection(etUpperLimit.text.length)
            updatingLimitInputs = false
            limitsDirty = markDirty
            val cur = ClientService.serverChargeProfile.normalized()
            syncApplyLimitsButtonStyle((low != cur.lowerLimitPct || high != cur.upperLimitPct) || limitsDirty)
        }

        fun buildStepperColumn(
            labelRes: Int,
            initialVal: Int,
            marginEndDp: Int,
            onAssignField: (EditText) -> Unit,
            onStep: (delta: Int) -> Unit
        ): LinearLayout {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (marginEndDp > 0) marginEnd = (marginEndDp * d).toInt()
                }
            }
            col.addView(TextView(activity).apply {
                text = activity.getString(labelRes)
                textSize = 11.5f
                setTextColor(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (5 * d).toInt() }
            })
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            fun makeStepBtn(symbol: String, delta: Int): MaterialButton =
                MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = symbol
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(onSurface)
                    strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                    cornerRadius = (12 * d).toInt()
                    insetTop = 0
                    insetBottom = 0
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams((40 * d).toInt(), (44 * d).toInt())
                    MotionTokens.attachPressSquash(this, 0.92f)
                    setOnClickListener { onStep(delta) }
                }
            val et = EditText(activity).apply {
                setText(initialVal.toString())
                inputType = InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(InputFilter.LengthFilter(2))
                gravity = Gravity.CENTER
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setTextColor(onSurface)
                setSingleLine(true)
                background = GradientDrawable().apply {
                    setColor(surfaceColor)
                    setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
                    cornerRadius = 12 * d
                }
                setPadding((4 * d).toInt(), 0, (4 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f).apply {
                    marginStart = (6 * d).toInt()
                    marginEnd = (6 * d).toInt()
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        if (updatingLimitInputs) return
                        limitsDirty = true
                        syncApplyLimitsButtonStyle(true)
                    }
                })
            }
            onAssignField(et)
            row.addView(makeStepBtn("−", -5))
            row.addView(et)
            row.addView(makeStepBtn("+", 5))
            col.addView(row)
            return col
        }

        val steppersRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        steppersRow.addView(
            buildStepperColumn(R.string.charge_compat_limit_from, curInit.lowerLimitPct, 10, { etLowerLimit = it }) { delta ->
                val (curL, curH) = readTypedLimits()
                val clampedH = curH.coerceIn(
                    ChargeCompatConstants.MIN_LOWER_PCT + ChargeCompatConstants.MIN_GAP_PCT,
                    ChargeCompatConstants.MAX_UPPER_PCT
                )
                val nextL = (curL + delta).coerceIn(
                    ChargeCompatConstants.MIN_LOWER_PCT,
                    ChargeCompatConstants.MAX_UPPER_PCT - ChargeCompatConstants.MIN_GAP_PCT
                )
                val adjustedH = maxOf(clampedH, nextL + ChargeCompatConstants.MIN_GAP_PCT)
                    .coerceAtMost(ChargeCompatConstants.MAX_UPPER_PCT)
                setLimitInputs(nextL, adjustedH, markDirty = true)
            }
        )
        steppersRow.addView(
            buildStepperColumn(R.string.charge_compat_limit_to, curInit.upperLimitPct, 0, { etUpperLimit = it }) { delta ->
                val (curL, curH) = readTypedLimits()
                val nextH = (curH + delta).coerceIn(
                    ChargeCompatConstants.MIN_LOWER_PCT + ChargeCompatConstants.MIN_GAP_PCT,
                    ChargeCompatConstants.MAX_UPPER_PCT
                )
                val adjustedL = minOf(curL, nextH - ChargeCompatConstants.MIN_GAP_PCT)
                    .coerceAtLeast(ChargeCompatConstants.MIN_LOWER_PCT)
                setLimitInputs(adjustedL, nextH, markDirty = true)
            }
        )
        limitsCard.addView(steppersRow)

        btnApplyLimits = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.charge_compat_btn_apply_limits)
            isAllCaps = false
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            cornerRadius = (12 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44 * d).toInt()
            ).apply { topMargin = (12 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener {
                if (!ClientService.phoneOnline) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val (typedL, typedH) = readTypedLimits()
                val prev = ClientService.serverChargeProfile.normalized()
                val clampedH = typedH.coerceIn(
                    ChargeCompatConstants.MIN_LOWER_PCT + ChargeCompatConstants.MIN_GAP_PCT,
                    ChargeCompatConstants.MAX_UPPER_PCT
                )
                val clampedL = typedL.coerceIn(
                    ChargeCompatConstants.MIN_LOWER_PCT,
                    clampedH - ChargeCompatConstants.MIN_GAP_PCT
                )
                val nextProf = prev.copy(
                    lowerLimitPct = clampedL,
                    upperLimitPct = clampedH,
                    autoAdapted = false
                ).normalized()
                val ok = ClientService.instance?.applyChargeCompatProfile(nextProf) == true
                if (!ok) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                rollbackProfile = prev
                etLowerLimit.clearFocus()
                etUpperLimit.clearFocus()
                setLimitInputs(nextProf.lowerLimitPct, nextProf.upperLimitPct, markDirty = false)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.charge_compat_toast_limits_applied, nextProf.lowerLimitPct, nextProf.upperLimitPct),
                    Toast.LENGTH_SHORT
                ).show()
                updateLive()
            }
        }
        limitsCard.addView(btnApplyLimits)
        syncApplyLimitsButtonStyle(false)
        root.addView(limitsCard)

        // Compact capabilities summary with collapsible technical details
        summaryDetails = CompatSheetUi.addSummaryDetailsCard(activity, root)
        tvDeviceInfo = TextView(activity).apply {
            textSize = 12f
            setLineSpacing(0f, 1.3f)
            setTextColor(onSurface)
        }
        tvProfileSummary = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.25f)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }
        tvNodesSummary = TextView(activity).apply {
            textSize = 11.5f
            setLineSpacing(0f, 1.3f)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }
        summaryDetails.detailsBody.addView(tvDeviceInfo)
        summaryDetails.detailsBody.addView(tvProfileSummary)
        summaryDetails.detailsBody.addView(tvNodesSummary)

        btnAutoTune = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.charge_compat_btn_autotune)
            isAllCaps = false
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimary)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (14 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (46 * d).toInt()
            ).apply { bottomMargin = (8 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener {
                if (!ClientService.phoneOnline) {
                    MotionTokens.shakeError(this)
                    Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val ok = ClientService.instance?.requestChargeCompatAutoTune() == true
                if (ok) {
                    autoTuneAwaitStart = true
                    autoTuneTimeoutNotice = null
                    mainHandler.removeCallbacks(autoTuneTimeoutTask)
                    mainHandler.postDelayed(autoTuneTimeoutTask, 8_000L)
                    updateLive()
                } else {
                    Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(btnAutoTune)

        tvAutoTuneNote = TextView(activity).apply {
            textSize = 12f
            fontFeatureSettings = "tnum"
            setLineSpacing(0f, 1.3f)
            setTextColor(onSurfaceMuted)
            setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.surface_high))
                setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
                cornerRadius = 12 * d
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
        root.addView(tvAutoTuneNote)

        CompatSheetUi.addSymptomGrid(
            activity = activity,
            root = root,
            labelRes = R.string.charge_compat_symptoms_label,
            items = listOf(
                CompatSheetUi.SymptomItem(ChargeCompatConstants.SYMPTOM_STUCK_NO_CHARGE, activity.getString(R.string.charge_compat_sym_stuck), R.drawable.ic_pause),
                CompatSheetUi.SymptomItem(ChargeCompatConstants.SYMPTOM_NOT_DISCHARGING, activity.getString(R.string.charge_compat_sym_no_discharge, curInit.upperLimitPct), R.drawable.ic_battery_std),
                CompatSheetUi.SymptomItem(ChargeCompatConstants.SYMPTOM_KEEPS_CHARGING, activity.getString(R.string.charge_compat_sym_over80, curInit.upperLimitPct), R.drawable.ic_bolt),
                CompatSheetUi.SymptomItem(ChargeCompatConstants.SYMPTOM_WRONG_CURRENT, activity.getString(R.string.charge_compat_sym_wrong_ma), R.drawable.ic_warning)
            ),
            targetMap = symptomTiles
        ) { symptom ->
            MotionTokens.beginExpandTransition(rootView, MotionTokens.DUR_BASE)
            selectedSymptom = if (selectedSymptom == symptom) null else symptom
            candidateIndex = 0
            updateLive()
        }

        suggestion = CompatSheetUi.addSuggestionCard(activity, root)
        btnRollback = CompatSheetUi.addRollbackButton(activity, root) { rollbackLast() }
        manual = CompatSheetUi.addManualSection(activity, root, R.string.charge_compat_manual_title) { exp ->
            manualExpanded = exp
            if (exp) rebuildManualControls()
        }

        CompatSheetUi.addUtilityAndDoneButtons(
            activity = activity,
            root = root,
            sheet = sheet,
            onProbe = {
                val ok = ClientService.instance?.requestChargeCompatProbe() == true
                Toast.makeText(
                    activity,
                    activity.getString(if (ok) R.string.charge_compat_toast_probing else R.string.toast_server_offline),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onReset = {
                val prev = ClientService.serverChargeProfile
                val ok = ClientService.instance?.resetChargeCompatProfile() == true
                if (ok) {
                    triedKeys.clear()
                    selectedSymptom = null
                    candidateIndex = 0
                    limitsDirty = false
                    rollbackProfile = prev
                }
                Toast.makeText(
                    activity,
                    activity.getString(if (ok) R.string.charge_compat_toast_reset else R.string.toast_server_offline),
                    Toast.LENGTH_SHORT
                ).show()
                updateLive()
            },
            onCopyReport = { copyAnonymizedReport() }
        )

        dialog = sheet
        CompatSheetUi.attachAndShowExpanded(activity, sheet, root)
        ClientService.instance?.requestChargeCompatState()
        updateLive()
        return sheet
    }

    fun dismiss() {
        dismissed = true
        mainHandler.removeCallbacks(autoTuneTimeoutTask)
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    fun markDismissed() {
        dismissed = true
        mainHandler.removeCallbacks(autoTuneTimeoutTask)
        dialog = null
    }

    fun updateLive() {
        if (dismissed || activity.isFinishing || activity.isDestroyed) return
        val caps = ClientService.serverChargeCapabilities
        val cur = ClientService.serverChargeProfile.normalized()
        val st = ClientService.serverChargeDiagState

        tvSheetTitle.text = activity.getString(R.string.charge_compat_title_fmt, cur.lowerLimitPct, cur.upperLimitPct)
        val noDisLabel = activity.getString(R.string.charge_compat_sym_no_discharge, cur.upperLimitPct)
        val overLabel = activity.getString(R.string.charge_compat_sym_over80, cur.upperLimitPct)
        symptomTiles[ChargeCompatConstants.SYMPTOM_NOT_DISCHARGING]?.let {
            it.label.text = noDisLabel
            it.container.contentDescription = noDisLabel
        }
        symptomTiles[ChargeCompatConstants.SYMPTOM_KEEPS_CHARGING]?.let {
            it.label.text = overLabel
            it.container.contentDescription = overLabel
        }
        if (!limitsDirty && !etLowerLimit.hasFocus() && !etUpperLimit.hasFocus()) {
            updatingLimitInputs = true
            if (etLowerLimit.text?.toString() != cur.lowerLimitPct.toString()) {
                etLowerLimit.setText(cur.lowerLimitPct.toString())
            }
            if (etUpperLimit.text?.toString() != cur.upperLimitPct.toString()) {
                etUpperLimit.setText(cur.upperLimitPct.toString())
            }
            updatingLimitInputs = false
            val d = activity.resources.displayMetrics.density
            btnApplyLimits.isEnabled = false
            btnApplyLimits.backgroundTintList = ContextCompat.getColorStateList(activity, R.color.surface)
            btnApplyLimits.setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            btnApplyLimits.strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
            btnApplyLimits.strokeWidth = (1 * d).toInt().coerceAtLeast(1)
            btnApplyLimits.alpha = 0.55f
        }

        val hasHard = st?.hasHardIssue() == true
        val hasSoft = st != null && st.detectedIssues.isNotEmpty()
        when {
            !ClientService.phoneOnline -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.surface_high, R.drawable.ic_warning, R.color.on_surface_muted,
                activity.getString(R.string.audio_compat_banner_offline_title),
                activity.getString(R.string.charge_compat_banner_offline_body),
                usePrimaryActionStyle = false
            )
            hasHard -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.sim2_bg, R.drawable.ic_warning, R.color.sim2,
                activity.getString(R.string.charge_compat_banner_hard_title),
                st!!.detectedIssues.joinToString("; ") { describeIssue(it) },
                usePrimaryActionStyle = false
            )
            hasSoft -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.sim1_bg, R.drawable.ic_warning, R.color.sim1,
                activity.getString(R.string.charge_compat_banner_warn_title),
                st!!.detectedIssues.joinToString("; ") { describeIssue(it) },
                usePrimaryActionStyle = false
            )
            else -> {
                val maStr = st?.normalizedCurrentMa?.let { ma -> "${if (ma > 0) "+$ma" else "$ma"} mA" } ?: "—"
                val pctStr = if (st != null && st.batteryPct >= 0) "${st.batteryPct}%" else "—"
                val flowLabel = when (st?.currentFlow) {
                    "CHARGING" -> activity.getString(R.string.charge_compat_flow_charging)
                    "DISCHARGING" -> activity.getString(R.string.charge_compat_flow_discharging)
                    "IDLE_BYPASS", "BYPASS" -> activity.getString(R.string.charge_compat_flow_bypass)
                    else -> st?.currentFlow ?: "—"
                }
                CompatSheetUi.applyBannerState(
                    activity, banner, R.color.primary_container, R.drawable.ic_check_circle, R.color.primary,
                    activity.getString(R.string.charge_compat_banner_ok_title),
                    activity.getString(R.string.charge_compat_banner_ok_body, pctStr, maStr, flowLabel),
                    usePrimaryActionStyle = false
                )
            }
        }

        val hasPolarityMismatch = ClientService.phoneOnline && st != null &&
            ChargeCompatConstants.ISSUE_CURRENT_POLARITY_MISMATCH in st.detectedIssues
        val showQuickRestore = ClientService.phoneOnline && st != null &&
            (ChargeCompatConstants.ISSUE_STALLED_MID_RANGE in st.detectedIssues || st.paused)
        when {
            hasPolarityMismatch -> {
                val currentEffPol = if (cur.currentPolarity != ChargeCompatConstants.POLARITY_AUTO) {
                    cur.currentPolarity
                } else {
                    st?.detectedPolarity ?: ChargeCompatConstants.POLARITY_NORMAL
                }
                val targetPol = if (currentEffPol == ChargeCompatConstants.POLARITY_INVERTED) {
                    ChargeCompatConstants.POLARITY_NORMAL
                } else {
                    ChargeCompatConstants.POLARITY_INVERTED
                }
                banner.actionBtn.visibility = View.VISIBLE
                banner.actionBtn.text = activity.getString(R.string.charge_compat_btn_invert_sign)
                banner.actionBtn.setOnClickListener {
                    val nextProf = cur.copy(currentPolarity = targetPol, autoAdapted = false).normalized()
                    val ok = ClientService.instance?.applyChargeCompatProfile(nextProf) == true
                    if (ok) rollbackProfile = cur
                    Toast.makeText(
                        activity,
                        activity.getString(if (ok) R.string.charge_compat_toast_applied else R.string.toast_server_offline),
                        Toast.LENGTH_SHORT
                    ).show()
                    updateLive()
                }
            }
            showQuickRestore -> {
                banner.actionBtn.visibility = View.VISIBLE
                banner.actionBtn.text = activity.getString(R.string.charge_compat_btn_restore_now)
                banner.actionBtn.setOnClickListener {
                    val ok = ClientService.instance?.forceRestoreServerCharging() == true
                    Toast.makeText(
                        activity,
                        activity.getString(if (ok) R.string.charge_compat_toast_restored else R.string.toast_server_offline),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            else -> banner.actionBtn.visibility = View.GONE
        }

        val activeNode = st?.activeNodeId?.takeIf { it.isNotBlank() }?.substringAfterLast('/') ?: "auto"
        val writableCount = caps?.writableNodes()?.size ?: 0
        summaryDetails.title.text = caps?.deviceModel?.ifBlank { "Tone Server" }
            ?: activity.getString(R.string.audio_compat_server_unknown)
        if (caps != null) {
            val hasNodes = writableCount > 0
            val pillLabel = when {
                !hasNodes -> activity.getString(R.string.conn_badge_unconfigured)
                cur.strategy == ChargeCompatConstants.STRATEGY_DISCHARGE -> activity.getString(R.string.charge_compat_flow_discharging)
                cur.strategy == ChargeCompatConstants.STRATEGY_BYPASS -> activity.getString(R.string.charge_compat_flow_bypass)
                else -> activity.getString(R.string.conn_badge_active)
            }
            CompatSheetUi.applyStatusPill(
                activity = activity,
                pill = summaryDetails.statusPill,
                text = pillLabel,
                bgRes = if (hasNodes) R.color.primary_container else R.color.sim2_bg,
                textRes = if (hasNodes) R.color.on_primary_container else R.color.sim2
            )
        } else {
            summaryDetails.statusPill.visibility = View.GONE
        }
        val maSummary = st?.normalizedCurrentMa?.let { ma -> "${if (ma > 0) "+$ma" else "$ma"} mA" } ?: "—"
        val modeSummary = when {
            st?.paused == true && st.mode == "discharge" -> activity.getString(R.string.charge_compat_flow_discharging)
            st?.paused == true && st.mode == "idle" -> activity.getString(R.string.charge_compat_flow_bypass)
            st?.currentFlow == "CHARGING" -> activity.getString(R.string.charge_compat_flow_charging)
            st?.currentFlow == "DISCHARGING" -> activity.getString(R.string.charge_compat_flow_discharging)
            st?.currentFlow == "IDLE_BYPASS" || st?.currentFlow == "BYPASS" -> activity.getString(R.string.charge_compat_flow_bypass)
            else -> activity.getString(R.string.conn_badge_active)
        }
        summaryDetails.subtitle.text = activity.getString(R.string.charge_compat_active_node_fmt, modeSummary, maSummary)

        tvDeviceInfo.text = if (caps != null) {
            "${caps.deviceModel.ifBlank { "Server" }} · ${caps.socFamily.uppercase(Locale.ROOT)} · ${caps.romFamily} · " +
                activity.getString(R.string.charge_compat_nodes_count_fmt, writableCount, caps.detectedCurrentUnit, caps.detectedPolarity)
        } else {
            activity.getString(R.string.audio_compat_server_unknown)
        }
        val rawPart = st?.rawCurrentValue?.let { " · raw=$it" }.orEmpty()
        tvProfileSummary.text = "${cur.shortSummary()}\nActive node: $activeNode$rawPart"
        val autoTuning = st?.autoTuneRunning == true
        val rawTuneStatus = st?.autoTuneStatus.orEmpty()
        if (autoTuning) {
            autoTuneAwaitStart = false
            autoTuneTimeoutNotice = null
            wasAutoTuning = true
            mainHandler.removeCallbacks(autoTuneTimeoutTask)
        } else if (rawTuneStatus.startsWith("done|") && (wasAutoTuning || autoTuneAwaitStart)) {
            autoTuneAwaitStart = false
            wasAutoTuning = false
            autoTuneTimeoutNotice = null
            mainHandler.removeCallbacks(autoTuneTimeoutTask)
        }

        val cleanTuneStep = when {
            rawTuneStatus.contains('/') -> rawTuneStatus.substringBefore(':').trim()
            else -> "…"
        }
        val busyTuning = autoTuning || autoTuneAwaitStart
        btnAutoTune.isEnabled = ClientService.phoneOnline && !busyTuning
        btnAutoTune.alpha = if (btnAutoTune.isEnabled) 1f else 0.65f
        btnAutoTune.text = when {
            autoTuning -> activity.getString(R.string.charge_compat_btn_autotune_running, cleanTuneStep)
            autoTuneAwaitStart -> activity.getString(R.string.charge_compat_btn_autotune_starting)
            else -> activity.getString(R.string.charge_compat_btn_autotune)
        }

        val writableLabels = caps?.writableNodes()?.joinToString(", ") { node ->
            val outcomePart = when (node.verifiedOutcome) {
                "discharge", "bypass", "ineffective", "failed" -> {
                    val vbusPart = if (node.vbusCut) " VBUS-off" else ""
                    val maPart = node.measuredMa?.let { m -> " ${if (m > 0) "+$m" else "$m"} mA" }.orEmpty()
                    "${node.verifiedOutcome}$vbusPart$maPart"
                }
                else -> node.kind
            }
            "${node.shortLabel()} ($outcomePart)"
        }.orEmpty()
        tvNodesSummary.text = if (writableLabels.isNotBlank()) {
            activity.getString(R.string.charge_compat_writable_nodes_fmt, writableLabels)
        } else {
            activity.getString(R.string.charge_compat_no_nodes_found)
        }

        val noteText = when {
            autoTuning -> activity.getString(R.string.charge_compat_autotune_progress_note, cleanTuneStep)
            autoTuneAwaitStart -> activity.getString(R.string.charge_compat_btn_autotune_starting)
            !autoTuneTimeoutNotice.isNullOrBlank() -> autoTuneTimeoutNotice
            rawTuneStatus.startsWith("done|") -> formatAutoTuneResult(rawTuneStatus)
            else -> null
        }
        if (noteText != null) {
            tvAutoTuneNote.visibility = View.VISIBLE
            tvAutoTuneNote.text = noteText
            val isWarn = !autoTuneTimeoutNotice.isNullOrBlank() || rawTuneStatus.startsWith("done|none") || rawTuneStatus.startsWith("done|error")
            tvAutoTuneNote.setTextColor(
                ContextCompat.getColor(activity, if (isWarn) R.color.sim2 else R.color.on_surface)
            )
        } else {
            tvAutoTuneNote.visibility = View.GONE
        }

        val sym = selectedSymptom
        CompatSheetUi.updateSymptomHighlights(activity, symptomTiles, sym)
        if (sym != null) {
            val queue = ChargeCompatEngine.buildCandidateQueue(
                caps = caps,
                current = cur,
                symptom = sym,
                state = st,
                triedKeys = triedKeys
            )
            suggestion.card.visibility = View.VISIBLE
            if (queue.isEmpty()) {
                suggestion.title.text = activity.getString(R.string.audio_compat_no_more_title)
                suggestion.reason.text = activity.getString(R.string.charge_compat_no_more_body)
                suggestion.diff.visibility = View.GONE
                suggestion.btnApply.visibility = View.GONE
                suggestion.btnNext.visibility = View.GONE
            } else {
                val idx = candidateIndex.coerceIn(0, queue.lastIndex)
                candidateIndex = idx
                val cand = queue[idx]
                suggestion.title.text = activity.getString(
                    R.string.audio_compat_step_fmt,
                    idx + 1,
                    queue.size,
                    describeReasonShort(cand)
                )
                suggestion.reason.text = describeReasonDetail(cand.reasonCode)
                suggestion.diff.visibility = View.VISIBLE
                suggestion.diff.text = formatDiff(cur, cand)
                suggestion.btnApply.visibility = View.VISIBLE
                suggestion.btnApply.setOnClickListener { applyCandidate(cand) }
                suggestion.btnNext.visibility = if (queue.size > 1) View.VISIBLE else View.GONE
                suggestion.btnNext.setOnClickListener {
                    candidateIndex = (idx + 1) % queue.size
                    updateLive()
                }
            }
        } else {
            suggestion.card.visibility = View.GONE
        }

        btnRollback.visibility = if (rollbackProfile != null) View.VISIBLE else View.GONE
        if (manualExpanded) rebuildManualControls()
    }

    private fun applyCandidate(cand: ChargeCompatCandidate) {
        if (!ClientService.phoneOnline) {
            Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        val (ok, okToastRes) = when (cand.action) {
            "restore_now" -> (ClientService.instance?.forceRestoreServerCharging() == true) to R.string.charge_compat_toast_restored
            "reprobe" -> (ClientService.instance?.requestChargeCompatProbe() == true) to R.string.charge_compat_toast_probing
            else -> {
                val prev = ClientService.serverChargeProfile
                val sent = ClientService.instance?.applyChargeCompatProfile(cand.profile) == true
                if (sent) {
                    rollbackProfile = prev
                    triedKeys.add(prev.profileKey())
                    triedKeys.add(cand.profile.profileKey())
                }
                sent to R.string.charge_compat_toast_applied
            }
        }
        Toast.makeText(
            activity,
            activity.getString(if (ok) okToastRes else R.string.toast_server_offline),
            Toast.LENGTH_SHORT
        ).show()
        if (ok) candidateIndex = 0
        updateLive()
    }

    private fun rollbackLast() {
        val prev = rollbackProfile ?: return
        if (!ClientService.phoneOnline) {
            Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        val ok = ClientService.instance?.applyChargeCompatProfile(prev) == true
        if (ok) rollbackProfile = null
        Toast.makeText(
            activity,
            activity.getString(if (ok) R.string.charge_compat_toast_rolled_back else R.string.toast_server_offline),
            Toast.LENGTH_SHORT
        ).show()
        updateLive()
    }

    private fun rebuildManualControls() {
        manual.body.removeAllViews()
        val cur = ClientService.serverChargeProfile
        val caps = ClientService.serverChargeCapabilities

        fun applyManual(next: ChargeControlProfile) {
            if (!ClientService.phoneOnline) {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                return
            }
            val ok = ClientService.instance?.applyChargeCompatProfile(next.copy(autoAdapted = false)) == true
            if (ok) {
                rollbackProfile = cur
            } else {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            }
            updateLive()
        }

        val strategies = listOf(
            ChargeCompatConstants.STRATEGY_AUTO,
            ChargeCompatConstants.STRATEGY_DISCHARGE,
            ChargeCompatConstants.STRATEGY_BYPASS
        )
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Strategy", cur.strategy) {
            val next = strategies[(strategies.indexOf(cur.strategy) + 1) % strategies.size]
            applyManual(cur.copy(strategy = next))
        }

        val nodeOptions = listOf("") + caps?.writableNodes()?.map { it.id }.orEmpty()
        val curNodeIdx = nodeOptions.indexOf(cur.preferredNodeId).coerceAtLeast(0)
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Preferred Node", cur.preferredNodeId.substringAfterLast('/').ifBlank { "AUTO" }) {
            val next = nodeOptions[(curNodeIdx + 1) % nodeOptions.size]
            applyManual(cur.copy(preferredNodeId = next))
        }

        val units = listOf(ChargeCompatConstants.UNIT_AUTO, ChargeCompatConstants.UNIT_UA, ChargeCompatConstants.UNIT_MA)
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Current Unit", cur.currentUnitScale) {
            val next = units[(units.indexOf(cur.currentUnitScale) + 1) % units.size]
            applyManual(cur.copy(currentUnitScale = next))
        }

        val pols = listOf(ChargeCompatConstants.POLARITY_AUTO, ChargeCompatConstants.POLARITY_NORMAL, ChargeCompatConstants.POLARITY_INVERTED)
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Current Polarity", cur.currentPolarity) {
            val next = pols[(pols.indexOf(cur.currentPolarity) + 1) % pols.size]
            applyManual(cur.copy(currentPolarity = next))
        }
    }

    private fun formatDiff(cur: ChargeControlProfile, cand: ChargeCompatCandidate): String {
        if (cand.action == "restore_now") return activity.getString(R.string.charge_compat_diff_restore)
        if (cand.action == "reprobe") return activity.getString(R.string.charge_compat_diff_reprobe)
        val n = cand.profile
        val parts = mutableListOf<String>()
        if (n.strategy != cur.strategy) parts.add("Strategy: ${cur.strategy} → ${n.strategy}")
        if (n.preferredNodeId != cur.preferredNodeId) {
            val a = cur.preferredNodeId.substringAfterLast('/').ifBlank { "auto" }
            val b = n.preferredNodeId.substringAfterLast('/').ifBlank { "auto" }
            parts.add("Node: $a → $b")
        }
        if (n.currentUnitScale != cur.currentUnitScale) parts.add("Unit: ${cur.currentUnitScale} → ${n.currentUnitScale}")
        if (n.currentPolarity != cur.currentPolarity) parts.add("Polarity: ${cur.currentPolarity} → ${n.currentPolarity}")
        return parts.joinToString("\n").ifBlank { n.shortSummary() }
    }

    private fun describeIssue(code: String): String = when (code) {
        ChargeCompatConstants.ISSUE_NO_WRITABLE_NODES -> activity.getString(R.string.charge_compat_issue_no_nodes)
        ChargeCompatConstants.ISSUE_STALLED_MID_RANGE -> activity.getString(R.string.charge_compat_issue_stalled)
        ChargeCompatConstants.ISSUE_DISCHARGE_LOOKS_LIKE_BYPASS -> activity.getString(R.string.charge_compat_issue_bypass_as_dis)
        ChargeCompatConstants.ISSUE_OVER_LIMIT_CHARGING -> activity.getString(R.string.charge_compat_issue_over_limit)
        ChargeCompatConstants.ISSUE_CURRENT_UNAVAILABLE -> activity.getString(R.string.charge_compat_issue_no_ma)
        ChargeCompatConstants.ISSUE_CURRENT_POLARITY_MISMATCH -> activity.getString(R.string.charge_compat_issue_polarity_mismatch)
        ChargeCompatConstants.ISSUE_NODE_INEFFECTIVE -> activity.getString(R.string.charge_compat_issue_ineffective)
        else -> code
    }

    private fun describeReasonShort(cand: ChargeCompatCandidate): String = when (cand.reasonCode) {
        ChargeCompatConstants.REASON_RESTORE_STALLED -> activity.getString(R.string.charge_compat_reason_restore)
        ChargeCompatConstants.REASON_SWITCH_NODE -> activity.getString(R.string.charge_compat_reason_node_fmt, cand.targetNodeLabel.ifBlank { "auto" })
        ChargeCompatConstants.REASON_SWITCH_STRATEGY_DISCHARGE -> activity.getString(R.string.charge_compat_reason_strat_dis)
        ChargeCompatConstants.REASON_SWITCH_STRATEGY_BYPASS -> activity.getString(R.string.charge_compat_reason_strat_byp)
        ChargeCompatConstants.REASON_UNIT_MA -> activity.getString(R.string.charge_compat_reason_unit_ma)
        ChargeCompatConstants.REASON_UNIT_UA -> activity.getString(R.string.charge_compat_reason_unit_ua)
        ChargeCompatConstants.REASON_POLARITY_INVERTED -> activity.getString(R.string.charge_compat_reason_pol_inv)
        ChargeCompatConstants.REASON_POLARITY_NORMAL -> activity.getString(R.string.charge_compat_reason_pol_norm)
        ChargeCompatConstants.REASON_REPROBE_NODES -> activity.getString(R.string.charge_compat_reason_reprobe)
        else -> cand.reasonCode
    }

    private fun describeReasonDetail(reason: String): String = when (reason) {
        ChargeCompatConstants.REASON_RESTORE_STALLED -> activity.getString(R.string.charge_compat_detail_restore)
        ChargeCompatConstants.REASON_SWITCH_NODE -> activity.getString(R.string.charge_compat_detail_node)
        ChargeCompatConstants.REASON_SWITCH_STRATEGY_BYPASS -> activity.getString(R.string.charge_compat_detail_bypass)
        ChargeCompatConstants.REASON_UNIT_MA,
        ChargeCompatConstants.REASON_UNIT_UA -> activity.getString(R.string.charge_compat_detail_unit)
        ChargeCompatConstants.REASON_POLARITY_INVERTED,
        ChargeCompatConstants.REASON_POLARITY_NORMAL -> activity.getString(R.string.charge_compat_detail_polarity)
        else -> activity.getString(R.string.charge_compat_detail_generic)
    }

    private fun formatAutoTuneResult(rawStatus: String): String {
        val parts = rawStatus.split('|')
        val outcome = parts.getOrNull(1).orEmpty()
        val ma = parts.getOrNull(3).orEmpty()
        val maSuffix = if (ma.isNotBlank()) " ($ma mA)" else ""
        return when (outcome) {
            "discharge" -> activity.getString(R.string.charge_compat_autotune_done_discharge, maSuffix)
            "bypass" -> activity.getString(R.string.charge_compat_autotune_done_bypass, maSuffix)
            else -> activity.getString(R.string.charge_compat_autotune_done_none)
        }
    }

    private fun copyAnonymizedReport() {
        val json = ChargeCompatEngine.buildAnonymizedReportJson(
            caps = ClientService.serverChargeCapabilities,
            profile = ClientService.serverChargeProfile,
            state = ClientService.serverChargeDiagState,
            serverVersion = ClientService.lastTelemetry?.optString("app_version").orEmpty(),
            clientVersion = AppUpdater.installedVersionName(activity)
        )
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Tone Charge Compat Report", json))
        Toast.makeText(activity, activity.getString(R.string.charge_compat_toast_report_copied), Toast.LENGTH_SHORT).show()
    }
}
