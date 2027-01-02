package ru.gsmbridge.client

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import java.util.Locale

/**
 * Unified 2-tab Material 3 Bottom Sheet combining Connection/SIM/SMS health checks (Link tab)
 * and Cross-Device Call Audio compatibility & tuning (Audio tab).
 */
internal class HealthCheckSheet(
    private val activity: AppCompatActivity,
    private val prefs: ClientPrefs,
    private val onOpenSetupWizard: () -> Unit
) {
    enum class Tab { LINK, AUDIO }
    private enum class Tone { OK, WARN, ERROR, NEUTRAL }

    private var dialog: BottomSheetDialog? = null
    private var activeTab: Tab = Tab.LINK
    private var audioStateRequested = false
    private var audioPanel: AudioCompatSheet? = null
    private var smsReport: JSONObject? = null
    private var smsChecking = false
    private var probesStartedAtMonoMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val probeSettleRefresh = Runnable { updateLive() }

    private lateinit var rootView: LinearLayout
    private lateinit var tabLinkBtn: LinearLayout
    private lateinit var tabLinkLabel: TextView
    private lateinit var tabAudioBtn: LinearLayout
    private lateinit var tabAudioLabel: TextView
    private lateinit var tabAudioBadge: View
    private lateinit var linkPanel: LinearLayout
    private lateinit var audioContainer: LinearLayout
    private lateinit var summaryCard: LinearLayout
    private lateinit var ivSummary: ImageView
    private lateinit var tvSummary: TextView
    private lateinit var secLinkBody: LinearLayout
    private lateinit var secSmsBody: LinearLayout
    private lateinit var secSystemBody: LinearLayout

    fun show(initialTab: Tab = Tab.LINK): BottomSheetDialog {
        val d = activity.resources.displayMetrics.density
        val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)

        val sheet = BottomSheetDialog(activity)
        val root = CompatSheetUi.createRoot(activity)
        rootView = root

        CompatSheetUi.addHeader(
            activity = activity,
            root = root,
            sheet = sheet,
            titleText = activity.getString(R.string.diag_health_title),
            subtitleText = activity.getString(R.string.diag_health_subtitle)
        )

        // 2-tab segmented pill bar: Link | Audio
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(surfaceHigh)
                setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(outlineColor, 72))
                cornerRadius = 22 * d
            }
            setPadding((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            ).apply { bottomMargin = (14 * d).toInt() }
        }

        fun makeTab(labelRes: Int, withBadge: Boolean, target: Tab): Triple<LinearLayout, TextView, View?> {
            val cell = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                MotionTokens.attachPressSquash(this, 0.97f)
                setOnClickListener { selectTab(target, animate = true) }
            }
            val tv = TextView(activity).apply {
                text = activity.getString(labelRes)
                textSize = 13.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            cell.addView(tv)
            val dot = if (withBadge) {
                View(activity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(ContextCompat.getColor(activity, R.color.sim2))
                    }
                    visibility = View.GONE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams((7 * d).toInt(), (7 * d).toInt()).apply {
                        marginStart = (6 * d).toInt()
                    }
                }.also { cell.addView(it) }
            } else null
            return Triple(cell, tv, dot)
        }

        val (lBtn, lTv, _) = makeTab(R.string.diag_tab_link, withBadge = false, Tab.LINK)
        val (aBtn, aTv, aDot) = makeTab(R.string.diag_tab_audio, withBadge = true, Tab.AUDIO)
        tabLinkBtn = lBtn
        tabLinkLabel = lTv
        tabAudioBtn = aBtn
        tabAudioLabel = aTv
        tabAudioBadge = aDot!!
        tabBar.addView(tabLinkBtn)
        tabBar.addView(tabAudioBtn)
        root.addView(tabBar)

        // --- Panel 1: Link / SIM / SMS / System ---
        linkPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Top summary banner
        summaryCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * d).toInt(), (11 * d).toInt(), (14 * d).toInt(), (11 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
        ivSummary = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }
        tvSummary = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        summaryCard.addView(ivSummary)
        summaryCard.addView(tvSummary)
        linkPanel.addView(summaryCard)

        fun buildSectionCard(titleRes: Int): LinearLayout {
            linkPanel.addView(TextView(activity).apply {
                text = activity.getString(titleRes)
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (4 * d).toInt()
                    bottomMargin = (6 * d).toInt()
                }
            })
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(surfaceHigh)
                    cornerRadius = 16 * d
                }
                setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (12 * d).toInt() }
            }
            linkPanel.addView(box)
            return box
        }

        secLinkBody = buildSectionCard(R.string.diag_sec_link)
        secSmsBody = buildSectionCard(R.string.diag_sec_sms)
        secSystemBody = buildSectionCard(R.string.diag_sec_system)

        // Compact test incoming SMS action inside Link tab
        linkPanel.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.btn_diag_sms_incoming)
            isAllCaps = false
            textSize = 13f
            setTextColor(onSurface)
            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
            cornerRadius = (14 * d).toInt()
            insetTop = 0
            insetBottom = 0
            setIconResource(R.drawable.ic_sms)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconSize = (18 * d).toInt()
            iconPadding = (8 * d).toInt()
            iconTint = ContextCompat.getColorStateList(activity, R.color.primary)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44 * d).toInt()
            ).apply { bottomMargin = (12 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener {
                val slot = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
                val ok = ClientService.instance?.startDiagIncomingSms(
                    simSlot = slot,
                    address = activity.getString(R.string.diag_sms_sender),
                    body = activity.getString(R.string.diag_sms_body)
                ) == true
                if (ok) {
                    Toast.makeText(activity, activity.getString(R.string.toast_diag_sms_sent), Toast.LENGTH_SHORT).show()
                } else {
                    MotionTokens.shakeError(this)
                    Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                }
            }
        })

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * d).toInt() }
        }
        val btnRepeat = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.btn_diag_repeat)
            isAllCaps = false
            textSize = 14f
            setTextColor(onSurface)
            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply {
                marginEnd = (10 * d).toInt()
            }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { triggerFreshChecks() }
        }
        val btnDone = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.btn_diag_done)
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimary)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f)
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { sheet.dismiss() }
        }
        actionRow.addView(btnRepeat)
        actionRow.addView(btnDone)
        linkPanel.addView(actionRow)
        root.addView(linkPanel)

        // --- Panel 2: Audio Compatibility & Tuning ---
        val audio = AudioCompatSheet(activity = activity, prefs = prefs)
        audioPanel = audio
        audioContainer = audio.buildContent(root, sheet)
        root.addView(audioContainer)

        dialog = sheet
        CompatSheetUi.attachAndShowExpanded(activity, sheet, root)
        triggerFreshChecks()
        selectTab(initialTab, animate = false)
        return sheet
    }

    private fun selectTab(tab: Tab, animate: Boolean) {
        activeTab = tab
        if (animate) MotionTokens.beginExpandTransition(rootView, MotionTokens.DUR_FAST)
        linkPanel.visibility = if (tab == Tab.LINK) View.VISIBLE else View.GONE
        audioContainer.visibility = if (tab == Tab.AUDIO) View.VISIBLE else View.GONE
        styleTabs()
        if (tab == Tab.AUDIO) {
            if (!audioStateRequested) {
                audioStateRequested = true
                ClientService.instance?.requestAudioCompatState()
            }
            audioPanel?.updateLive()
        } else {
            render()
        }
    }

    private fun styleTabs() {
        val d = activity.resources.displayMetrics.density
        val primary = ContextCompat.getColor(activity, R.color.primary)
        val primaryContainer = ContextCompat.getColor(activity, R.color.primary_container)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val strokeW = (1 * d).toInt().coerceAtLeast(1)

        fun applyPill(btn: LinearLayout, label: TextView, selected: Boolean) {
            btn.isSelected = selected
            btn.background = if (selected) {
                GradientDrawable().apply {
                    setColor(primaryContainer)
                    setStroke(strokeW, ColorUtils.setAlphaComponent(primary, 96))
                    cornerRadius = 18 * d
                }
            } else null
            label.setTextColor(if (selected) onPrimaryContainer else onSurfaceMuted)
            label.typeface = Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        applyPill(tabLinkBtn, tabLinkLabel, activeTab == Tab.LINK)
        applyPill(tabAudioBtn, tabAudioLabel, activeTab == Tab.AUDIO)
        tabAudioBadge.visibility = if (ClientService.pendingHardAudioFailure) View.VISIBLE else View.GONE
    }

    fun markDismissed() {
        mainHandler.removeCallbacks(probeSettleRefresh)
        audioPanel?.markDismissed()
        audioPanel = null
        dialog = null
    }

    fun isShowing(): Boolean = dialog?.isShowing == true

    fun dismiss() {
        mainHandler.removeCallbacks(probeSettleRefresh)
        audioPanel?.markDismissed()
        audioPanel = null
        dialog?.dismiss()
        dialog = null
    }

    fun updateLive() {
        if (!isShowing() || activity.isFinishing || activity.isDestroyed) return
        styleTabs()
        render()
        audioPanel?.updateLive()
    }

    fun updateAudioLive() {
        if (!isShowing() || activity.isFinishing || activity.isDestroyed) return
        styleTabs()
        audioPanel?.updateLive()
    }

    fun onSmsReport(report: JSONObject) {
        smsReport = report
        smsChecking = false
        updateLive()
    }

    private fun triggerFreshChecks() {
        probesStartedAtMonoMs = SharedHelpers.monoMs()
        ClientService.instance?.probeAllChannelsAsync(force = true)
        smsReport = null
        smsChecking = ClientService.phoneOnline && ClientService.instance?.requestDiagSmsCheck() == true
        mainHandler.removeCallbacks(probeSettleRefresh)
        mainHandler.postDelayed(probeSettleRefresh, 3_600L)
        render()
    }

    private fun render() {
        val d = activity.resources.displayMetrics.density
        val mode = prefs.connectionMode
        val modeTitle = TransportProfile.shortTitle(mode)
        val online = ClientService.phoneOnline
        val connected = ClientService.connected
        val t = ClientService.lastTelemetry

        var warnings = 0
        var hardErrors = 0

        // --- 1. Connection & channels ---
        secLinkBody.removeAllViews()
        val (linkText, linkTone) = when {
            online -> activity.getString(R.string.diag_val_online_fmt, modeTitle) to Tone.OK
            connected -> {
                warnings++
                activity.getString(R.string.diag_val_wait_fmt, modeTitle) to Tone.WARN
            }
            else -> {
                hardErrors++
                activity.getString(R.string.diag_val_offline_fmt, modeTitle) to Tone.ERROR
            }
        }
        secLinkBody.addView(buildStatusRow(activity.getString(R.string.diag_lbl_channel), linkText, linkTone))

        val (callsText, callsTone) = when {
            mode == "p2p" -> activity.getString(R.string.diag_val_calls_p2p) to Tone.OK
            mode == "cf" || mode == "vps" -> {
                val hasTurn = if (mode == "vps") {
                    ClientService.vpsDynamicHasTurn == true
                } else {
                    prefs.hasEnabledTurnForChannel("cf", ClientService.cfDynamicHasTurn)
                }
                if (hasTurn) {
                    activity.getString(R.string.diag_val_calls_relay_ok, modeTitle) to Tone.OK
                } else {
                    warnings++
                    activity.getString(R.string.diag_val_calls_relay_no_turn, modeTitle) to Tone.WARN
                }
            }
            ClientService.isToneRelayCallBlocked(prefs) -> {
                warnings++
                activity.getString(R.string.diag_val_calls_mqtt_blocked) to Tone.WARN
            }
            else -> activity.getString(R.string.diag_val_calls_mqtt_ok) to Tone.OK
        }
        secLinkBody.addView(buildDivider(d))
        secLinkBody.addView(buildStatusRow(activity.getString(R.string.diag_lbl_calls), callsText, callsTone))

        val configured = prefs.getTransportProfiles().filter { it.isValidForClient() }
        if (configured.isNotEmpty()) {
            secLinkBody.addView(buildDivider(d))
            secLinkBody.addView(buildLatencyRow(configured, mode, online, d))
        }

        // --- 2. SIM & SMS on server ---
        secSmsBody.removeAllViews()
        when {
            !online -> {
                secSmsBody.addView(buildStatusRow(null, activity.getString(R.string.diag_val_sms_offline), Tone.NEUTRAL))
            }
            smsChecking -> {
                secSmsBody.addView(buildLoadingRow(activity.getString(R.string.diag_val_sms_checking), d))
            }
            smsReport == null -> {
                secSmsBody.addView(buildStatusRow(null, activity.getString(R.string.diag_val_sms_offline), Tone.NEUTRAL))
            }
            smsReport!!.optBoolean("timeout", false) -> {
                warnings++
                secSmsBody.addView(buildStatusRow(null, activity.getString(R.string.diag_val_sms_timeout), Tone.WARN))
            }
            else -> {
                val report = smsReport!!
                val sims = report.optJSONArray("sims")
                var addedRows = 0
                if (sims == null || sims.length() == 0) {
                    warnings++
                    secSmsBody.addView(buildStatusRow("SIM", activity.getString(R.string.diag_val_no_sims), Tone.WARN))
                    addedRows++
                } else {
                    for (i in 0 until sims.length()) {
                        val s = sims.optJSONObject(i) ?: continue
                        val slot = s.optInt("sim_slot", i) + 1
                        val carrier = s.optString("carrier").trim()
                        val simLabel = if (carrier.isNotEmpty()) "SIM $slot · $carrier" else "SIM $slot"
                        val ready = s.optBoolean("sms_manager_ok", false)
                        if (!ready) warnings++
                        if (addedRows > 0) secSmsBody.addView(buildDivider(d))
                        secSmsBody.addView(
                            buildStatusRow(
                                label = simLabel,
                                value = activity.getString(if (ready) R.string.diag_val_sim_ready else R.string.diag_val_sim_err),
                                tone = if (ready) Tone.OK else Tone.ERROR
                            )
                        )
                        addedRows++
                    }
                }

                val permSend = report.optBoolean("perm_send", false)
                val permReceive = report.optBoolean("perm_receive", false)
                val permRead = report.optBoolean("perm_read", false)
                val airplane = report.optBoolean("airplane_mode", false)
                val allPerms = permSend && permReceive && permRead

                if (addedRows > 0) secSmsBody.addView(buildDivider(d))
                if (allPerms && !airplane) {
                    secSmsBody.addView(
                        buildStatusRow(
                            label = activity.getString(R.string.diag_lbl_sms_perms),
                            value = activity.getString(R.string.diag_val_sms_perms_air_ok),
                            tone = Tone.OK
                        )
                    )
                } else {
                    if (!allPerms) {
                        hardErrors++
                        val missing = buildList {
                            if (!permSend) add("SEND_SMS")
                            if (!permReceive) add("RECEIVE_SMS")
                            if (!permRead) add("READ_SMS")
                        }.joinToString(", ")
                        secSmsBody.addView(
                            buildStatusRow(
                                label = activity.getString(R.string.diag_lbl_sms_perms),
                                value = activity.getString(R.string.diag_val_sms_perms_miss, missing),
                                tone = Tone.ERROR
                            )
                        )
                    }
                    if (airplane) {
                        hardErrors++
                        if (!allPerms) secSmsBody.addView(buildDivider(d))
                        secSmsBody.addView(
                            buildStatusRow(
                                label = null,
                                value = activity.getString(R.string.diag_val_sms_airplane_on),
                                tone = Tone.ERROR
                            )
                        )
                    }
                }
            }
        }

        // --- 3. Server & client ---
        secSystemBody.removeAllViews()
        val (audioText, audioTone) = when {
            !online || t == null || !t.has("priv_audio_ready") ->
                activity.getString(R.string.diag_val_audio_unknown) to Tone.NEUTRAL
            t.optBoolean("priv_audio_ready") ->
                activity.getString(R.string.diag_val_audio_ok) to Tone.OK
            else -> {
                hardErrors++
                activity.getString(R.string.diag_val_audio_missing) to Tone.ERROR
            }
        }
        secSystemBody.addView(buildStatusRow(activity.getString(R.string.diag_lbl_audio), audioText, audioTone))

        if (online && t != null && t.has("battery_pct")) {
            val pct = t.optInt("battery_pct")
            val temp = t.optDouble("battery_temp_c", 0.0)
            val chargeMode = t.optString("charge_limit_mode").trim()
            val paused = t.optBoolean("charge_limit_paused", false)
            val isCharging = t.optBoolean("is_charging", false)
            val chargeLimitActive = t.optBoolean("charge_limit_enabled", false)
            val (lowerPct, upperPct) = ClientService.serverChargeProfile.limitsFromTelemetry(t)
            val ma = if (t.has("battery_current_ma") && !t.isNull("battery_current_ma")) {
                " (${t.optInt("battery_current_ma")} mA)"
            } else ""
            val modeText = when {
                paused && chargeMode == "discharge" -> activity.getString(R.string.charge_status_discharge, lowerPct, ma)
                paused && chargeMode == "idle" -> activity.getString(R.string.charge_status_idle, ma)
                isCharging -> activity.getString(R.string.charge_status_charging, upperPct, ma)
                else -> "${String.format(Locale.US, "%.1f", temp)}°C"
            }
            val batWarn = pct <= 15 || temp >= 42.0
            if (batWarn) warnings++
            val batIconRes = when {
                chargeLimitActive && paused -> R.drawable.ic_eco
                isCharging -> R.drawable.ic_bolt
                else -> R.drawable.ic_battery_std
            }
            secSystemBody.addView(buildDivider(d))
            secSystemBody.addView(
                buildStatusRow(
                    label = activity.getString(R.string.diag_lbl_battery),
                    value = "$pct% · $modeText",
                    tone = if (batWarn) Tone.WARN else Tone.OK,
                    customIconRes = batIconRes
                )
            )
        }

        val missingPerms = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missingPerms.add(activity.getString(R.string.perm_mic))
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(activity.getString(R.string.perm_notifications))
        }
        secSystemBody.addView(buildDivider(d))
        if (missingPerms.isEmpty()) {
            secSystemBody.addView(
                buildStatusRow(
                    label = activity.getString(R.string.diag_lbl_client_perms),
                    value = activity.getString(R.string.diag_val_perms_ok),
                    tone = Tone.OK
                )
            )
        } else {
            warnings++
            secSystemBody.addView(
                buildStatusRow(
                    label = activity.getString(R.string.diag_lbl_client_perms),
                    value = activity.getString(R.string.diag_val_perms_missing, missingPerms.joinToString(", ")),
                    tone = Tone.WARN
                )
            )
            secSystemBody.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
                text = activity.getString(R.string.btn_diag_open_wizard)
                isAllCaps = false
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.on_primary_container))
                backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary_container)
                cornerRadius = (18 * d).toInt()
                insetTop = 0
                insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (38 * d).toInt()
                ).apply {
                    marginStart = (28 * d).toInt()
                    topMargin = (4 * d).toInt()
                    bottomMargin = (2 * d).toInt()
                }
                setOnClickListener {
                    dismiss()
                    onOpenSetupWizard()
                }
            })
        }

        // --- Summary Banner ---
        val totalIssues = warnings + hardErrors
        val (sumBg, sumFg, sumIcon, sumText) = when {
            !online -> Quad(R.color.danger_bg, R.color.danger_text, R.drawable.ic_error, activity.getString(R.string.diag_summary_offline))
            hardErrors > 0 -> Quad(R.color.danger_bg, R.color.danger_text, R.drawable.ic_error, activity.getString(R.string.diag_summary_warn, totalIssues))
            warnings > 0 -> Quad(R.color.sim2_bg, R.color.sim2, R.drawable.ic_warning, activity.getString(R.string.diag_summary_warn, totalIssues))
            smsChecking -> Quad(R.color.primary_container, R.color.on_primary_container, R.drawable.ic_check_circle, activity.getString(R.string.diag_summary_checking))
            else -> Quad(R.color.primary_container, R.color.on_primary_container, R.drawable.ic_check_circle, activity.getString(R.string.diag_summary_ok))
        }
        summaryCard.background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(activity, sumBg))
            cornerRadius = 14 * d
        }
        ivSummary.setImageResource(sumIcon)
        ivSummary.setColorFilter(ContextCompat.getColor(activity, sumFg))
        tvSummary.text = sumText
        tvSummary.setTextColor(ContextCompat.getColor(activity, sumFg))
    }

    private fun buildLatencyRow(
        configured: List<TransportProfile>,
        activeMode: String,
        online: Boolean,
        d: Float
    ): View {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }
        wrap.addView(TextView(activity).apply {
            text = activity.getString(R.string.diag_lbl_pings)
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * d).toInt() }
        })

        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val okColor = ContextCompat.getColor(activity, R.color.success)
        val warnColor = ContextCompat.getColor(activity, R.color.sim2)
        val mutedColor = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val nowMono = SharedHelpers.monoMs()
        val recentlyTriggered = (nowMono - probesStartedAtMonoMs) < 3_500L

        val rowsChunked = configured.chunked(2)
        rowsChunked.forEachIndexed { rIdx, pair ->
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (rIdx > 0) topMargin = (6 * d).toInt() }
            }
            pair.forEachIndexed { cIdx, prof ->
                val pr = ClientService.channelProbes[prof.type]
                val isCurrentOnline = online && prof.type == activeMode
                val isFresh = pr != null && pr.checkedAtMonoMs >= probesStartedAtMonoMs - 200L
                val (valText, valColor) = when {
                    pr != null && pr.ok && pr.rttMs > 0L -> "${pr.rttMs} ms" to okColor
                    isCurrentOnline -> activity.getString(R.string.diag_val_active_online_ping) to okColor
                    !isFresh && recentlyTriggered -> activity.getString(R.string.diag_val_probing) to mutedColor
                    pr != null && !pr.ok -> activity.getString(R.string.conn_relay_probe_err) to warnColor
                    else -> activity.getString(R.string.diag_val_probing) to mutedColor
                }
                val chip = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(surfaceColor)
                        cornerRadius = 10 * d
                    }
                    setPadding((10 * d).toInt(), (7 * d).toInt(), (10 * d).toInt(), (7 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (cIdx > 0) marginStart = (6 * d).toInt()
                    }
                }
                chip.addView(TextView(activity).apply {
                    text = TransportProfile.shortTitle(prof.type)
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (6 * d).toInt()
                    }
                })
                chip.addView(TextView(activity).apply {
                    text = valText
                    textSize = 12f
                    setTextColor(valColor)
                    maxLines = 1
                    fontFeatureSettings = "tnum"
                })
                line.addView(chip)
            }
            if (pair.size == 1) {
                line.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = (6 * d).toInt() }
                })
            }
            wrap.addView(line)
        }
        return wrap
    }

    private fun buildStatusRow(
        label: String?,
        value: String,
        tone: Tone,
        customIconRes: Int? = null
    ): View {
        val d = activity.resources.displayMetrics.density
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
        }
        val iconColorRes = when (tone) {
            Tone.OK -> R.color.success
            Tone.WARN -> R.color.sim2
            Tone.ERROR -> R.color.danger_text
            Tone.NEUTRAL -> R.color.on_surface_muted
        }
        val iconRes = customIconRes ?: when (tone) {
            Tone.OK -> R.drawable.ic_check_circle
            Tone.WARN -> R.drawable.ic_warning
            Tone.ERROR -> R.drawable.ic_error
            Tone.NEUTRAL -> R.drawable.ic_warning
        }
        row.addView(ImageView(activity).apply {
            setImageResource(iconRes)
            setColorFilter(ContextCompat.getColor(activity, iconColorRes))
            layoutParams = LinearLayout.LayoutParams((18 * d).toInt(), (18 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        })
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (!label.isNullOrBlank()) {
            col.addView(TextView(activity).apply {
                text = label
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            })
        }
        col.addView(TextView(activity).apply {
            text = value
            textSize = 13.5f
            fontFeatureSettings = "tnum"
            setTextColor(
                ContextCompat.getColor(
                    activity,
                    when (tone) {
                        Tone.ERROR -> R.color.danger_text
                        Tone.WARN -> R.color.sim2
                        Tone.NEUTRAL -> R.color.on_surface_muted
                        Tone.OK -> R.color.on_surface
                    }
                )
            )
        })
        row.addView(col)
        return row
    }

    private fun buildLoadingRow(text: String, d: Float): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
        addView(ProgressBar(activity).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams((18 * d).toInt(), (18 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        })
        addView(TextView(activity).apply {
            this.text = text
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
        })
    }

    private fun buildDivider(d: Float): View = View(activity).apply {
        setBackgroundColor(ContextCompat.getColor(activity, R.color.outline))
        alpha = 0.4f
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (1 * d).toInt().coerceAtLeast(1)
        )
    }

    private data class Quad(val bg: Int, val fg: Int, val icon: Int, val text: String)
}
