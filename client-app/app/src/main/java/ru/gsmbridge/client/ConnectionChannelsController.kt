package ru.gsmbridge.client

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.util.TypedValue
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONObject
import ru.gsmbridge.shared.ChannelProbeResult
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import java.security.SecureRandom

/**
 * Unified Connection + Failover Priority card controller.
 * Combines drag-to-reorder priority, enable/disable backup toggles, active status badges,
 * and an inline single-open accordion with 3-step guided Cloudflare setup directly in Settings.
 */
internal class ConnectionChannelsController(
    private val activity: AppCompatActivity,
    private val prefs: ClientPrefs,
    private val rv: RecyclerView,
    private val onSwitchOrSaveApplied: (mode: String) -> Unit,
    private val onShowDialog: (Dialog) -> Unit,
    private val transitionRoot: ViewGroup? = null,
    private val onManualReorderDisabledAutoPriority: (() -> Unit)? = null
) {
    private data class ChannelRow(
        val type: String,
        val profile: TransportProfile?,
        val configured: Boolean
    )

    private val canonicalOrder = listOf("p2p", "cf", "mqtt", "vps")
    private val rows = mutableListOf<ChannelRow>()
    private var expandedType: String? = null
    private var mqttAdvancedExpanded = false
    private var cfManualExpanded = false
    private var isDragging = false
    private var draggedType: String? = null
    private var preDragOrder: List<String>? = null
    @Volatile private var cfDeploying = false
    @Volatile private var lastCfTurnStatus: CloudflareAutoDeployer.TurnDeployStatus? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cfTokenDebounceRunnable: Runnable? = null
    private val autoPriorityReevalRunnable = Runnable {
        if (!activity.isFinishing && !activity.isDestroyed && prefs.autoPriorityEnabled) {
            ClientService.instance?.evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
        }
    }

    // Temporary in-memory PHONE_TOKEN per relay type so generating in Step 1 persists across refreshes.
    private val pendingPhoneTokens = mutableMapOf<String, String>()

    private lateinit var adapter: ChannelsAdapter
    private lateinit var touchHelper: ItemTouchHelper
    private var lastTurnProbeMonoMs = 0L
    private val turnHelper by lazy {
        TurnProfilesSectionHelper(
            activity = activity,
            prefs = prefs,
            onChanged = { refresh(forceFullRebind = false) },
            onShowDialog = onShowDialog,
            transitionRootProvider = { resolveTransitionRoot() }
        )
    }

    private fun isCfBuiltInTurnAvailable(): Boolean {
        if (ClientService.cfDynamicHasTurn == true ||
            lastCfTurnStatus == CloudflareAutoDeployer.TurnDeployStatus.CREATED ||
            prefs.hasFreshCachedCfTurn()
        ) return true
        val cfProf = prefs.getTransportProfiles().firstOrNull { it.type == "cf" }
        return ClientService.cfDynamicHasTurn != false &&
            (cfProf?.isValidForClient() == true || (prefs.cfWorkerUrl.isNotBlank() && prefs.cfClientToken.isNotBlank()))
    }

    private fun maybeProbeTurnProfiles() {
        val now = SharedHelpers.monoMs()
        if (lastTurnProbeMonoMs > 0L && (now - lastTurnProbeMonoMs) < 30_000L) return
        lastTurnProbeMonoMs = now
        ClientService.instance?.probeTurnProfilesAsync()
    }

    fun init() {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                cfTokenDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
                cfTokenDebounceRunnable = null
                rv.removeCallbacks(autoPriorityReevalRunnable)
            }
        })
        rebuildRows()
        rv.layoutManager = LinearLayoutManager(activity)
        rv.isNestedScrollingEnabled = false
        rv.itemAnimator = null

        touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val pos = viewHolder.adapterPosition
                if (pos == RecyclerView.NO_POSITION || pos >= rows.size || !rows[pos].configured) return 0
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            }

            override fun isLongPressDragEnabled(): Boolean = false
            override fun isItemViewSwipeEnabled(): Boolean = false

            override fun canDropOver(
                recyclerView: RecyclerView,
                current: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val to = target.adapterPosition
                return to != RecyclerView.NO_POSITION && to < rows.size && rows[to].configured
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                val d = activity.resources.displayMetrics.density
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    isDragging = true
                    preDragOrder = rows.filter { it.configured }.map { it.type }
                    val dragPos = viewHolder.adapterPosition
                    draggedType = if (dragPos in rows.indices) rows[dragPos].type else null
                    val prevExpanded = expandedType
                    if (prevExpanded != null) {
                        val prevIdx = rows.indexOfFirst { it.type == prevExpanded }
                        expandedType = null
                        if (prevIdx >= 0) {
                            rv.post { adapter.notifyItemChanged(prevIdx, PAYLOAD_EXPAND) }
                        }
                    }
                    rv.parent?.requestDisallowInterceptTouchEvent(true)
                    viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    viewHolder.itemView.animate().scaleX(1.015f).scaleY(1.015f).translationZ(6 * d).setDuration(110L).start()
                }
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) return false
                if (!rows[from].configured || !rows[to].configured) return false
                val item = rows.removeAt(from)
                rows.add(to, item)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(110L).start()
                rv.parent?.requestDisallowInterceptTouchEvent(false)
                val movedType = draggedType
                val before = preDragOrder
                draggedType = null
                preDragOrder = null
                isDragging = false
                val currentOrder = rows.filter { it.configured }.map { it.type }
                if (before != null && currentOrder == before) {
                    return
                }
                recyclerView.post { commitReorderedRows(movedType) }
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        })

        adapter = ChannelsAdapter()
        rv.adapter = adapter
        touchHelper.attachToRecyclerView(rv)
    }

    /** Refreshes header badges/status cleanly without clobbering focused inputs in an expanded row. */
    fun refresh(forceFullRebind: Boolean = false) {
        if (isDragging) return
        val prevOrder = rows.map { it.type to it.configured }
        rebuildRows()
        val newOrder = rows.map { it.type to it.configured }
        if (forceFullRebind || prevOrder != newOrder) {
            adapter.notifyDataSetChanged()
        } else {
            adapter.notifyItemRangeChanged(0, rows.size, PAYLOAD_HEADER)
        }
    }

    private fun resolveTransitionRoot(): ViewGroup? =
        transitionRoot ?: (rv.parent as? ViewGroup)

    private fun setExpandedTypeAnimated(newType: String?) {
        val prevType = expandedType
        if (prevType == newType) return
        val prevIdx = if (prevType != null) rows.indexOfFirst { it.type == prevType } else -1
        val nextIdx = if (newType != null) rows.indexOfFirst { it.type == newType } else -1
        MotionTokens.beginExpandTransition(resolveTransitionRoot())
        expandedType = newType
        if (prevIdx >= 0) adapter.notifyItemChanged(prevIdx, PAYLOAD_EXPAND)
        if (nextIdx >= 0) adapter.notifyItemChanged(nextIdx, PAYLOAD_EXPAND)
        if (prevIdx < 0 && nextIdx < 0) adapter.notifyDataSetChanged()
        rv.requestLayout()
    }

    private fun rebuildRows() {
        val sourceProfiles = ClientService.pendingSwitchProfilesOverride ?: prefs.getTransportProfiles()
        val ordered = ClientLogic.orderChannelsForUi(
            profiles = sourceProfiles,
            pendingSwitchType = ClientService.pendingSwitchTargetType,
            canonicalOrder = canonicalOrder,
            pinPendingToTop = ClientService.pendingSwitchPinToTop
        )
        rows.clear()
        for ((type, prof, configured) in ordered) {
            rows.add(ChannelRow(type, prof, configured))
        }
    }

    private fun normalizeConfiguredProfiles(): List<TransportProfile> {
        val ordered = rows.mapNotNull { r -> if (r.configured) r.profile else null }.toMutableList()
        if (ordered.isNotEmpty() && ordered.none { it.enabled }) {
            ordered[0] = ordered[0].copy(enabled = true)
        }
        return TransportProfile.normalizeOrder(
            ordered.mapIndexed { i, p -> p.copy(priority = i) }
        )
    }

    private fun commitReorderedRows(movedType: String? = null) {
        val configuredRows = rows.filter { it.configured && it.profile != null }
        if (configuredRows.isEmpty()) {
            refresh(forceFullRebind = true)
            return
        }
        var effectiveToast: String? = null
        if (prefs.autoPriorityEnabled) {
            prefs.autoPriorityEnabled = false
            onManualReorderDisabledAutoPriority?.invoke()
            effectiveToast = activity.getString(R.string.toast_auto_priority_manual_off)
        }
        // Only auto-enable index #0 when the user explicitly dragged that disabled channel to #1.
        val top = configuredRows.first()
        if (top.profile != null && !top.profile.enabled && top.type == movedType) {
            val idx = rows.indexOfFirst { it.type == top.type }
            if (idx >= 0) rows[idx] = top.copy(profile = top.profile.copy(enabled = true))
        }
        val merged = normalizeConfiguredProfiles()
        val newPrimary = merged.firstOrNull { it.enabled } ?: return
        val prevMode = prefs.connectionMode
        val prevActiveId = prefs.activeProfileId.ifBlank { prevMode }
        val primaryChanged = newPrimary.type != prevMode || newPrimary.id != prevActiveId

        if (primaryChanged && ClientService.activeCallState != "idle") {
            Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_switch), Toast.LENGTH_SHORT).show()
            refresh(forceFullRebind = false)
            return
        }

        val allExisting = prefs.getTransportProfiles()
        val mergedIds = merged.map { it.id }.toSet()
        val fullMerged = TransportProfile.normalizeOrder(
            merged + allExisting.filter { it.id !in mergedIds }.mapIndexed { i, p -> p.copy(priority = merged.size + i) }
        )
        val svc = ClientService.instance

        if (primaryChanged && svc != null && ClientService.connected && ClientService.phoneOnline) {
            if (!svc.requestManagedSwitch(newPrimary, fullMerged, pinToTop = true)) {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                refresh(forceFullRebind = false)
            } else {
                if (effectiveToast != null) {
                    Toast.makeText(activity, effectiveToast, Toast.LENGTH_SHORT).show()
                }
                refresh(forceFullRebind = true)
            }
            return
        }

        prefs.saveTransportProfiles(fullMerged)
        if (primaryChanged) {
            svc?.clearAllChannelCooldowns()
            svc?.markPendingProfileSync()
            prefs.applyProfile(newPrimary)
            prefs.clientEnabled = true
            onSwitchOrSaveApplied(newPrimary.type)
            if (effectiveToast != null) {
                Toast.makeText(activity, effectiveToast, Toast.LENGTH_SHORT).show()
            }
            if (svc != null && ClientService.phoneOnline) {
                svc.pushProfilesToServer(fullMerged)
            } else {
                ContextCompat.startForegroundService(
                    activity,
                    Intent(activity, ClientService::class.java).setAction("RECONNECT")
                )
            }
        } else {
            if (svc != null && ClientService.phoneOnline) {
                svc.pushProfilesToServer(fullMerged)
            } else {
                svc?.markPendingProfileSync()
            }
            Toast.makeText(
                activity,
                effectiveToast ?: activity.getString(R.string.conn_priority_saved),
                Toast.LENGTH_SHORT
            ).show()
        }
        refresh(forceFullRebind = true)
    }

    private fun toggleChannelEnabled(type: String, nowEnabled: Boolean) {
        val idx = rows.indexOfFirst { it.type == type }
        if (idx < 0) return
        val row = rows[idx]
        if (!row.configured || row.profile == null) return
        val activeType = prefs.connectionMode
        val title = TransportProfile.shortTitle(type)

        // Inactive channel (or re-enabling active): persist in-place immediately, never hijack active transport.
        if (row.type != activeType || nowEnabled) {
            if (!nowEnabled && rows.count { it.configured && it.profile?.enabled == true } <= 1) {
                refresh(forceFullRebind = false)
                return
            }
            val merged = ClientLogic.applyChannelToggle(prefs.getTransportProfiles(), type, nowEnabled)
            if (merged == null) {
                refresh(forceFullRebind = false)
                return
            }
            ClientService.pendingSwitchProfilesOverride?.let { ov ->
                ClientService.pendingSwitchProfilesOverride = ov.map {
                    if (it.type == type) it.copy(enabled = nowEnabled) else it
                }
            }
            ClientService.instance?.updateProfilesInPlace(merged) ?: prefs.saveTransportProfiles(merged)
            rv.removeCallbacks(autoPriorityReevalRunnable)
            if (nowEnabled && prefs.autoPriorityEnabled) {
                rv.postDelayed(autoPriorityReevalRunnable, 1_200L)
            }
            Toast.makeText(
                activity,
                activity.getString(
                    if (nowEnabled) R.string.chan_toggle_saved_on else R.string.chan_toggle_saved_off,
                    title
                ),
                Toast.LENGTH_SHORT
            ).show()
            refresh(forceFullRebind = false)
            return
        }

        // Disabling the currently ACTIVE channel: keep switch OFF optimistically and switch to next enabled fallback.
        val toggled = ClientLogic.applyChannelToggle(prefs.getTransportProfiles(), type, false)
        if (toggled == null) {
            refresh(forceFullRebind = false)
            return
        }
        val nextPrimary = toggled
            .filter { it.enabled && it.isValidForClient() && it.type != type }
            .minByOrNull { it.priority }
        if (nextPrimary == null) {
            refresh(forceFullRebind = false)
            return
        }
        if (ClientService.activeCallState != "idle") {
            Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_switch), Toast.LENGTH_SHORT).show()
            refresh(forceFullRebind = false)
            return
        }
        val svc = ClientService.instance
        val toastMsg = activity.getString(R.string.toast_channel_disabled_switching, title, nextPrimary.displayTitle())
        if (svc != null && ClientService.connected && ClientService.phoneOnline) {
            if (!svc.requestManagedSwitch(nextPrimary, toggled, pinToTop = false)) {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                refresh(forceFullRebind = false)
                return
            }
            Toast.makeText(activity, toastMsg, Toast.LENGTH_SHORT).show()
            refresh(forceFullRebind = false)
            return
        }
        prefs.saveTransportProfiles(toggled)
        svc?.clearAllChannelCooldowns()
        svc?.markPendingProfileSync()
        prefs.applyProfile(nextPrimary)
        prefs.clientEnabled = true
        onSwitchOrSaveApplied(nextPrimary.type)
        Toast.makeText(activity, toastMsg, Toast.LENGTH_SHORT).show()
        ContextCompat.startForegroundService(
            activity,
            Intent(activity, ClientService::class.java).setAction("RECONNECT")
        )
        refresh(forceFullRebind = false)
    }

    private fun connectOrSaveChannel(
        type: String,
        addr: String,
        tokenOrKey: String,
        broker: String = "",
        turnUrl: String = "",
        turnUser: String = "",
        turnPass: String = ""
    ) {
        if (type != prefs.connectionMode && ClientService.activeCallState != "idle") {
            Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_switch), Toast.LENGTH_SHORT).show()
            return
        }
        val cleanAddr = ClientLogic.sanitizeToken(addr).trimEnd('/')
        val cleanKey = ClientLogic.sanitizeToken(tokenOrKey)
        when (type) {
            "p2p" -> {
                if (cleanAddr.isEmpty() || cleanKey.isEmpty()) {
                    Toast.makeText(activity, activity.getString(R.string.toast_enter_addr_token), Toast.LENGTH_SHORT).show()
                    return
                }
                Thread({
                    val hasTs = ClientLogic.hasLocalTailscaleInterface(activity)
                    if (!hasTs) {
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                Toast.makeText(activity, activity.getString(R.string.toast_enable_tailscale_client), Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }, "ts-iface-check").start()
            }
            "mqtt" -> {
                if (cleanKey.isEmpty()) {
                    Toast.makeText(activity, activity.getString(R.string.err_enter_qr_key), Toast.LENGTH_SHORT).show()
                    return
                }
            }
            "cf" -> {
                if (cleanAddr.isEmpty() || prefs.cfClientToken.isBlank() || prefs.cfE2eKey.isBlank()) {
                    Toast.makeText(activity, activity.getString(R.string.toast_cf_scan_qr), Toast.LENGTH_LONG).show()
                    return
                }
            }
            "vps" -> {
                if (cleanAddr.isEmpty() || prefs.vpsToken.isBlank() || prefs.vpsE2eKey.isBlank()) {
                    Toast.makeText(activity, activity.getString(R.string.toast_vps_scan_qr), Toast.LENGTH_LONG).show()
                    return
                }
            }
        }

        val prevMode = prefs.connectionMode
        val svc = ClientService.instance
        val e2eKeyVal = when (type) {
            "cf" -> cleanKey.ifBlank { prefs.cfE2eKey }
            "vps" -> cleanKey.ifBlank { prefs.vpsE2eKey }
            else -> cleanKey
        }
        val existingProfiles = prefs.getTransportProfiles()
        val existing = existingProfiles.firstOrNull { it.type == type }
        val parsedP2pPort = if (type == "p2p") {
            SharedHelpers.normalizeP2pHostPort(cleanAddr)?.second ?: existing?.p2pPort ?: 8765
        } else {
            existing?.p2pPort ?: 8765
        }

        if (prefs.clientEnabled && svc != null && ClientService.connected && ClientService.phoneOnline && type != prevMode) {
            val target = TransportProfile(
                id = existing?.id ?: type,
                type = type,
                label = existing?.label.orEmpty(),
                enabled = true,
                priority = 0,
                addr = if (type == "mqtt") "" else cleanAddr,
                p2pPort = parsedP2pPort,
                relayClientToken = when (type) {
                    "cf" -> prefs.cfClientToken
                    "vps" -> prefs.vpsToken
                    else -> ""
                },
                e2eKey = e2eKeyVal,
                mqttBrokerUrl = if (type == "mqtt") broker.trim() else existing?.mqttBrokerUrl.orEmpty(),
                turnUrl = if (type == "mqtt") turnUrl.trim() else existing?.turnUrl.orEmpty(),
                turnUser = if (type == "mqtt") turnUser.trim() else existing?.turnUser.orEmpty(),
                turnPass = if (type == "mqtt") turnPass.trim() else existing?.turnPass.orEmpty()
            )
            val promoted = TransportProfile.promotePrimary(existingProfiles, target)
            val backupKey = prefs.mqttToken.ifBlank { target.e2eKey }
            val toCommit = TransportProfile.ensureAutoMqttBackup(
                profiles = promoted,
                fallbackE2eKey = backupKey,
                mqttBrokerUrl = if (type == "mqtt") broker.trim() else prefs.mqttBrokerUrl,
                turnUrl = if (type == "mqtt") turnUrl.trim() else prefs.turnUrl,
                turnUser = if (type == "mqtt") turnUser.trim() else prefs.turnUser,
                turnPass = if (type == "mqtt") turnPass.trim() else prefs.turnPass
            )
            if (!svc.requestManagedSwitch(target, toCommit)) {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            } else {
                expandedType = null
                refresh(forceFullRebind = true)
            }
            return
        }

        when (type) {
            "p2p" -> {
                prefs.redmiAddr = cleanAddr
                prefs.token = e2eKeyVal
            }
            "mqtt" -> {
                prefs.mqttToken = e2eKeyVal
                prefs.mqttBrokerUrl = broker.trim()
                prefs.turnUrl = turnUrl.trim()
                prefs.turnUser = turnUser.trim()
                prefs.turnPass = turnPass.trim()
            }
            "cf" -> {
                prefs.cfWorkerUrl = cleanAddr
                prefs.cfE2eKey = e2eKeyVal
            }
            "vps" -> {
                prefs.vpsUrl = cleanAddr
                prefs.vpsE2eKey = e2eKeyVal
            }
        }
        prefs.connectionMode = type
        prefs.activeProfileId = existing?.id ?: type
        prefs.syncLegacyFieldsIntoProfiles(makeCurrentPrimary = true)
        val wasEnabled = prefs.clientEnabled
        prefs.clientEnabled = true
        val profiles = prefs.getTransportProfiles()
        if (wasEnabled) {
            if (ClientService.phoneOnline) svc?.pushProfilesToServer(profiles)
            ContextCompat.startForegroundService(activity, Intent(activity, ClientService::class.java).setAction("RECONNECT"))
        }
        onSwitchOrSaveApplied(type)
        ClientService.instance?.probeAllChannelsAsync(force = true)
        Toast.makeText(activity, activity.getString(R.string.toast_saved_connecting), Toast.LENGTH_SHORT).show()
        expandedType = null
        refresh(forceFullRebind = true)
    }

    private fun provisionChannelOnServer(
        type: String,
        addr: String = "",
        phoneToken: String = "",
        broker: String = "",
        turnUrl: String = "",
        turnUser: String = "",
        turnPass: String = "",
        shakeAddr: View? = null,
        shakeToken: View? = null
    ) {
        val svc = ClientService.instance
        if (!ClientService.phoneOnline || svc == null) {
            Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            return
        }
        val payload = when (type) {
            "cf", "vps" -> {
                val cleanUrl = ClientLogic.sanitizeToken(addr).trimEnd('/')
                val cleanTok = ClientLogic.sanitizeToken(phoneToken)
                if (cleanUrl.isEmpty()) {
                    shakeAddr?.let { MotionTokens.shakeError(it) }
                    Toast.makeText(activity, activity.getString(R.string.err_enter_addr), Toast.LENGTH_SHORT).show()
                    return
                }
                if (cleanTok.isEmpty()) {
                    shakeToken?.let { MotionTokens.shakeError(it) }
                    Toast.makeText(activity, activity.getString(R.string.err_enter_token), Toast.LENGTH_SHORT).show()
                    return
                }
                JSONObject().apply {
                    put("addr", cleanUrl)
                    put("phone_token", cleanTok)
                    if (type == "cf") {
                        put("turn_url", turnUrl.trim())
                        put("turn_user", turnUser.trim())
                        put("turn_pass", turnPass.trim())
                    }
                }
            }
            "mqtt" -> JSONObject().apply {
                put("mqtt_broker", broker.trim())
                put("turn_url", turnUrl.trim())
                put("turn_user", turnUser.trim())
                put("turn_pass", turnPass.trim())
            }
            else -> {
                val parsedPort = SharedHelpers.normalizeP2pHostPort(addr.trim())?.second ?: 8765
                JSONObject().put("p2p_port", parsedPort)
            }
        }
        val sent = svc.provisionTransportOnServer(type, payload)
        Toast.makeText(
            activity,
            activity.getString(if (sent) R.string.provision_checking else R.string.toast_server_offline),
            Toast.LENGTH_SHORT
        ).show()
    }

    private data class ProbeBadge(
        val text: String,
        val color: Int,
        val isIssue: Boolean,
        val isSpecific: Boolean = false
    )

    private fun formatProbeSubtitle(type: String, probe: ChannelProbeResult?, enabled: Boolean): ProbeBadge? {
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val mutedColor = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val warnColor = ContextCompat.getColor(activity, R.color.sim2)
        val dangerColor = ContextCompat.getColor(activity, R.color.danger_text)
        val softWarn = if (enabled) warnColor else mutedColor

        when (type) {
            "p2p" -> {
                val localVpnActive = ClientService.localTailscaleVpnActive ?: (probe?.detail != "vpn_off")
                if (!localVpnActive || probe?.detail == "vpn_off") {
                    return ProbeBadge(
                        text = activity.getString(R.string.chan_probe_vpn_off),
                        color = softWarn,
                        isIssue = true,
                        isSpecific = true
                    )
                }
                if (probe != null && probe.ok && (probe.detail == "peer_rst" || probe.serverListening == false) && !ClientService.phoneOnline) {
                    val txt = if (probe.rttMs > 0L) {
                        activity.getString(R.string.chan_probe_tunnel_only, probe.rttMs)
                    } else {
                        activity.getString(R.string.conn_relay_probe_err)
                    }
                    return ProbeBadge(text = txt, color = softWarn, isIssue = true, isSpecific = true)
                }
            }
            "cf", "vps" -> {
                if (probe?.authOk == false) {
                    return ProbeBadge(
                        text = activity.getString(R.string.chan_probe_auth_err),
                        color = dangerColor,
                        isIssue = true,
                        isSpecific = true
                    )
                }
                if (probe != null && probe.ok && probe.phoneOnline == false && !ClientService.phoneOnline && probe.rttMs > 0L) {
                    return ProbeBadge(
                        text = activity.getString(R.string.chan_probe_waiting_server, probe.rttMs),
                        color = softWarn,
                        isIssue = true,
                        isSpecific = true
                    )
                }
            }
        }
        return when {
            probe == null -> null
            !probe.ok -> ProbeBadge(activity.getString(R.string.conn_relay_probe_err), softWarn, isIssue = true)
            probe.rttMs > 0L -> ProbeBadge("${probe.rttMs} ms", if (enabled) primaryColor else mutedColor, isIssue = false)
            else -> null
        }
    }

    private fun formatChannelStatus(row: ChannelRow): Pair<String, Int> {
        val successColor = ContextCompat.getColor(activity, R.color.success)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val mutedColor = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val warnColor = ContextCompat.getColor(activity, R.color.sim2)
        val dangerColor = ContextCompat.getColor(activity, R.color.danger_text)
        if (!row.configured || row.profile == null) {
            return activity.getString(R.string.conn_badge_unconfigured) to mutedColor
        }
        if (ClientService.pendingSwitchTargetType == row.type) {
            return activity.getString(R.string.conn_badge_connecting) to warnColor
        }
        val probe = ClientService.channelProbes[row.type]
        val isActive = row.type == prefs.connectionMode && row.profile.enabled
        val probeBadge = formatProbeSubtitle(row.type, probe, row.profile.enabled)
        val mqttNoTurn = row.type == "mqtt" && !prefs.hasEnabledTurnForChannel("mqtt", ClientService.cfDynamicHasTurn)
        if (isActive) {
            if (!ClientService.phoneOnline) {
                if (probeBadge != null && probeBadge.isSpecific) {
                    return probeBadge.text to probeBadge.color
                }
                return activity.getString(R.string.conn_badge_active_wait) to warnColor
            }
            val parts = mutableListOf("● ${activity.getString(R.string.conn_badge_active)}")
            if (probe != null && probe.ok && probe.rttMs > 0L) parts.add("${probe.rttMs} ms")
            if (mqttNoTurn) parts.add(activity.getString(R.string.conn_badge_sms_only))
            val color = if (mqttNoTurn) warnColor else successColor
            return parts.joinToString(" · ") to color
        }
        if (!row.profile.enabled) {
            val label = activity.getString(R.string.conn_badge_off)
            return when {
                probeBadge == null -> label to mutedColor
                probeBadge.color == dangerColor -> "$label · ${probeBadge.text}" to dangerColor
                probeBadge.isSpecific || !probeBadge.isIssue -> "$label · ${probeBadge.text}" to mutedColor
                else -> label to mutedColor
            }
        }
        val parts = mutableListOf<String>()
        when {
            probeBadge != null -> parts.add(probeBadge.text)
            probe == null -> parts.add(activity.getString(R.string.conn_relay_probe_wait))
            else -> parts.add("OK")
        }
        if (mqttNoTurn) parts.add(activity.getString(R.string.conn_badge_sms_only))
        val color = when {
            probeBadge?.color == dangerColor -> dangerColor
            probeBadge?.isIssue == true || mqttNoTurn -> warnColor
            probe == null -> mutedColor
            else -> primaryColor
        }
        return parts.joinToString(" · ") to color
    }

    private inner class ChannelsAdapter : RecyclerView.Adapter<ChannelsAdapter.VH>() {
        inner class VH(
            val card: LinearLayout,
            val headerRow: LinearLayout,
            val ivDrag: ImageView,
            val tvTitle: TextView,
            val tvStatus: TextView,
            val swEnabled: MaterialSwitch,
            val ivChevron: ImageView,
            val bodyContainer: LinearLayout
        ) : RecyclerView.ViewHolder(card) {
            var turnSection: TurnProfilesSectionHelper.TurnProfilesSectionView? = null
            var turnWarningView: TextView? = null
            var syncExpandedUi: (() -> Unit)? = null
            var bodyType: String? = null
            var bodyConfigured: Boolean? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val d = activity.resources.displayMetrics.density
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                clipToOutline = true
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
            }

            val tvHeaderRipple = TypedValue()
            val hasHeaderRipple = activity.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                tvHeaderRipple,
                true
            ) && tvHeaderRipple.resourceId != 0
            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (56 * d).toInt()
                isClickable = true
                isFocusable = true
                if (hasHeaderRipple) setBackgroundResource(tvHeaderRipple.resourceId)
                setPadding((4 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            }

            val ivDrag = ImageView(activity).apply {
                setImageResource(R.drawable.ic_drag_handle)
                imageTintList = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val pad = (11 * d).toInt()
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt())
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (4 * d).toInt()
                    marginEnd = (6 * d).toInt()
                }
            }
            val tvTitle = TextView(activity).apply {
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvStatus = TextView(activity).apply {
                textSize = 11.5f
                setTextColor(onSurfaceMuted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
            }
            textCol.addView(tvTitle)
            textCol.addView(tvStatus)

            val swEnabled = MaterialSwitch(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (10 * d).toInt() }
            }

            val ivChevron = ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_down)
                imageTintList = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = LinearLayout.LayoutParams((22 * d).toInt(), (22 * d).toInt())
            }

            headerRow.addView(ivDrag)
            headerRow.addView(textCol)
            headerRow.addView(swEnabled)
            headerRow.addView(ivChevron)

            val bodyContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * d).toInt(), 0, (14 * d).toInt(), (14 * d).toInt())
                visibility = View.GONE
            }

            card.addView(headerRow)
            card.addView(bodyContainer)
            return VH(card, headerRow, ivDrag, tvTitle, tvStatus, swEnabled, ivChevron, bodyContainer)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) {
                val row = rows[position]
                if (payloads.contains(PAYLOAD_HEADER)) {
                    bindHeader(holder, row, animateSwitch = true)
                    if (expandedType == row.type && holder.bodyContainer.visibility == View.VISIBLE) {
                        holder.turnSection?.refreshInPlace()
                        syncExpandedTurnWarning(holder, row)
                        holder.syncExpandedUi?.invoke()
                    }
                }
                if (payloads.contains(PAYLOAD_EXPAND)) {
                    bindExpandedState(holder, row, animateChevron = true)
                }
                return
            }
            onBindViewHolder(holder, position)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            bindHeader(holder, row)

            holder.ivDrag.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    if (row.configured) {
                        rv.parent?.requestDisallowInterceptTouchEvent(true)
                        touchHelper.startDrag(holder)
                    } else {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.conn_configure_first, TransportProfile.shortTitle(row.type)),
                            Toast.LENGTH_SHORT
                        ).show()
                        setExpandedTypeAnimated(row.type)
                    }
                }
                false
            }

            holder.headerRow.setOnClickListener {
                setExpandedTypeAnimated(if (expandedType == row.type) null else row.type)
            }

            bindExpandedState(holder, row, animateChevron = false)
        }

        private fun syncExpandedTurnWarning(holder: VH, row: ChannelRow) {
            val tv = holder.turnWarningView ?: return
            tv.visibility = when (row.type) {
                "mqtt" -> if (prefs.hasEnabledTurnForChannel("mqtt", ClientService.cfDynamicHasTurn)) View.GONE else View.VISIBLE
                "cf" -> {
                    val ready = prefs.hasEnabledTurnForChannel("cf", ClientService.cfDynamicHasTurn) ||
                        lastCfTurnStatus == CloudflareAutoDeployer.TurnDeployStatus.CREATED
                    if (ready) View.GONE else View.VISIBLE
                }
                else -> tv.visibility
            }
        }

        private fun bindExpandedState(holder: VH, row: ChannelRow, animateChevron: Boolean) {
            val isExpanded = expandedType == row.type
            if (animateChevron) {
                MotionTokens.animateChevron(holder.ivChevron, isExpanded)
            } else {
                holder.ivChevron.animate().cancel()
                holder.ivChevron.rotation = if (isExpanded) 180f else 0f
            }
            if (isExpanded) {
                val needsPopulate = holder.bodyContainer.visibility != View.VISIBLE ||
                    holder.bodyContainer.childCount == 0 ||
                    holder.bodyType != row.type ||
                    holder.bodyConfigured != row.configured
                if (needsPopulate) {
                    holder.turnSection = null
                    holder.turnWarningView = null
                    holder.syncExpandedUi = null
                    holder.bodyContainer.removeAllViews()
                    populateExpandedBody(holder, holder.bodyContainer, row)
                    holder.bodyType = row.type
                    holder.bodyConfigured = row.configured
                    holder.bodyContainer.visibility = View.VISIBLE
                } else {
                    holder.turnSection?.refreshInPlace()
                    syncExpandedTurnWarning(holder, row)
                    holder.syncExpandedUi?.invoke()
                }
            } else {
                holder.turnSection = null
                holder.turnWarningView = null
                holder.syncExpandedUi = null
                holder.bodyType = null
                holder.bodyConfigured = null
                holder.bodyContainer.visibility = View.GONE
                holder.bodyContainer.removeAllViews()
            }
        }

        private fun bindHeader(holder: VH, row: ChannelRow, animateSwitch: Boolean = false) {
            val d = activity.resources.displayMetrics.density
            val isConnecting = row.configured && ClientService.pendingSwitchTargetType == row.type
            val isActive = row.configured && row.type == prefs.connectionMode && row.profile?.enabled == true
            val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
            val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
            val bgColor = ContextCompat.getColor(activity, R.color.bg)
            val primaryContainer = ContextCompat.getColor(activity, R.color.primary_container)
            val sim2Bg = ContextCompat.getColor(activity, R.color.sim2_bg)
            val primaryColor = ContextCompat.getColor(activity, R.color.primary)
            val warnColor = ContextCompat.getColor(activity, R.color.sim2)
            val outlineColor = ContextCompat.getColor(activity, R.color.outline)

            holder.card.background = GradientDrawable().apply {
                cornerRadius = 16 * d
                when {
                    isConnecting -> {
                        setColor(ColorUtils.blendARGB(surfaceColor, sim2Bg, 0.45f))
                        setStroke((1.5f * d).toInt().coerceAtLeast(2), warnColor)
                    }
                    isActive -> {
                        setColor(ColorUtils.blendARGB(surfaceColor, primaryContainer, 0.45f))
                        setStroke((1.5f * d).toInt().coerceAtLeast(2), primaryColor)
                    }
                    row.configured -> {
                        setColor(surfaceHigh)
                        setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
                    }
                    else -> {
                        setColor(bgColor)
                        setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(outlineColor, 160))
                    }
                }
            }
            holder.tvTitle.text = TransportProfile.shortTitle(row.type)
            holder.tvTitle.alpha = if (row.configured) 1f else 0.78f
            val (statusText, statusColor) = formatChannelStatus(row)
            holder.tvStatus.text = statusText
            holder.tvStatus.setTextColor(statusColor)
            if (row.configured) {
                holder.ivDrag.setImageResource(R.drawable.ic_drag_handle)
                holder.ivDrag.alpha = 0.85f
            } else {
                holder.ivDrag.setImageResource(R.drawable.ic_add)
                holder.ivDrag.alpha = 0.65f
            }

            holder.swEnabled.setOnCheckedChangeListener(null)
            if (row.configured && row.profile != null) {
                holder.swEnabled.visibility = View.VISIBLE
                if (holder.swEnabled.isChecked != row.profile.enabled) {
                    holder.swEnabled.isChecked = row.profile.enabled
                }
                if (!animateSwitch) {
                    holder.swEnabled.jumpDrawablesToCurrentState()
                }
                val enabledCount = rows.count { it.configured && it.profile?.enabled == true }
                holder.swEnabled.isEnabled = !row.profile.enabled || enabledCount > 1
                holder.swEnabled.setOnCheckedChangeListener { _, checked ->
                    toggleChannelEnabled(row.type, checked)
                }
            } else {
                holder.swEnabled.visibility = View.GONE
            }
        }

        private fun populateExpandedBody(holder: VH, container: LinearLayout, row: ChannelRow) {
            val d = activity.resources.displayMetrics.density
            val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
            val outlineColor = ContextCompat.getColor(activity, R.color.outline)
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
            val warnColor = ContextCompat.getColor(activity, R.color.sim2)

            container.addView(View(activity).apply {
                setBackgroundColor(outlineColor)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (1 * d).toInt().coerceAtLeast(1)
                ).apply { bottomMargin = (10 * d).toInt() }
            })

            fun makeInputField(hintText: String, initial: String, password: Boolean = false): Pair<View, EditText> {
                val et = EditText(activity).apply {
                    hint = hintText
                    setText(initial)
                    setSelection(initial.length)
                    isSingleLine = true
                    maxLines = 1
                    inputType = if (password) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    }
                    textSize = 13.5f
                    setTextColor(onSurface)
                    setHintTextColor(onSurfaceMuted)
                }
                val boxBg = GradientDrawable().apply {
                    setColor(surfaceHigh)
                    cornerRadius = 12 * d
                    setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
                }
                if (!password) {
                    et.setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                    et.background = boxBg
                    et.layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * d).toInt() }
                    return et to et
                }
                val wrapper = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = boxBg
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * d).toInt() }
                }
                et.background = null
                et.setPadding((12 * d).toInt(), (10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt())
                et.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                wrapper.addView(et)

                var visible = false
                val tvRipple = TypedValue()
                activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tvRipple, true)
                val btnEye = ImageButton(activity).apply {
                    setImageResource(R.drawable.ic_visibility)
                    setColorFilter(onSurfaceMuted)
                    setBackgroundResource(tvRipple.resourceId)
                    contentDescription = activity.getString(R.string.cd_toggle_password)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    val p = (8 * d).toInt()
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams((38 * d).toInt(), (38 * d).toInt()).apply {
                        marginEnd = (4 * d).toInt()
                    }
                    setOnClickListener {
                        visible = !visible
                        val selStart = et.selectionStart
                        val selEnd = et.selectionEnd
                        val tf = et.typeface
                        et.inputType = if (visible) {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        } else {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        }
                        et.typeface = tf
                        val len = et.text?.length ?: 0
                        et.setSelection(selStart.coerceIn(0, len), selEnd.coerceIn(0, len))
                        setImageResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility)
                    }
                }
                wrapper.addView(btnEye)
                return wrapper to et
            }

            fun makeTonalBtn(label: String, onClick: () -> Unit): MaterialButton =
                MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
                    text = label
                    isAllCaps = false
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    cornerRadius = (22 * d).toInt()
                    insetTop = 0
                    insetBottom = 0
                    backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary_container)
                    setTextColor(ContextCompat.getColor(activity, R.color.on_primary_container))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (44 * d).toInt()
                    ).apply { topMargin = (4 * d).toInt() }
                    MotionTokens.attachPressSquash(this, 0.97f)
                    setOnClickListener { onClick() }
                }

            fun makeOutlinedBtn(label: String, onClick: () -> Unit): MaterialButton =
                MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = label
                    isAllCaps = false
                    textSize = 13f
                    cornerRadius = (22 * d).toInt()
                    insetTop = 0
                    insetBottom = 0
                    setTextColor(onSurface)
                    strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (42 * d).toInt()
                    ).apply { topMargin = (6 * d).toInt() }
                    MotionTokens.attachPressSquash(this, 0.97f)
                    setOnClickListener { onClick() }
                }

            fun makeDisclosureRow(
                labelRes: Int,
                initiallyExpanded: Boolean,
                onToggle: (Boolean) -> Unit
            ): LinearLayout {
                val tvRipple = TypedValue()
                val hasRipple = activity.theme.resolveAttribute(
                    android.R.attr.selectableItemBackground,
                    tvRipple,
                    true
                ) && tvRipple.resourceId != 0
                val chevron = ImageView(activity).apply {
                    setImageResource(R.drawable.ic_chevron_down)
                    imageTintList = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    rotation = if (initiallyExpanded) 180f else 0f
                    layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt())
                }
                var expanded = initiallyExpanded
                return LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = (48 * d).toInt()
                    isClickable = true
                    isFocusable = true
                    if (hasRipple) setBackgroundResource(tvRipple.resourceId)
                    setPadding((2 * d).toInt(), (8 * d).toInt(), (2 * d).toInt(), (8 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (4 * d).toInt() }
                    addView(TextView(activity).apply {
                        text = activity.getString(labelRes)
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(onSurfaceMuted)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = (8 * d).toInt()
                        }
                    })
                    addView(chevron)
                    setOnClickListener {
                        expanded = !expanded
                        MotionTokens.beginExpandTransition(resolveTransitionRoot())
                        MotionTokens.animateChevron(chevron, expanded)
                        onToggle(expanded)
                        rv.requestLayout()
                    }
                }
            }

            fun watchFields(vararg fields: EditText, onChange: () -> Unit) {
                val tw = object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) = onChange()
                }
                for (f in fields) f.addTextChangedListener(tw)
            }

            fun isServerOnline(): Boolean = ClientService.phoneOnline
            fun isActiveChannel(): Boolean = row.configured && row.type == prefs.connectionMode
            fun isActiveOnline(): Boolean = isActiveChannel() && isServerOnline()
            val title = TransportProfile.shortTitle(row.type)

            when (row.type) {
                "p2p" -> {
                    val origAddr = prefs.redmiAddr
                    val origTok = prefs.token
                    val (addrView, etAddr) = makeInputField("100.x.y.z:8765", origAddr)
                    val (tokView, etTok) = makeInputField(activity.getString(R.string.hint_client_token), origTok, password = true)
                    container.addView(addrView)
                    container.addView(tokView)

                    lateinit var primaryBtn: MaterialButton
                    fun isDirty(): Boolean =
                        ClientLogic.sanitizeToken(etAddr.text.toString()) != ClientLogic.sanitizeToken(origAddr) ||
                            ClientLogic.sanitizeToken(etTok.text.toString()) != ClientLogic.sanitizeToken(origTok)

                    fun syncP2pAction() {
                        val dirty = isDirty()
                        val serverOnline = isServerOnline()
                        val activeChannel = isActiveChannel()
                        when {
                            !row.configured -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(
                                    if (serverOnline) R.string.btn_verify_save_backup else R.string.btn_connect_channel
                                )
                            }
                            dirty -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(
                                    if (serverOnline) R.string.btn_apply_update_server else R.string.btn_connect_channel
                                )
                            }
                            activeChannel && serverOnline -> {
                                primaryBtn.visibility = View.GONE
                            }
                            activeChannel -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_reconnect_channel)
                            }
                            else -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_switch_to_channel, title)
                            }
                        }
                    }

                    primaryBtn = makeTonalBtn("") {
                        val dirty = isDirty()
                        val serverOnline = isServerOnline()
                        val activeChannel = isActiveChannel()
                        val typedAddr = ClientLogic.sanitizeToken(etAddr.text.toString())
                        val typedTok = ClientLogic.sanitizeToken(etTok.text.toString())
                        if (!row.configured && serverOnline && !activeChannel && typedAddr.isBlank() && typedTok.isBlank()) {
                            provisionChannelOnServer("p2p", addr = typedAddr)
                        } else if (dirty && serverOnline && !activeChannel) {
                            if (typedAddr.isNotBlank()) prefs.redmiAddr = typedAddr
                            if (typedTok.isNotBlank()) prefs.token = typedTok
                            prefs.syncLegacyFieldsIntoProfiles(makeCurrentPrimary = false)
                            provisionChannelOnServer("p2p", addr = typedAddr)
                        } else {
                            connectOrSaveChannel("p2p", etAddr.text.toString(), etTok.text.toString())
                            if (dirty && serverOnline && activeChannel) {
                                provisionChannelOnServer("p2p", addr = etAddr.text.toString())
                            }
                        }
                    }
                    container.addView(primaryBtn)
                    holder.syncExpandedUi = ::syncP2pAction
                    watchFields(etAddr, etTok) { syncP2pAction() }
                    syncP2pAction()
                }
                "mqtt" -> {
                    maybeProbeTurnProfiles()
                    val turnConfigured = prefs.hasEnabledTurnForChannel("mqtt", ClientService.cfDynamicHasTurn)
                    val onlyRelayConfigured = rows.count { it.configured } <= 1
                    val tvMqttWarn = TextView(activity).apply {
                        text = activity.getString(
                            if (onlyRelayConfigured) R.string.tone_relay_onboarding_note else R.string.tone_relay_sms_only_note
                        )
                        textSize = 12f
                        setTextColor(warnColor)
                        visibility = if (turnConfigured) View.GONE else View.VISIBLE
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (8 * d).toInt() }
                    }
                    holder.turnWarningView = tvMqttWarn
                    container.addView(tvMqttWarn)
                    val origTok = prefs.mqttToken
                    val origBroker = prefs.mqttBrokerUrl
                    val (tokView, etTok) = makeInputField(activity.getString(R.string.hint_client_token), origTok, password = true)
                    container.addView(tokView)

                    val mqttTurnSection = turnHelper.buildSection("mqtt") { isCfBuiltInTurnAvailable() }
                    holder.turnSection = mqttTurnSection
                    container.addView(mqttTurnSection)

                    val tvAdv = TextView(activity).apply {
                        text = activity.getString(
                            if (mqttAdvancedExpanded) R.string.mqtt_advanced_expanded else R.string.mqtt_advanced_collapsed
                        )
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(onSurfaceMuted)
                        setPadding(0, (4 * d).toInt(), 0, (6 * d).toInt())
                    }
                    val advBox = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = if (mqttAdvancedExpanded) View.VISIBLE else View.GONE
                    }
                    val (brokerView, etBroker) = makeInputField(activity.getString(R.string.hint_mqtt_broker), origBroker)
                    advBox.addView(brokerView)
                    advBox.addView(TextView(activity).apply {
                        text = activity.getString(R.string.hint_mqtt_public_warn)
                        textSize = 11f
                        setTextColor(onSurfaceMuted)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (8 * d).toInt() }
                    })
                    tvAdv.setOnClickListener {
                        MotionTokens.beginExpandTransition(resolveTransitionRoot())
                        mqttAdvancedExpanded = !mqttAdvancedExpanded
                        advBox.visibility = if (mqttAdvancedExpanded) View.VISIBLE else View.GONE
                        tvAdv.text = activity.getString(
                            if (mqttAdvancedExpanded) R.string.mqtt_advanced_expanded else R.string.mqtt_advanced_collapsed
                        )
                        rv.requestLayout()
                    }
                    container.addView(tvAdv)
                    container.addView(advBox)

                    lateinit var primaryBtn: MaterialButton
                    fun isDirty(): Boolean =
                        ClientLogic.sanitizeToken(etTok.text.toString()) != ClientLogic.sanitizeToken(origTok) ||
                            etBroker.text.toString().trim() != origBroker.trim()

                    fun syncMqttAction() {
                        val dirty = isDirty()
                        val serverOnline = isServerOnline()
                        val activeChannel = isActiveChannel()
                        when {
                            !row.configured -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(
                                    if (serverOnline) R.string.btn_verify_save_backup else R.string.btn_connect_channel
                                )
                            }
                            dirty -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(
                                    if (serverOnline) R.string.btn_apply_update_server else R.string.btn_connect_channel
                                )
                            }
                            activeChannel && serverOnline -> {
                                primaryBtn.visibility = View.GONE
                            }
                            activeChannel -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_reconnect_channel)
                            }
                            else -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_switch_to_channel, title)
                            }
                        }
                    }

                    primaryBtn = makeTonalBtn("") {
                        val dirty = isDirty()
                        val serverOnline = isServerOnline()
                        val activeChannel = isActiveChannel()
                        val typedTok = ClientLogic.sanitizeToken(etTok.text.toString())
                        val typedBroker = etBroker.text.toString().trim()
                        if ((!row.configured || dirty) && serverOnline && !activeChannel) {
                            if (typedTok.isNotBlank()) prefs.mqttToken = typedTok
                            prefs.mqttBrokerUrl = typedBroker
                            prefs.syncLegacyFieldsIntoProfiles(makeCurrentPrimary = false)
                            provisionChannelOnServer(
                                type = "mqtt",
                                broker = typedBroker,
                                turnUrl = prefs.turnUrl,
                                turnUser = prefs.turnUser,
                                turnPass = prefs.turnPass
                            )
                        } else {
                            connectOrSaveChannel(
                                type = "mqtt",
                                addr = "",
                                tokenOrKey = etTok.text.toString(),
                                broker = typedBroker,
                                turnUrl = prefs.turnUrl,
                                turnUser = prefs.turnUser,
                                turnPass = prefs.turnPass
                            )
                            if (dirty && serverOnline && activeChannel) {
                                provisionChannelOnServer(
                                    type = "mqtt",
                                    broker = typedBroker,
                                    turnUrl = prefs.turnUrl,
                                    turnUser = prefs.turnUser,
                                    turnPass = prefs.turnPass
                                )
                            }
                        }
                    }
                    container.addView(primaryBtn)
                    holder.syncExpandedUi = ::syncMqttAction
                    watchFields(etTok, etBroker) { syncMqttAction() }
                    syncMqttAction()
                }
                "cf" -> {
                    maybeProbeTurnProfiles()
                    val origUrl = prefs.cfWorkerUrl
                    val cfTurnReady = prefs.hasEnabledTurnForChannel("cf", ClientService.cfDynamicHasTurn) ||
                        lastCfTurnStatus == CloudflareAutoDeployer.TurnDeployStatus.CREATED
                    val cfSyncActions = mutableListOf<() -> Unit>()
                    var lastSavedApiToken = prefs.cfApiToken

                    val (apiTokView, etCfApiTok) = makeInputField(
                        activity.getString(R.string.cf_hint_api_token),
                        lastSavedApiToken,
                        password = true
                    )
                    val savedCfPhoneTok = pendingPhoneTokens["cf"].orEmpty().ifBlank { prefs.cfPhoneToken }
                    val phoneTokHint = if (row.configured && savedCfPhoneTok.isBlank()) {
                        activity.getString(R.string.provision_phone_token_saved_hint)
                    } else {
                        activity.getString(R.string.provision_phone_token_hint)
                    }
                    val (urlView, etUrl) = makeInputField("https://tone-cf-relay....workers.dev", origUrl)
                    val (phoneTokView, etPhoneTok) = makeInputField(
                        phoneTokHint,
                        savedCfPhoneTok,
                        password = true
                    )

                    fun buildAutoDeployBlock(parent: LinearLayout) {
                        val step1Row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = (8 * d).toInt() }
                        }
                        step1Row.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            text = activity.getString(R.string.cf_step1_api_token)
                            isAllCaps = false
                            textSize = 12.5f
                            setTextColor(onSurface)
                            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                            cornerRadius = (20 * d).toInt()
                            insetTop = 0
                            insetBottom = 0
                            layoutParams = LinearLayout.LayoutParams(0, (42 * d).toInt(), 1f)
                            setOnClickListener {
                                runCatching {
                                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CloudflareAutoDeployer.API_TOKENS_URL)))
                                }.onFailure {
                                    Toast.makeText(activity, CloudflareAutoDeployer.API_TOKENS_URL, Toast.LENGTH_LONG).show()
                                }
                            }
                        })
                        step1Row.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            text = "?"
                            isAllCaps = false
                            textSize = 15f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(onSurface)
                            gravity = Gravity.CENTER
                            includeFontPadding = false
                            setPadding(0, 0, 0, 0)
                            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                            cornerRadius = (21 * d).toInt()
                            insetTop = 0
                            insetBottom = 0
                            minWidth = 0
                            minimumWidth = 0
                            layoutParams = LinearLayout.LayoutParams((42 * d).toInt(), (42 * d).toInt()).apply {
                                marginStart = (6 * d).toInt()
                            }
                            setOnClickListener {
                                val dlg = AlertDialog.Builder(activity)
                                    .setTitle(activity.getString(R.string.provision_cf_help_title))
                                    .setMessage(activity.getString(R.string.provision_cf_help_msg))
                                    .setPositiveButton(activity.getString(R.string.btn_close), null)
                                    .show()
                                onShowDialog(dlg)
                            }
                        })
                        parent.addView(step1Row)
                        parent.addView(apiTokView)
                        fun flushCfApiToken() {
                            cfTokenDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
                            cfTokenDebounceRunnable = null
                            val edited = ClientLogic.sanitizeToken(etCfApiTok.text.toString())
                            if (edited != lastSavedApiToken) {
                                lastSavedApiToken = edited
                                prefs.cfApiToken = edited
                                prefs.cfAccountId = ""
                                CloudflareQuotaClient.invalidateCache()
                                if (!activity.isFinishing && !activity.isDestroyed && (edited.isEmpty() || edited.length >= 20)) {
                                    turnHelper.refreshAllActiveSections()
                                }
                            }
                        }
                        watchFields(etCfApiTok) {
                            cfTokenDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
                            val r = Runnable { flushCfApiToken() }
                            cfTokenDebounceRunnable = r
                            mainHandler.postDelayed(r, 400L)
                        }
                        etCfApiTok.setOnFocusChangeListener { _, hasFocus ->
                            if (!hasFocus) flushCfApiToken()
                        }
                        etCfApiTok.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) {}
                            override fun onViewDetachedFromWindow(v: View) {
                                flushCfApiToken()
                            }
                        })

                        lateinit var btnAutoDeploy: MaterialButton
                        btnAutoDeploy = makeTonalBtn(
                            activity.getString(if (cfDeploying) R.string.cf_deploy_step_upload else R.string.cf_step2_auto_deploy)
                        ) {
                            if (cfDeploying) return@makeTonalBtn
                            flushCfApiToken()
                            val rawApi = ClientLogic.sanitizeToken(etCfApiTok.text.toString())
                            if (rawApi.length < 20) {
                                MotionTokens.shakeError(apiTokView)
                                Toast.makeText(activity, activity.getString(R.string.cf_err_enter_api_token), Toast.LENGTH_LONG).show()
                                return@makeTonalBtn
                            }
                            if (rawApi != lastSavedApiToken) {
                                lastSavedApiToken = rawApi
                                prefs.cfApiToken = rawApi
                            }
                            cfDeploying = true
                            btnAutoDeploy.isEnabled = false
                            btnAutoDeploy.text = activity.getString(R.string.cf_deploy_step_account)
                            val existingPhoneTok = ClientLogic.sanitizeToken(etPhoneTok.text.toString())
                            val cfAlreadyConfigured = prefs.getTransportProfiles().any { it.type == "cf" && it.isValidForClient() } &&
                                prefs.cfPhoneToken.isNotBlank()
                            val appCtx = activity.applicationContext
                            Thread({
                                val res = CloudflareAutoDeployer.deploy(
                                    context = appCtx,
                                    rawApiToken = rawApi,
                                    existingPhoneToken = existingPhoneTok,
                                    preserveExistingPhoneSecret = cfAlreadyConfigured,
                                    onStep = { step ->
                                        val stepResId = when (step) {
                                            "account" -> R.string.cf_deploy_step_account
                                            "subdomain" -> R.string.cf_deploy_step_subdomain
                                            "upload" -> R.string.cf_deploy_step_upload
                                            "secret" -> R.string.cf_deploy_step_secret
                                            "turn" -> R.string.cf_deploy_step_turn
                                            "enable" -> R.string.cf_deploy_step_enable
                                            else -> R.string.cf_deploy_step_warmup
                                        }
                                        activity.runOnUiThread {
                                            if (!activity.isFinishing && !activity.isDestroyed) {
                                                btnAutoDeploy.text = activity.getString(stepResId)
                                            }
                                        }
                                    },
                                    onLog = { line -> ClientService.onLog?.invoke(line) }
                                )
                                activity.runOnUiThread {
                                    cfDeploying = false
                                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                    btnAutoDeploy.isEnabled = true
                                    btnAutoDeploy.text = activity.getString(R.string.cf_step2_auto_deploy)
                                    if (res.ok) {
                                        lastCfTurnStatus = res.turnStatus
                                        if (rawApi != lastSavedApiToken) {
                                            lastSavedApiToken = rawApi
                                            prefs.cfApiToken = rawApi
                                        }
                                        if (res.accountId.isNotBlank()) prefs.cfAccountId = res.accountId
                                        CloudflareQuotaClient.invalidateCache()
                                        if (res.phoneToken.isNotBlank()) {
                                            pendingPhoneTokens["cf"] = res.phoneToken
                                            prefs.cfPhoneToken = res.phoneToken
                                            etPhoneTok.setText(res.phoneToken)
                                            etPhoneTok.setSelection(res.phoneToken.length)
                                        }
                                        etUrl.setText(res.workerUrl)
                                        etUrl.setSelection(res.workerUrl.length)
                                        if (ClientService.phoneOnline && ClientService.instance != null) {
                                            val isFreshSecret = res.phoneToken.isNotBlank()
                                            val okToastRes = if (isFreshSecret) {
                                                when (res.turnStatus) {
                                                    CloudflareAutoDeployer.TurnDeployStatus.CREATED -> R.string.cf_deploy_ok_turn
                                                    CloudflareAutoDeployer.TurnDeployStatus.SKIPPED_BILLING -> R.string.cf_deploy_ok_billing
                                                    CloudflareAutoDeployer.TurnDeployStatus.FAILED -> R.string.cf_deploy_ok_turn_err
                                                    CloudflareAutoDeployer.TurnDeployStatus.SKIPPED_PERMISSION -> R.string.cf_deploy_ok_no_turn
                                                }
                                            } else {
                                                if (res.turnStatus == CloudflareAutoDeployer.TurnDeployStatus.CREATED) {
                                                    R.string.cf_deploy_ok_updated_turn
                                                } else {
                                                    R.string.cf_deploy_ok_updated_no_turn
                                                }
                                            }
                                            Toast.makeText(activity, activity.getString(okToastRes), Toast.LENGTH_LONG).show()
                                            if (isFreshSecret) {
                                                provisionChannelOnServer(
                                                    type = "cf",
                                                    addr = res.workerUrl,
                                                    phoneToken = res.phoneToken,
                                                    shakeAddr = urlView,
                                                    shakeToken = phoneTokView
                                                )
                                            } else {
                                                // Existing Worker secret preserved — refresh TURN & UI without clobbering PHONE_TOKEN.
                                                ClientService.instance?.refreshCfBuiltInTurnAsync()
                                                refresh(forceFullRebind = true)
                                            }
                                        } else {
                                            if (res.phoneToken.isNotBlank()) {
                                                SharedHelpers.copySensitiveToClipboard(activity, "PHONE_TOKEN", res.phoneToken)
                                                Toast.makeText(
                                                    activity,
                                                    activity.getString(R.string.cf_deploy_ok_offline, res.workerUrl),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            } else {
                                                Toast.makeText(
                                                    activity,
                                                    activity.getString(R.string.cf_deploy_ok_offline_updated, res.workerUrl),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    } else {
                                        val msg = if (res.needsSubdomainInit) {
                                            activity.getString(R.string.cf_deploy_err_subdomain_hint, res.detail)
                                        } else {
                                            activity.getString(R.string.cf_deploy_err, res.detail)
                                        }
                                        val b = AlertDialog.Builder(activity)
                                            .setTitle(activity.getString(R.string.cf_deploy_err_title))
                                            .setMessage(msg)
                                            .setPositiveButton(activity.getString(R.string.btn_close), null)
                                        if (res.needsSubdomainInit) {
                                            b.setNeutralButton(activity.getString(R.string.cf_btn_open_workers)) { _, _ ->
                                                runCatching {
                                                    activity.startActivity(
                                                        Intent(Intent.ACTION_VIEW, Uri.parse(CloudflareAutoDeployer.WORKERS_DASHBOARD_URL))
                                                    )
                                                }
                                            }
                                        }
                                        onShowDialog(b.show())
                                    }
                                }
                            }, "cf-auto-deploy").start()
                        }
                        btnAutoDeploy.isEnabled = !cfDeploying
                        parent.addView(btnAutoDeploy)
                    }

                    fun buildManualAndTurnBlock(parent: LinearLayout) {
                        parent.addView(urlView)
                        parent.addView(phoneTokView)
                        val btnVerifyManual = makeOutlinedBtn(activity.getString(R.string.btn_verify_save_backup)) {
                            val rawUrl = ClientLogic.sanitizeToken(etUrl.text.toString()).trimEnd('/')
                            val rawTok = ClientLogic.sanitizeToken(etPhoneTok.text.toString())
                            if (rawTok.isNotBlank()) {
                                pendingPhoneTokens["cf"] = rawTok
                                prefs.cfPhoneToken = rawTok
                            }
                            provisionChannelOnServer(
                                type = "cf",
                                addr = rawUrl,
                                phoneToken = rawTok,
                                shakeAddr = urlView,
                                shakeToken = phoneTokView
                            )
                        }
                        val tvOfflineHint = TextView(activity).apply {
                            text = activity.getString(R.string.conn_offline_provision_hint)
                            textSize = 11.5f
                            setTextColor(onSurfaceMuted)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = (2 * d).toInt() }
                        }
                        parent.addView(btnVerifyManual)
                        parent.addView(tvOfflineHint)
                        cfSyncActions += {
                            val online = isServerOnline()
                            btnVerifyManual.visibility = if (online) View.VISIBLE else View.GONE
                            tvOfflineHint.visibility = if (online) View.GONE else View.VISIBLE
                        }
                    }

                    if (!row.configured) {
                        // Unconfigured CF: clean Auto-Deploy upfront + collapsible Manual & TURN
                        buildAutoDeployBlock(container)

                        val manualBox = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            visibility = if (cfManualExpanded) View.VISIBLE else View.GONE
                        }
                        buildManualAndTurnBlock(manualBox)
                        val cfTurnSection = turnHelper.buildSection("cf") { isCfBuiltInTurnAvailable() }
                        holder.turnSection = cfTurnSection
                        manualBox.addView(cfTurnSection)
                        val manualRow = makeDisclosureRow(R.string.cf_manual_label, cfManualExpanded) { nowExpanded ->
                            cfManualExpanded = nowExpanded
                            manualBox.visibility = if (nowExpanded) View.VISIBLE else View.GONE
                        }
                        container.addView(manualRow)
                        container.addView(manualBox)
                    } else {
                        // Configured CF: warn ONLY when no TURN enabled; omit non-clickable active pill
                        val tvCfWarn = TextView(activity).apply {
                            text = activity.getString(R.string.cf_turn_missing_note)
                            textSize = 12f
                            setTextColor(warnColor)
                            visibility = if (cfTurnReady) View.GONE else View.VISIBLE
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = (8 * d).toInt() }
                        }
                        holder.turnWarningView = tvCfWarn
                        container.addView(tvCfWarn)
                        val btnCfAction = makeTonalBtn("") {
                            connectOrSaveChannel("cf", prefs.cfWorkerUrl, prefs.cfE2eKey)
                        }
                        container.addView(btnCfAction)
                        cfSyncActions += {
                            when {
                                isActiveOnline() -> btnCfAction.visibility = View.GONE
                                isActiveChannel() -> {
                                    btnCfAction.visibility = View.VISIBLE
                                    btnCfAction.text = activity.getString(R.string.btn_reconnect_channel)
                                }
                                else -> {
                                    btnCfAction.visibility = View.VISIBLE
                                    btnCfAction.text = activity.getString(R.string.btn_switch_to_channel, title)
                                }
                            }
                        }

                        val cfTurnSection = turnHelper.buildSection("cf") { isCfBuiltInTurnAvailable() }
                        holder.turnSection = cfTurnSection
                        container.addView(cfTurnSection)

                        val settingsBox = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            visibility = if (cfManualExpanded) View.VISIBLE else View.GONE
                        }
                        buildAutoDeployBlock(settingsBox)
                        settingsBox.addView(View(activity).apply {
                            setBackgroundColor(outlineColor)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                (1 * d).toInt().coerceAtLeast(1)
                            ).apply { topMargin = (10 * d).toInt(); bottomMargin = (10 * d).toInt() }
                        })
                        buildManualAndTurnBlock(settingsBox)
                        val settingsRow = makeDisclosureRow(R.string.cf_settings_label, cfManualExpanded) { nowExpanded ->
                            cfManualExpanded = nowExpanded
                            settingsBox.visibility = if (nowExpanded) View.VISIBLE else View.GONE
                        }
                        container.addView(settingsRow)
                        container.addView(settingsBox)
                    }
                    holder.syncExpandedUi = { cfSyncActions.forEach { it() } }
                    holder.syncExpandedUi?.invoke()
                }
                "vps" -> {
                    val origUrl = prefs.vpsUrl
                    val origPhoneTok = pendingPhoneTokens["vps"].orEmpty()
                    val vpsPhoneTokHint = if (row.configured && origPhoneTok.isBlank()) {
                        activity.getString(R.string.provision_phone_token_saved_hint)
                    } else {
                        activity.getString(R.string.provision_phone_token_hint)
                    }
                    val (urlView, etUrl) = makeInputField("https://your-vps.example", origUrl)
                    val (phoneTokView, etPhoneTok) = makeInputField(
                        vpsPhoneTokHint,
                        origPhoneTok,
                        password = true
                    )
                    val helperRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (8 * d).toInt() }
                    }
                    helperRow.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = activity.getString(R.string.provision_btn_gen_token)
                        isAllCaps = false
                        textSize = 12.5f
                        setTextColor(onSurface)
                        strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                        cornerRadius = (20 * d).toInt()
                        insetTop = 0
                        insetBottom = 0
                        layoutParams = LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f)
                        setOnClickListener {
                            val bytes = ByteArray(32)
                            SecureRandom().nextBytes(bytes)
                            val generated = bytes.joinToString("") { "%02x".format(it) }
                            pendingPhoneTokens["vps"] = generated
                            etPhoneTok.setText(generated)
                            etPhoneTok.setSelection(generated.length)
                            SharedHelpers.copySensitiveToClipboard(activity, "PHONE_TOKEN", generated)
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.provision_toast_token_copied, "VPS (.env)"),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    })
                    helperRow.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = "?"
                        isAllCaps = false
                        textSize = 15f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(onSurface)
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        setPadding(0, 0, 0, 0)
                        strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                        cornerRadius = (20 * d).toInt()
                        insetTop = 0
                        insetBottom = 0
                        minWidth = 0
                        minimumWidth = 0
                        layoutParams = LinearLayout.LayoutParams((40 * d).toInt(), (40 * d).toInt()).apply {
                            marginStart = (6 * d).toInt()
                        }
                        setOnClickListener {
                            val dlg = AlertDialog.Builder(activity)
                                .setTitle(activity.getString(R.string.provision_vps_help_title))
                                .setMessage(activity.getString(R.string.provision_vps_help_msg))
                                .setPositiveButton(activity.getString(R.string.btn_close), null)
                                .show()
                            onShowDialog(dlg)
                        }
                    })
                    container.addView(helperRow)
                    container.addView(urlView)
                    container.addView(phoneTokView)

                    lateinit var primaryBtn: MaterialButton
                    val tvOfflineHint = TextView(activity).apply {
                        text = activity.getString(R.string.conn_offline_provision_hint)
                        textSize = 11.5f
                        setTextColor(onSurfaceMuted)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = (2 * d).toInt() }
                    }
                    fun isDirty(): Boolean =
                        ClientLogic.sanitizeToken(etUrl.text.toString()).trimEnd('/') != origUrl.trimEnd('/') ||
                            ClientLogic.sanitizeToken(etPhoneTok.text.toString()) != ClientLogic.sanitizeToken(origPhoneTok)

                    fun syncVpsAction() {
                        val dirty = isDirty()
                        val serverOnline = isServerOnline()
                        val activeChannel = isActiveChannel()
                        tvOfflineHint.visibility = if (!row.configured && !serverOnline) View.VISIBLE else View.GONE
                        when {
                            !row.configured && !serverOnline -> {
                                primaryBtn.visibility = View.GONE
                            }
                            !row.configured -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_verify_save_backup)
                            }
                            dirty && serverOnline -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_apply_update_server)
                            }
                            activeChannel && serverOnline -> {
                                primaryBtn.visibility = View.GONE
                            }
                            activeChannel -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_reconnect_channel)
                            }
                            else -> {
                                primaryBtn.visibility = View.VISIBLE
                                primaryBtn.text = activity.getString(R.string.btn_switch_to_channel, title)
                            }
                        }
                    }

                    primaryBtn = makeTonalBtn("") {
                        val dirty = isDirty()
                        if ((!row.configured || dirty) && isServerOnline()) {
                            val cleanVpsTok = etPhoneTok.text.toString().trim()
                            if (cleanVpsTok.isNotBlank()) pendingPhoneTokens["vps"] = cleanVpsTok
                            provisionChannelOnServer(
                                type = "vps",
                                addr = etUrl.text.toString(),
                                phoneToken = etPhoneTok.text.toString(),
                                shakeAddr = urlView,
                                shakeToken = phoneTokView
                            )
                        } else {
                            connectOrSaveChannel("vps", etUrl.text.toString(), prefs.vpsE2eKey)
                        }
                    }
                    container.addView(primaryBtn)
                    container.addView(tvOfflineHint)
                    holder.syncExpandedUi = ::syncVpsAction
                    watchFields(etUrl, etPhoneTok) { syncVpsAction() }
                    syncVpsAction()
                }
            }
        }
    }

    companion object {
        private const val PAYLOAD_HEADER = "header"
        private const val PAYLOAD_EXPAND = "expand"
    }
}
