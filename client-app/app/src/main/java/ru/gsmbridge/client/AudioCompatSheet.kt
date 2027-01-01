package ru.gsmbridge.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import ru.gsmbridge.shared.AudioCompatCandidate
import ru.gsmbridge.shared.AudioCompatConstants
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ClientAudioProfile
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.ServerAudioProfile
import ru.gsmbridge.shared.SharedHelpers
import java.util.Locale

/**
 * Semi-automatic Cross-Device Audio Compatibility & Diagnosis Wizard (Material 3 Bottom Sheet).
 */
internal class AudioCompatSheet(
    private val activity: AppCompatActivity,
    private val prefs: ClientPrefs
) {
    private var dialog: BottomSheetDialog? = null
    private var dismissed = false
    private var selectedSymptom: String? = null
    private var candidateIndex = 0
    private var rollbackServerProfile: ServerAudioProfile? = null
    private var rollbackClientProfile: ClientAudioProfile? = null
    private var manualExpanded = false
    private val symptomTiles = LinkedHashMap<String, CompatSheetUi.SymptomTile>()

    private lateinit var rootView: LinearLayout
    private lateinit var banner: CompatSheetUi.BannerWidgets
    private lateinit var summaryDetails: CompatSheetUi.SummaryDetailsWidgets
    private lateinit var suggestion: CompatSheetUi.SuggestionWidgets
    private lateinit var manual: CompatSheetUi.ManualSectionWidgets
    private lateinit var tvDeviceInfo: TextView
    private lateinit var tvProfileSummary: TextView
    private lateinit var tvLastCallSummary: TextView
    private lateinit var btnRollback: MaterialButton

    fun show(): BottomSheetDialog {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)

        val sheet = BottomSheetDialog(activity)
        val root = CompatSheetUi.createRoot(activity)
        rootView = root
        CompatSheetUi.addHeader(
            activity,
            root,
            sheet,
            activity.getString(R.string.audio_compat_title),
            activity.getString(R.string.audio_compat_subtitle)
        )

        banner = CompatSheetUi.addBannerCard(activity, root, R.string.audio_compat_btn_apply_fix)
        banner.dismissBtn.setOnClickListener {
            val svc = ClientService.instance
            if (svc != null) {
                svc.dismissAudioCompatAlert()
            } else {
                ClientService.pendingHardAudioFailure = false
                ClientService.lastMergedCallReport?.timestampMs?.takeIf { it > 0L }?.let {
                    ClientService.dismissedAudioReportTs = it
                }
            }
            Toast.makeText(activity, activity.getString(R.string.audio_compat_toast_alert_dismissed), Toast.LENGTH_SHORT).show()
            MotionTokens.beginExpandTransition(rootView, MotionTokens.DUR_BASE)
            updateLive()
        }

        // Compact device-pair & last-call summary with collapsible technical details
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
        tvLastCallSummary = TextView(activity).apply {
            textSize = 12f
            fontFeatureSettings = "tnum"
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }
        summaryDetails.detailsBody.addView(tvDeviceInfo)
        summaryDetails.detailsBody.addView(tvProfileSummary)
        summaryDetails.detailsBody.addView(tvLastCallSummary)

        CompatSheetUi.addSymptomGrid(
            activity = activity,
            root = root,
            labelRes = R.string.audio_compat_symptoms_label,
            items = listOf(
                CompatSheetUi.SymptomItem(AudioCompatConstants.SYMPTOM_NO_RX, activity.getString(R.string.audio_compat_sym_no_rx), R.drawable.ic_speaker),
                CompatSheetUi.SymptomItem(AudioCompatConstants.SYMPTOM_NO_TX, activity.getString(R.string.audio_compat_sym_no_tx), R.drawable.ic_mic_off),
                CompatSheetUi.SymptomItem(AudioCompatConstants.SYMPTOM_ECHO, activity.getString(R.string.audio_compat_sym_echo), R.drawable.ic_headset),
                CompatSheetUi.SymptomItem(AudioCompatConstants.SYMPTOM_DISTORTED, activity.getString(R.string.audio_compat_sym_distorted), R.drawable.ic_warning)
            ),
            targetMap = symptomTiles
        ) { symptom ->
            MotionTokens.beginExpandTransition(rootView, MotionTokens.DUR_BASE)
            selectedSymptom = if (selectedSymptom == symptom) null else symptom
            candidateIndex = 0
            updateLive()
        }

        suggestion = CompatSheetUi.addSuggestionCard(activity, root)
        btnRollback = CompatSheetUi.addRollbackButton(activity, root) { rollbackLastChange() }
        manual = CompatSheetUi.addManualSection(activity, root, R.string.audio_compat_manual_title) { exp ->
            manualExpanded = exp
            if (exp) rebuildManualControls()
        }

        // Optional network / TURN / ringtone echo test card
        val echoCard = CompatSheetUi.createSurfaceHighCard(activity)
        echoCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.audio_compat_echo_title)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
        })
        echoCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.audio_compat_echo_note)
            textSize = 12f
            setLineSpacing(0f, 1.35f)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        })

        val echoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * d).toInt() }
        }
        fun makeEchoBtn(labelRes: Int, iconRes: Int, marginEndDp: Int, onRun: () -> Boolean): MaterialButton =
            MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = activity.getString(labelRes)
                isAllCaps = false
                textSize = 13f
                setTextColor(onSurface)
                strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                cornerRadius = (12 * d).toInt()
                insetTop = 0
                insetBottom = 0
                setIconResource(iconRes)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconSize = (18 * d).toInt()
                iconPadding = (6 * d).toInt()
                iconTint = ContextCompat.getColorStateList(activity, R.color.primary)
                layoutParams = LinearLayout.LayoutParams(0, (46 * d).toInt(), 1f).apply {
                    if (marginEndDp > 0) marginEnd = (marginEndDp * d).toInt()
                }
                MotionTokens.attachPressSquash(this, 0.96f)
                setOnClickListener {
                    if (ClientService.isToneRelayCallBlocked(prefs)) {
                        MotionTokens.shakeError(this)
                        Toast.makeText(activity, activity.getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                    } else if (onRun()) {
                        sheet.dismiss()
                    } else {
                        MotionTokens.shakeError(this)
                        Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        echoRow.addView(makeEchoBtn(R.string.btn_diag_tile_incoming, R.drawable.ic_call_in, 8) {
            ClientService.instance?.startDiagIncomingCall() == true
        })
        echoRow.addView(makeEchoBtn(R.string.btn_diag_tile_outgoing, R.drawable.ic_call_out, 0) {
            ClientService.instance?.startDiagOutgoingCall() == true
        })
        echoCard.addView(echoRow)
        root.addView(echoCard)

        CompatSheetUi.addUtilityAndDoneButtons(
            activity = activity,
            root = root,
            sheet = sheet,
            onProbe = {
                val ok = ClientService.instance?.requestAudioCompatProbe() == true
                Toast.makeText(
                    activity,
                    activity.getString(if (ok) R.string.audio_compat_toast_probing else R.string.toast_server_offline),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onReset = {
                val prevSrv = ClientService.serverAudioProfile
                val prevCli = prefs.clientAudioProfile
                val ok = ClientService.instance?.resetAudioCompatProfiles() == true
                if (ok) {
                    selectedSymptom = null
                    candidateIndex = 0
                    rollbackServerProfile = prevSrv
                    rollbackClientProfile = prevCli
                }
                Toast.makeText(
                    activity,
                    activity.getString(if (ok) R.string.audio_compat_toast_reset else R.string.toast_server_offline),
                    Toast.LENGTH_SHORT
                ).show()
                updateLive()
            },
            onCopyReport = { copyAnonymizedReport() }
        )

        dialog = sheet
        CompatSheetUi.attachAndShowExpanded(activity, sheet, root)
        ClientService.instance?.requestAudioCompatState()
        updateLive()
        return sheet
    }

    fun dismiss() {
        dismissed = true
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    fun markDismissed() {
        dismissed = true
        dialog = null
    }

    fun updateLive() {
        if (dismissed || activity.isFinishing || activity.isDestroyed) return
        val caps = ClientService.serverAudioCapabilities
        val curServer = ClientService.serverAudioProfile
        val curClient = prefs.clientAudioProfile
        val report = ClientService.lastMergedCallReport

        val triedSnapshot = synchronized(ClientService.triedAudioPairKeys) {
            ClientService.triedAudioPairKeys.toSet()
        }
        val reportDismissed = report != null &&
            report.timestampMs > 0L &&
            report.timestampMs == ClientService.dismissedAudioReportTs
        val hasHard = !reportDismissed && report?.hasHardTechnicalFailure() == true
        val hasSoftIssue = !reportDismissed && report != null && report.detectedIssues.isNotEmpty()

        val hardCandidates = if (hasHard) {
            AudioCompatEngine.buildCandidateQueue(
                caps = caps,
                currentServer = curServer,
                currentClient = curClient,
                symptom = AudioCompatConstants.SYMPTOM_AUTO_HARD_FAIL,
                report = report,
                triedKeys = triedSnapshot
            )
        } else emptyList()

        when {
            hasHard -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.sim2_bg, R.drawable.ic_warning, R.color.sim2,
                activity.getString(R.string.audio_compat_banner_hard_title),
                report!!.detectedIssues.joinToString("; ") { describeIssue(it) },
                usePrimaryActionStyle = false
            )
            hasSoftIssue -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.sim1_bg, R.drawable.ic_warning, R.color.sim1,
                activity.getString(R.string.audio_compat_banner_warn_title),
                report!!.detectedIssues.joinToString("; ") { describeIssue(it) },
                usePrimaryActionStyle = false
            )
            !ClientService.phoneOnline -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.surface_high, R.drawable.ic_warning, R.color.on_surface_muted,
                activity.getString(R.string.audio_compat_banner_offline_title),
                activity.getString(R.string.audio_compat_banner_offline_body),
                usePrimaryActionStyle = false
            )
            else -> CompatSheetUi.applyBannerState(
                activity, banner, R.color.primary_container, R.drawable.ic_check_circle, R.color.primary,
                activity.getString(R.string.audio_compat_banner_ok_title),
                activity.getString(R.string.audio_compat_banner_ok_body),
                usePrimaryActionStyle = true
            )
        }

        val topHard = hardCandidates.firstOrNull()
        if (hasHard && topHard != null) {
            banner.actionBtn.visibility = View.VISIBLE
            banner.actionBtn.text = activity.getString(
                R.string.audio_compat_btn_apply_fix_fmt,
                describeReasonShort(topHard.reasonCode)
            )
            banner.actionBtn.setOnClickListener { applyCandidate(topHard) }
        } else {
            banner.actionBtn.visibility = View.GONE
        }
        banner.dismissBtn.visibility = if (hasHard || hasSoftIssue) View.VISIBLE else View.GONE

        // Compact scannable device-pair header + GSM status pill
        val cliModel = Build.MODEL.orEmpty().ifBlank { "Android" }
        summaryDetails.title.text = if (caps != null) {
            "${caps.deviceModel.ifBlank { "Tone Server" }} ↔ $cliModel"
        } else {
            activity.getString(R.string.audio_compat_server_unknown)
        }
        if (caps != null) {
            val gsmReady = caps.privAudioReady && caps.hasTelephonyTxDevice
            CompatSheetUi.applyStatusPill(
                activity = activity,
                pill = summaryDetails.statusPill,
                text = activity.getString(
                    if (gsmReady) R.string.audio_compat_chip_gsm_ready else R.string.audio_compat_chip_gsm_warn
                ),
                bgRes = if (gsmReady) R.color.primary_container else R.color.sim2_bg,
                textRes = if (gsmReady) R.color.on_primary_container else R.color.sim2
            )
        } else {
            summaryDetails.statusPill.visibility = View.GONE
        }
        val dirLabel = when (report?.direction) {
            "incoming" -> activity.getString(R.string.btn_diag_tile_incoming).lowercase(Locale.getDefault())
            "outgoing" -> activity.getString(R.string.btn_diag_tile_outgoing).lowercase(Locale.getDefault())
            else -> report?.direction.orEmpty()
        }
        summaryDetails.subtitle.text = when {
            report == null -> activity.getString(R.string.audio_compat_no_call_yet)
            reportDismissed || report.detectedIssues.isEmpty() -> activity.getString(
                R.string.audio_compat_last_call_clean_fmt,
                dirLabel,
                report.durationSec
            )
            else -> activity.getString(
                R.string.audio_compat_last_call_issue_fmt,
                dirLabel,
                report.durationSec,
                report.detectedIssues.size
            )
        }

        // Full raw HAL / profile / RTP details inside collapsible drawer
        val srvLabel = if (caps != null) {
            val rates = if (caps.telephonyTxRates.isNotEmpty()) {
                caps.telephonyTxRates.joinToString("/") { "${it / 1000}k" }
            } else "auto"
            val ch = when {
                caps.telephonyTxStereo && caps.telephonyTxMono -> "stereo/mono"
                caps.telephonyTxStereo -> "stereo"
                else -> "mono"
            }
            val tel = if (caps.hasTelephonyTxDevice) "TELEPHONY_TX ($rates, $ch)" else "no TELEPHONY_TX"
            "${caps.deviceModel.ifBlank { "Server" }} · ${caps.socFamily.uppercase(Locale.ROOT)} · ${caps.romFamily} · API ${caps.sdkInt} · $tel"
        } else {
            activity.getString(R.string.audio_compat_server_unknown)
        }
        val cliLabel = "$cliModel · ${SharedHelpers.detectRomFamily()} · API ${Build.VERSION.SDK_INT}"
        tvDeviceInfo.text = activity.getString(R.string.audio_compat_pair_fmt, srvLabel, cliLabel)
        tvProfileSummary.text = "Server: ${curServer.shortSummary()}\nClient: ${curClient.shortSummary()}"
        tvLastCallSummary.text = formatLastCallSummary(report)

        val sym = selectedSymptom
        CompatSheetUi.updateSymptomHighlights(activity, symptomTiles, sym)
        if (sym != null) {
            val queue = AudioCompatEngine.buildCandidateQueue(
                caps = caps,
                currentServer = curServer,
                currentClient = curClient,
                symptom = sym,
                report = report,
                triedKeys = triedSnapshot
            )
            suggestion.card.visibility = View.VISIBLE
            if (queue.isEmpty()) {
                suggestion.title.text = activity.getString(R.string.audio_compat_no_more_title)
                suggestion.reason.text = activity.getString(R.string.audio_compat_no_more_body)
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
                    describeReasonShort(cand.reasonCode)
                )
                suggestion.reason.text = describeReasonDetail(cand.reasonCode)
                suggestion.diff.visibility = View.VISIBLE
                suggestion.diff.text = formatCandidateDiff(curServer, curClient, cand)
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

        btnRollback.visibility = if (rollbackServerProfile != null || rollbackClientProfile != null) View.VISIBLE else View.GONE
        if (manualExpanded) rebuildManualControls()
    }

    private fun applyCandidate(cand: AudioCompatCandidate) {
        if (cand.serverProfile != null && !ClientService.phoneOnline) {
            Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        val curServer = ClientService.serverAudioProfile
        val curClient = prefs.clientAudioProfile
        val ok = ClientService.instance?.applyAudioCompatProfiles(cand.serverProfile, cand.clientProfile) == true
        if (ok) {
            rollbackServerProfile = curServer
            rollbackClientProfile = curClient
            synchronized(ClientService.triedAudioPairKeys) {
                ClientService.triedAudioPairKeys.add("${curServer.profileKey()}||${curClient.profileKey()}")
                ClientService.triedAudioPairKeys.add(cand.pairKey(curServer, curClient))
            }
            candidateIndex = 0
            MotionTokens.beginExpandTransition(rootView, MotionTokens.DUR_BASE)
        }
        val msgRes = if (ok) R.string.audio_compat_toast_applied else R.string.toast_server_offline
        Toast.makeText(activity, activity.getString(msgRes), Toast.LENGTH_SHORT).show()
        updateLive()
    }

    private fun rollbackLastChange() {
        val prevSrv = rollbackServerProfile
        val prevCli = rollbackClientProfile
        if (prevSrv == null && prevCli == null) return
        if (prevSrv != null && !ClientService.phoneOnline) {
            Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        val ok = ClientService.instance?.applyAudioCompatProfiles(prevSrv, prevCli) == true
        if (ok) {
            rollbackServerProfile = null
            rollbackClientProfile = null
        }
        Toast.makeText(
            activity,
            activity.getString(if (ok) R.string.audio_compat_toast_rolled_back else R.string.toast_server_offline),
            Toast.LENGTH_SHORT
        ).show()
        updateLive()
    }

    private fun rebuildManualControls() {
        manual.body.removeAllViews()
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val curSrv = ClientService.serverAudioProfile
        val curCli = prefs.clientAudioProfile

        fun applyManualServer(next: ServerAudioProfile) {
            if (!ClientService.phoneOnline) {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                return
            }
            val ok = ClientService.instance?.applyAudioCompatProfiles(next.copy(autoAdapted = false), null) == true
            if (ok) {
                rollbackServerProfile = curSrv
                rollbackClientProfile = curCli
            } else {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            }
            updateLive()
        }

        fun applyManualClient(next: ClientAudioProfile) {
            rollbackServerProfile = curSrv
            rollbackClientProfile = curCli
            ClientService.instance?.applyAudioCompatProfiles(null, next.copy(autoAdapted = false))
            updateLive()
        }

        val rxSources = listOf(
            AudioCompatConstants.RX_VOICE_DOWNLINK,
            AudioCompatConstants.RX_VOICE_CALL,
            AudioCompatConstants.RX_VOICE_COMMUNICATION
        )
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Server RX Source", curSrv.rxSource) {
            val next = rxSources[(rxSources.indexOf(curSrv.rxSource) + 1) % rxSources.size]
            applyManualServer(curSrv.copy(rxSource = next))
        }
        val rxRates = listOf(16_000, 48_000, 8_000)
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Server RX Rate", "${curSrv.rxSampleRate / 1000} kHz") {
            val next = rxRates[(rxRates.indexOf(curSrv.rxSampleRate).coerceAtLeast(0) + 1) % rxRates.size]
            applyManualServer(curSrv.copy(rxSampleRate = next))
        }
        val txUsages = listOf(
            AudioCompatConstants.TX_USAGE_MEDIA,
            AudioCompatConstants.TX_USAGE_CALL_ASSISTANT,
            AudioCompatConstants.TX_USAGE_SIGNALLING,
            AudioCompatConstants.TX_USAGE_VOICE_COMM
        )
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Server TX Usage", curSrv.txUsage) {
            val next = txUsages[(txUsages.indexOf(curSrv.txUsage).coerceAtLeast(0) + 1) % txUsages.size]
            applyManualServer(curSrv.copy(txUsage = next))
        }
        val txFormats = listOf(48_000 to true, 48_000 to false, 16_000 to false, 16_000 to true, 8_000 to false)
        CompatSheetUi.addManualCycleRow(
            activity,
            manual.body,
            "Server TX Format",
            "${curSrv.txSampleRate / 1000} kHz ${if (curSrv.txStereo) "Stereo" else "Mono"}"
        ) {
            val curIdx = txFormats.indexOf(curSrv.txSampleRate to curSrv.txStereo).coerceAtLeast(0)
            val (nextRate, nextStereo) = txFormats[(curIdx + 1) % txFormats.size]
            applyManualServer(curSrv.copy(txStereo = nextStereo, txSampleRate = nextRate))
        }
        val silModes = listOf(
            AudioCompatConstants.SILENCE_AUTO,
            AudioCompatConstants.SILENCE_MTK_HAL,
            AudioCompatConstants.SILENCE_AOSP_ONLY,
            AudioCompatConstants.SILENCE_NONE
        )
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Server Silence", curSrv.silenceMode) {
            val next = silModes[(silModes.indexOf(curSrv.silenceMode).coerceAtLeast(0) + 1) % silModes.size]
            applyManualServer(curSrv.copy(silenceMode = next))
        }
        CompatSheetUi.addManualCycleRow(activity, manual.body, "Client Mic Source", curCli.micSource) {
            val next = if (curCli.micSource == AudioCompatConstants.CLIENT_MIC_RAW) {
                AudioCompatConstants.CLIENT_MIC_VOICE_COMM
            } else {
                AudioCompatConstants.CLIENT_MIC_RAW
            }
            applyManualClient(curCli.copy(micSource = next))
        }

        fun addSwitch(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
            manual.body.addView(MaterialSwitch(activity).apply {
                text = label
                textSize = 12.5f
                setTextColor(onSurface)
                isChecked = checked
                setOnCheckedChangeListener { _, v -> onToggle(v) }
            })
        }

        addSwitch("Server After-Answer Fresh Track", curSrv.afterAnswerFreshTrack) {
            applyManualServer(curSrv.copy(afterAnswerFreshTrack = it))
        }
        addSwitch("Server Route TX -> TELEPHONY_TX", curSrv.routeToTelephony) {
            applyManualServer(curSrv.copy(routeToTelephony = it))
        }
        addSwitch("Server RX Auto-Gain (AGC)", curSrv.rxAgc) {
            applyManualServer(curSrv.copy(rxAgc = it))
        }
        addSwitch("Client Hardware AEC", curCli.hwAec) {
            applyManualClient(curCli.copy(hwAec = it))
        }
        addSwitch("Client Hardware NS", curCli.hwNs) {
            applyManualClient(curCli.copy(hwNs = it))
        }
        addSwitch("Client Legacy Bluetooth SCO", curCli.legacyBtScoFallback) {
            applyManualClient(curCli.copy(legacyBtScoFallback = it))
        }
    }

    private fun formatLastCallSummary(report: CallAudioReport?): String {
        if (report == null) return activity.getString(R.string.audio_compat_no_call_yet)
        val rxPart = when {
            report.rxInitError.isNotBlank() -> "RX err"
            report.rxActiveMs > 0L -> "RX ${report.rxPeakDbfs} dBFS"
            report.rxSilentMs > 0L -> "RX silent"
            else -> "RX n/a"
        }
        val txPart = when {
            report.txInitError.isNotBlank() -> "TX err"
            report.txCallMuted -> "TX call-muted"
            report.txTrackGainInf -> "TX -inf dB"
            report.txMediaVolumeZero -> "TX media vol=0"
            report.txRoutedType == AudioCompatConstants.AUDIO_DEVICE_TYPE_TELEPHONY -> "TX TELEPHONY"
            report.txRoutedType >= 0 -> "TX route=${report.txRoutedType}"
            else -> "TX n/a"
        }
        val rtpPart = if (report.clientInboundRtpPackets >= 0L || report.clientOutboundRtpPackets >= 0L) {
            " · RTP in=${report.clientInboundRtpPackets.coerceAtLeast(0)} out=${report.clientOutboundRtpPackets.coerceAtLeast(0)}"
        } else ""
        return activity.getString(
            R.string.audio_compat_last_call_fmt,
            report.direction,
            report.durationSec,
            "$rxPart · $txPart$rtpPart"
        )
    }

    private fun formatCandidateDiff(
        curSrv: ServerAudioProfile,
        curCli: ClientAudioProfile,
        cand: AudioCompatCandidate
    ): String {
        val parts = mutableListOf<String>()
        val ns = cand.serverProfile
        if (ns != null) {
            if (ns.rxSource != curSrv.rxSource) parts.add("RX: ${curSrv.rxSource} → ${ns.rxSource}")
            if (ns.rxSampleRate != curSrv.rxSampleRate) parts.add("RX rate: ${curSrv.rxSampleRate / 1000}k → ${ns.rxSampleRate / 1000}k")
            if (ns.txUsage != curSrv.txUsage) parts.add("TX usage: ${curSrv.txUsage} → ${ns.txUsage}")
            if (ns.txSampleRate != curSrv.txSampleRate) parts.add("TX rate: ${curSrv.txSampleRate / 1000}k → ${ns.txSampleRate / 1000}k")
            if (ns.txStereo != curSrv.txStereo) parts.add("TX ch: ${if (curSrv.txStereo) "Stereo" else "Mono"} → ${if (ns.txStereo) "Stereo" else "Mono"}")
            if (ns.afterAnswerFreshTrack != curSrv.afterAnswerFreshTrack) parts.add("After-Answer: ${curSrv.afterAnswerFreshTrack} → ${ns.afterAnswerFreshTrack}")
            if (ns.routeToTelephony != curSrv.routeToTelephony) parts.add("TELEPHONY_TX route: ${curSrv.routeToTelephony} → ${ns.routeToTelephony}")
            if (ns.silenceMode != curSrv.silenceMode) parts.add("Silence: ${curSrv.silenceMode} → ${ns.silenceMode}")
            if (ns.rxAgc != curSrv.rxAgc) parts.add("Server RX AGC: ${curSrv.rxAgc} → ${ns.rxAgc}")
        }
        val nc = cand.clientProfile
        if (nc != null) {
            if (nc.hwAec != curCli.hwAec) parts.add("Client AEC: ${if (curCli.hwAec) "HW" else "SW"} → ${if (nc.hwAec) "HW" else "SW"}")
            if (nc.hwNs != curCli.hwNs) parts.add("Client NS: ${if (curCli.hwNs) "HW" else "SW"} → ${if (nc.hwNs) "HW" else "SW"}")
            if (nc.micSource != curCli.micSource) parts.add("Client Mic: ${curCli.micSource} → ${nc.micSource}")
            if (nc.legacyBtScoFallback != curCli.legacyBtScoFallback) parts.add("Legacy BT SCO: ${curCli.legacyBtScoFallback} → ${nc.legacyBtScoFallback}")
        }
        return parts.joinToString("\n")
    }

    private fun describeIssue(code: String): String = when (code) {
        AudioCompatConstants.ISSUE_RX_INIT_FAILED -> activity.getString(R.string.audio_compat_issue_rx_init)
        AudioCompatConstants.ISSUE_RX_SILENT -> activity.getString(R.string.audio_compat_issue_rx_silent)
        AudioCompatConstants.ISSUE_TX_INIT_FAILED -> activity.getString(R.string.audio_compat_issue_tx_init)
        AudioCompatConstants.ISSUE_TX_NO_TELEPHONY_DEVICE -> activity.getString(R.string.audio_compat_issue_tx_no_dev)
        AudioCompatConstants.ISSUE_TX_WRONG_ROUTE -> activity.getString(R.string.audio_compat_issue_tx_wrong_route)
        AudioCompatConstants.ISSUE_TX_CALL_MUTED -> activity.getString(R.string.audio_compat_issue_tx_call_muted)
        AudioCompatConstants.ISSUE_TX_TRACK_GAIN_INF -> activity.getString(R.string.audio_compat_issue_tx_gain_inf)
        AudioCompatConstants.ISSUE_TX_MEDIA_VOLUME_ZERO -> activity.getString(R.string.audio_compat_issue_tx_media_vol_zero)
        AudioCompatConstants.ISSUE_SERVER_MIC_UNMUTED -> activity.getString(R.string.audio_compat_issue_srv_mic)
        AudioCompatConstants.ISSUE_SERVER_VOICE_UNMUTED -> activity.getString(R.string.audio_compat_issue_srv_voice)
        AudioCompatConstants.ISSUE_CLIENT_NO_OUTBOUND_AUDIO -> activity.getString(R.string.audio_compat_issue_cli_no_out)
        AudioCompatConstants.ISSUE_CLIENT_NO_INBOUND_AUDIO -> activity.getString(R.string.audio_compat_issue_cli_no_in)
        AudioCompatConstants.ISSUE_CLIENT_BT_SCO_FAILED -> activity.getString(R.string.audio_compat_issue_cli_bt)
        AudioCompatConstants.ISSUE_CLIENT_AUDIO_FOCUS_LOST -> activity.getString(R.string.audio_compat_issue_cli_focus)
        else -> code
    }

    private fun describeReasonShort(reason: String): String = when (reason) {
        AudioCompatConstants.REASON_RX_VOICE_CALL -> activity.getString(R.string.audio_compat_reason_rx_voice_call)
        AudioCompatConstants.REASON_RX_VOICE_DOWNLINK -> activity.getString(R.string.audio_compat_reason_rx_downlink)
        AudioCompatConstants.REASON_RX_VOICE_COMM -> activity.getString(R.string.audio_compat_reason_rx_comm)
        AudioCompatConstants.REASON_RX_RATE_48K -> activity.getString(R.string.audio_compat_reason_rx_48k)
        AudioCompatConstants.REASON_RX_RATE_16K -> activity.getString(R.string.audio_compat_reason_rx_16k)
        AudioCompatConstants.REASON_RX_RATE_8K -> activity.getString(R.string.audio_compat_reason_rx_8k)
        AudioCompatConstants.REASON_ENABLE_AFTER_ANSWER -> activity.getString(R.string.audio_compat_reason_after_answer_on)
        AudioCompatConstants.REASON_DISABLE_AFTER_ANSWER -> activity.getString(R.string.audio_compat_reason_after_answer_off)
        AudioCompatConstants.REASON_TX_MONO -> activity.getString(R.string.audio_compat_reason_tx_mono)
        AudioCompatConstants.REASON_TX_STEREO -> activity.getString(R.string.audio_compat_reason_tx_stereo)
        AudioCompatConstants.REASON_TX_RATE_16K -> activity.getString(R.string.audio_compat_reason_tx_16k)
        AudioCompatConstants.REASON_TX_RATE_48K -> activity.getString(R.string.audio_compat_reason_tx_48k)
        AudioCompatConstants.REASON_TX_RATE_8K -> activity.getString(R.string.audio_compat_reason_tx_8k)
        AudioCompatConstants.REASON_TX_USAGE_CALL_ASSISTANT -> activity.getString(R.string.audio_compat_reason_tx_call_asst)
        AudioCompatConstants.REASON_TX_USAGE_SIGNALLING -> activity.getString(R.string.audio_compat_reason_tx_sig)
        AudioCompatConstants.REASON_TX_USAGE_VOICE_COMM -> activity.getString(R.string.audio_compat_reason_tx_vcomm)
        AudioCompatConstants.REASON_TX_USAGE_MEDIA -> activity.getString(R.string.audio_compat_reason_tx_media)
        AudioCompatConstants.REASON_SERVER_DISABLE_AGC -> activity.getString(R.string.audio_compat_reason_srv_no_agc)
        AudioCompatConstants.REASON_DISABLE_TELEPHONY_ROUTE -> activity.getString(R.string.audio_compat_reason_no_tel_route)
        AudioCompatConstants.REASON_SILENCE_MTK_HAL -> activity.getString(R.string.audio_compat_reason_sil_mtk)
        AudioCompatConstants.REASON_SILENCE_AOSP_ONLY -> activity.getString(R.string.audio_compat_reason_sil_aosp)
        AudioCompatConstants.REASON_CLIENT_SW_AEC -> activity.getString(R.string.audio_compat_reason_cli_sw_aec)
        AudioCompatConstants.REASON_CLIENT_HW_AEC -> activity.getString(R.string.audio_compat_reason_cli_hw_aec)
        AudioCompatConstants.REASON_CLIENT_SW_NS -> activity.getString(R.string.audio_compat_reason_cli_sw_ns)
        AudioCompatConstants.REASON_CLIENT_MIC_RAW -> activity.getString(R.string.audio_compat_reason_cli_mic_raw)
        AudioCompatConstants.REASON_CLIENT_MIC_VOICE_COMM -> activity.getString(R.string.audio_compat_reason_cli_mic_vcomm)
        AudioCompatConstants.REASON_CLIENT_LEGACY_BT_SCO -> activity.getString(R.string.audio_compat_reason_cli_bt)
        else -> reason
    }

    private fun describeReasonDetail(reason: String): String = when (reason) {
        AudioCompatConstants.REASON_RX_VOICE_CALL -> activity.getString(R.string.audio_compat_detail_rx_voice_call)
        AudioCompatConstants.REASON_TX_MONO -> activity.getString(R.string.audio_compat_detail_tx_mono)
        AudioCompatConstants.REASON_TX_RATE_16K -> activity.getString(R.string.audio_compat_detail_tx_16k)
        AudioCompatConstants.REASON_TX_USAGE_CALL_ASSISTANT -> activity.getString(R.string.audio_compat_detail_tx_call_asst)
        AudioCompatConstants.REASON_TX_USAGE_SIGNALLING,
        AudioCompatConstants.REASON_TX_USAGE_VOICE_COMM -> activity.getString(R.string.audio_compat_detail_tx_usage)
        AudioCompatConstants.REASON_SERVER_DISABLE_AGC -> activity.getString(R.string.audio_compat_detail_srv_no_agc)
        AudioCompatConstants.REASON_CLIENT_MIC_RAW,
        AudioCompatConstants.REASON_CLIENT_MIC_VOICE_COMM -> activity.getString(R.string.audio_compat_detail_cli_mic)
        AudioCompatConstants.REASON_ENABLE_AFTER_ANSWER -> activity.getString(R.string.audio_compat_detail_after_answer)
        AudioCompatConstants.REASON_SILENCE_MTK_HAL,
        AudioCompatConstants.REASON_SILENCE_AOSP_ONLY -> activity.getString(R.string.audio_compat_detail_silence)
        AudioCompatConstants.REASON_CLIENT_SW_AEC,
        AudioCompatConstants.REASON_CLIENT_SW_NS -> activity.getString(R.string.audio_compat_detail_client_dsp)
        AudioCompatConstants.REASON_CLIENT_LEGACY_BT_SCO -> activity.getString(R.string.audio_compat_detail_legacy_bt)
        else -> activity.getString(R.string.audio_compat_detail_generic)
    }

    private fun copyAnonymizedReport() {
        val socMfg = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""
        val socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        val json = AudioCompatEngine.buildAnonymizedReportJson(
            caps = ClientService.serverAudioCapabilities,
            serverProfile = ClientService.serverAudioProfile,
            clientProfile = prefs.clientAudioProfile,
            lastReport = ClientService.lastMergedCallReport,
            clientModel = Build.MODEL.orEmpty(),
            clientManufacturer = Build.MANUFACTURER.orEmpty(),
            clientRom = SharedHelpers.detectRomFamily(),
            clientSoc = AudioCompatEngine.detectSocFamily(Build.HARDWARE.orEmpty(), Build.BOARD.orEmpty(), socMfg, socModel),
            clientSdk = Build.VERSION.SDK_INT,
            clientVersion = AppUpdater.installedVersionName(activity),
            serverVersion = ClientService.lastTelemetry?.optString("app_version").orEmpty()
        )
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Tone Audio Compat Report", json))
        Toast.makeText(activity, activity.getString(R.string.audio_compat_toast_report_copied), Toast.LENGTH_SHORT).show()
    }
}
