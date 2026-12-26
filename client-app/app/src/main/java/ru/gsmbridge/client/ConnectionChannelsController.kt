package ru.gsmbridge.client

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONObject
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
    private val onShowDialog: (AlertDialog) -> Unit,
    private val transitionRoot: ViewGroup? = null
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
    private var isDragging = false

    // Temporary in-memory PHONE_TOKEN per relay type so generating in Step 1 persists across refreshes.
    private val pendingPhoneTokens = mutableMapOf<String, String>()

    private lateinit var adapter: ChannelsAdapter
    private lateinit var touchHelper: ItemTouchHelper

    fun init() {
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
                    if (expandedType != null) {
                        expandedType = null
                        rv.post { adapter.notifyDataSetChanged() }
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
                isDragging = false
                recyclerView.post { commitReorderedRows() }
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
        val prevProfiles = rows.map { it.profile }
        rebuildRows()
        val newOrder = rows.map { it.type to it.configured }
        val newProfiles = rows.map { it.profile }
        if (forceFullRebind || expandedType == null || prevOrder != newOrder) {
            adapter.notifyDataSetChanged()
        } else if (prevProfiles != newProfiles) {
            for (i in rows.indices) {
                if (rows[i].type == expandedType) {
                    adapter.notifyItemChanged(i, PAYLOAD_HEADER)
                } else {
                    adapter.notifyItemChanged(i)
                }
            }
        } else {
            adapter.notifyItemRangeChanged(0, rows.size, PAYLOAD_HEADER)
        }
    }

    fun expandChannel(type: String) {
        setExpandedTypeAnimated(type)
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
        val all = prefs.getTransportProfiles()
        val configuredList = all.filter { it.isValidForClient() }
            .sortedWith(compareBy<TransportProfile> { !it.enabled }.thenBy { it.priority })
        val seen = LinkedHashSet<String>()
        rows.clear()
        for (p in configuredList) {
            if (seen.add(p.type)) rows.add(ChannelRow(p.type, p, configured = true))
        }
        for (t in canonicalOrder) {
            if (seen.add(t)) {
                val partial = all.firstOrNull { it.type == t }
                rows.add(ChannelRow(t, partial, configured = false))
            }
        }
    }

    private fun normalizeConfiguredProfiles(): List<TransportProfile> {
        val enabled = mutableListOf<TransportProfile>()
        val disabled = mutableListOf<TransportProfile>()
        for (r in rows) {
            val p = r.profile ?: continue
            if (!r.configured) continue
            if (p.enabled) enabled.add(p) else disabled.add(p)
        }
        if (enabled.isEmpty() && disabled.isNotEmpty()) {
            enabled.add(disabled.removeAt(0).copy(enabled = true))
        }
        return TransportProfile.normalizeOrder(
            enabled.mapIndexed { i, p -> p.copy(priority = i) } +
                disabled.mapIndexed { i, p -> p.copy(priority = enabled.size + i) }
        )
    }

    private fun commitReorderedRows() {
        val configuredRows = rows.filter { it.configured && it.profile != null }
        if (configuredRows.isEmpty()) {
            refresh(forceFullRebind = true)
            return
        }
        // If user dragged a disabled configured channel to #1, enable it as the new primary.
        val top = configuredRows.first()
        if (top.profile != null && !top.profile.enabled) {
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
            refresh(forceFullRebind = true)
            return
        }

        val allExisting = prefs.getTransportProfiles()
        val mergedIds = merged.map { it.id }.toSet()
        val fullMerged = TransportProfile.normalizeOrder(
            merged + allExisting.filter { it.id !in mergedIds }.mapIndexed { i, p -> p.copy(priority = merged.size + i) }
        )
        val svc = ClientService.instance

        if (primaryChanged && svc != null && ClientService.connected && ClientService.phoneOnline) {
            if (!svc.requestManagedSwitch(newPrimary, fullMerged)) {
                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                refresh(forceFullRebind = true)
            } else {
                refresh(forceFullRebind = true)
            }
            return
        }

        prefs.saveTransportProfiles(fullMerged)
        if (primaryChanged) {
            prefs.applyProfile(newPrimary)
            prefs.clientEnabled = true
            onSwitchOrSaveApplied(newPrimary.type)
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
            }
            Toast.makeText(activity, activity.getString(R.string.conn_priority_saved), Toast.LENGTH_SHORT).show()
        }
        refresh(forceFullRebind = true)
    }

    private fun toggleChannelEnabled(type: String, nowEnabled: Boolean) {
        val idx = rows.indexOfFirst { it.type == type }
        if (idx < 0) return
        val row = rows[idx]
        val prof = row.profile ?: return
        if (!row.configured) return
        val enabledCount = rows.count { it.configured && it.profile?.enabled == true }
        if (!nowEnabled && enabledCount <= 1) {
            refresh(forceFullRebind = true)
            return
        }
        if (!nowEnabled && type == prefs.connectionMode && ClientService.activeCallState != "idle") {
            Toast.makeText(activity, activity.getString(R.string.toast_finish_call_before_switch), Toast.LENGTH_SHORT).show()
            refresh(forceFullRebind = true)
            return
        }
        rows[idx] = row.copy(profile = prof.copy(enabled = nowEnabled))
        commitReorderedRows()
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
                if (!ClientLogic.hasLocalTailscaleInterface()) {
                    Toast.makeText(activity, activity.getString(R.string.toast_enable_tailscale_client), Toast.LENGTH_LONG).show()
                }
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
        ClientService.instance?.probeToneRelayAsync(force = true)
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
                JSONObject().put("addr", cleanUrl).put("phone_token", cleanTok)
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

    private fun formatChannelStatus(row: ChannelRow): Pair<String, Int> {
        val successColor = ContextCompat.getColor(activity, R.color.success)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val mutedColor = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val warnColor = ContextCompat.getColor(activity, R.color.sim2)
        if (!row.configured || row.profile == null) {
            return activity.getString(R.string.conn_badge_unconfigured) to mutedColor
        }
        val isActive = row.type == prefs.connectionMode
        val mqttNoTurn = row.type == "mqtt" && ClientLogic.isToneRelayCallBlocked("mqtt", prefs.turnUrl)
        if (isActive) {
            return when {
                ClientService.phoneOnline && mqttNoTurn ->
                    "${activity.getString(R.string.conn_badge_active)} · ${activity.getString(R.string.conn_badge_sms_only)}" to warnColor
                ClientService.phoneOnline ->
                    "● ${activity.getString(R.string.conn_badge_active)}" to successColor
                else ->
                    activity.getString(R.string.conn_badge_active_wait) to warnColor
            }
        }
        if (!row.profile.enabled) {
            return activity.getString(R.string.conn_badge_off) to mutedColor
        }
        if (row.type == "mqtt") {
            val cOk = ClientService.clientMqttProbeOk
            val cMs = ClientService.clientMqttProbeMs
            val t = ClientService.lastTelemetry
            val sHas = t != null && t.has("mqtt_probe_ok") && !t.isNull("mqtt_probe_ok")
            val sOk = if (sHas) t!!.optBoolean("mqtt_probe_ok") else null
            val probe = when {
                cOk == false || sOk == false -> activity.getString(R.string.conn_relay_probe_err)
                cOk == true && cMs > 0L -> "${cMs} ms"
                else -> null
            }
            val parts = mutableListOf(activity.getString(R.string.conn_badge_backup))
            if (probe != null) parts.add(probe)
            if (mqttNoTurn) parts.add(activity.getString(R.string.conn_badge_sms_only))
            val color = if (cOk == false || sOk == false) warnColor else primaryColor
            return parts.joinToString(" · ") to color
        }
        return activity.getString(R.string.conn_badge_backup) to primaryColor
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
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val d = activity.resources.displayMetrics.density
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
            }

            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (56 * d).toInt()
                setPadding((4 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            }

            val ivDrag = ImageView(activity).apply {
                setImageResource(R.drawable.ic_drag_handle)
                imageTintList = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding((8 * d).toInt(), (10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt())
                layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (44 * d).toInt())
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
            }
            textCol.addView(tvTitle)
            textCol.addView(tvStatus)

            val swEnabled = MaterialSwitch(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (4 * d).toInt() }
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
                    bindHeader(holder, row)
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

        private fun bindExpandedState(holder: VH, row: ChannelRow, animateChevron: Boolean) {
            val isExpanded = expandedType == row.type
            if (animateChevron) {
                MotionTokens.animateChevron(holder.ivChevron, isExpanded)
            } else {
                holder.ivChevron.animate().cancel()
                holder.ivChevron.rotation = if (isExpanded) 180f else 0f
            }
            if (isExpanded) {
                if (holder.bodyContainer.visibility != View.VISIBLE || holder.bodyContainer.childCount == 0) {
                    holder.bodyContainer.removeAllViews()
                    populateExpandedBody(holder.bodyContainer, row)
                    holder.bodyContainer.visibility = View.VISIBLE
                }
            } else {
                holder.bodyContainer.visibility = View.GONE
                holder.bodyContainer.removeAllViews()
            }
        }

        private fun bindHeader(holder: VH, row: ChannelRow) {
            val d = activity.resources.displayMetrics.density
            val isActive = row.configured && row.type == prefs.connectionMode
            val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
            val outlineColor = ContextCompat.getColor(activity, if (isActive) R.color.primary else R.color.outline)
            holder.card.background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = 16 * d
                setStroke(
                    if (isActive) (1.5f * d).toInt().coerceAtLeast(2) else (1 * d).toInt().coerceAtLeast(1),
                    outlineColor
                )
            }
            holder.tvTitle.text = TransportProfile.shortTitle(row.type)
            val (statusText, statusColor) = formatChannelStatus(row)
            holder.tvStatus.text = statusText
            holder.tvStatus.setTextColor(statusColor)
            holder.ivDrag.alpha = if (row.configured) 0.9f else 0.25f

            holder.swEnabled.setOnCheckedChangeListener(null)
            if (row.configured && row.profile != null) {
                holder.swEnabled.visibility = View.VISIBLE
                holder.swEnabled.isChecked = row.profile.enabled
                holder.swEnabled.jumpDrawablesToCurrentState()
                val enabledCount = rows.count { it.configured && it.profile?.enabled == true }
                holder.swEnabled.isEnabled = !row.profile.enabled || enabledCount > 1
                holder.swEnabled.setOnCheckedChangeListener { _, checked ->
                    toggleChannelEnabled(row.type, checked)
                }
            } else {
                holder.swEnabled.visibility = View.GONE
            }
        }

        private fun populateExpandedBody(container: LinearLayout, row: ChannelRow) {
            val d = activity.resources.displayMetrics.density
            val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
            val outlineColor = ContextCompat.getColor(activity, R.color.outline)
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
            val warnColor = ContextCompat.getColor(activity, R.color.sim2)
            val successColor = ContextCompat.getColor(activity, R.color.success)

            container.addView(View(activity).apply {
                setBackgroundColor(outlineColor)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (1 * d).toInt().coerceAtLeast(1)
                ).apply { bottomMargin = (10 * d).toInt() }
            })

            fun makeInput(hintText: String, initial: String, password: Boolean = false): EditText = EditText(activity).apply {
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
                setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                background = GradientDrawable().apply {
                    setColor(surfaceHigh)
                    cornerRadius = 12 * d
                    setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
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

            val isServerOnline = ClientService.phoneOnline
            when (row.type) {
                "p2p" -> {
                    val etAddr = makeInput("100.x.y.z:8765", prefs.redmiAddr)
                    val etTok = makeInput(activity.getString(R.string.hint_client_token), prefs.token, password = true)
                    container.addView(etAddr)
                    container.addView(etTok)
                    container.addView(makeTonalBtn(activity.getString(R.string.btn_connect_channel)) {
                        connectOrSaveChannel("p2p", etAddr.text.toString(), etTok.text.toString())
                    })
                    if (isServerOnline) {
                        container.addView(makeOutlinedBtn(activity.getString(R.string.btn_push_to_server)) {
                            provisionChannelOnServer("p2p", addr = etAddr.text.toString())
                        })
                    }
                }
                "mqtt" -> {
                    val turnConfigured = !ClientLogic.isToneRelayCallBlocked("mqtt", prefs.turnUrl)
                    container.addView(TextView(activity).apply {
                        text = activity.getString(
                            if (turnConfigured) R.string.tone_relay_turn_ready_note else R.string.tone_relay_sms_only_note
                        )
                        textSize = 12f
                        setTextColor(if (turnConfigured) successColor else warnColor)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (8 * d).toInt() }
                    })
                    val etTok = makeInput(activity.getString(R.string.hint_client_token), prefs.mqttToken, password = true)
                    container.addView(etTok)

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
                    val etBroker = makeInput(activity.getString(R.string.hint_mqtt_broker), prefs.mqttBrokerUrl)
                    val etTurnUrl = makeInput(activity.getString(R.string.hint_turn_url), prefs.turnUrl)
                    val etTurnUser = makeInput(activity.getString(R.string.hint_turn_user), prefs.turnUser)
                    val etTurnPass = makeInput(activity.getString(R.string.hint_turn_pass), prefs.turnPass, password = true)
                    advBox.addView(etBroker)
                    advBox.addView(TextView(activity).apply {
                        text = activity.getString(R.string.hint_mqtt_public_warn)
                        textSize = 11f
                        setTextColor(onSurfaceMuted)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (8 * d).toInt() }
                    })
                    advBox.addView(etTurnUrl)
                    advBox.addView(etTurnUser)
                    advBox.addView(etTurnPass)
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

                    container.addView(makeTonalBtn(activity.getString(R.string.btn_connect_channel)) {
                        connectOrSaveChannel(
                            type = "mqtt",
                            addr = "",
                            tokenOrKey = etTok.text.toString(),
                            broker = etBroker.text.toString(),
                            turnUrl = etTurnUrl.text.toString(),
                            turnUser = etTurnUser.text.toString(),
                            turnPass = etTurnPass.text.toString()
                        )
                    })
                    if (isServerOnline) {
                        container.addView(makeOutlinedBtn(activity.getString(R.string.btn_push_to_server)) {
                            provisionChannelOnServer(
                                type = "mqtt",
                                broker = etBroker.text.toString(),
                                turnUrl = etTurnUrl.text.toString(),
                                turnUser = etTurnUser.text.toString(),
                                turnPass = etTurnPass.text.toString()
                            )
                        })
                    }
                }
                "cf" -> {
                    val etUrl = makeInput("https://tone-cf-relay....workers.dev", prefs.cfWorkerUrl)
                    val etPhoneTok = makeInput(
                        activity.getString(R.string.provision_phone_token_hint),
                        pendingPhoneTokens["cf"].orEmpty(),
                        password = true
                    )

                    // Step 1: Generate & copy PHONE_TOKEN right on the card
                    container.addView(makeOutlinedBtn(activity.getString(R.string.cf_step1_gen)) {
                        val bytes = ByteArray(32)
                        SecureRandom().nextBytes(bytes)
                        val generated = bytes.joinToString("") { "%02x".format(it) }
                        pendingPhoneTokens["cf"] = generated
                        etPhoneTok.setText(generated)
                        etPhoneTok.setSelection(generated.length)
                        SharedHelpers.copySensitiveToClipboard(activity, "PHONE_TOKEN", generated)
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.provision_toast_token_copied, "Cloudflare"),
                            Toast.LENGTH_LONG
                        ).show()
                    })

                    // Step 2: Open Deploy to Cloudflare + ? Guide
                    val step2Row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = (6 * d).toInt(); bottomMargin = (8 * d).toInt() }
                    }
                    step2Row.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = activity.getString(R.string.cf_step2_deploy)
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
                                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TransportProfile.CF_DEPLOY_URL)))
                            }.onFailure {
                                Toast.makeText(activity, TransportProfile.CF_DEPLOY_URL, Toast.LENGTH_LONG).show()
                            }
                        }
                    })
                    step2Row.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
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
                    container.addView(step2Row)

                    // Step 3: URL + PHONE_TOKEN + Verify/Connect
                    container.addView(TextView(activity).apply {
                        text = activity.getString(R.string.cf_step3_label)
                        textSize = 12f
                        setTextColor(onSurfaceMuted)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (6 * d).toInt() }
                    })
                    container.addView(etUrl)
                    container.addView(etPhoneTok)

                    if (row.configured) {
                        container.addView(makeTonalBtn(activity.getString(R.string.btn_connect_channel)) {
                            connectOrSaveChannel("cf", etUrl.text.toString(), prefs.cfE2eKey)
                        })
                        if (isServerOnline) {
                            container.addView(makeOutlinedBtn(activity.getString(R.string.btn_push_to_server)) {
                                pendingPhoneTokens["cf"] = etPhoneTok.text.toString().trim()
                                provisionChannelOnServer(
                                    type = "cf",
                                    addr = etUrl.text.toString(),
                                    phoneToken = etPhoneTok.text.toString(),
                                    shakeAddr = etUrl,
                                    shakeToken = etPhoneTok
                                )
                            })
                        }
                    } else if (isServerOnline) {
                        container.addView(makeTonalBtn(activity.getString(R.string.btn_push_to_server)) {
                            pendingPhoneTokens["cf"] = etPhoneTok.text.toString().trim()
                            provisionChannelOnServer(
                                type = "cf",
                                addr = etUrl.text.toString(),
                                phoneToken = etPhoneTok.text.toString(),
                                shakeAddr = etUrl,
                                shakeToken = etPhoneTok
                            )
                        })
                    } else {
                        container.addView(TextView(activity).apply {
                            text = activity.getString(R.string.conn_offline_provision_hint)
                            textSize = 11.5f
                            setTextColor(onSurfaceMuted)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = (2 * d).toInt() }
                        })
                    }
                }
                "vps" -> {
                    val etUrl = makeInput("https://your-vps.example", prefs.vpsUrl)
                    val etPhoneTok = makeInput(
                        activity.getString(R.string.provision_phone_token_hint),
                        pendingPhoneTokens["vps"].orEmpty(),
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
                    container.addView(etUrl)
                    container.addView(etPhoneTok)

                    if (row.configured) {
                        container.addView(makeTonalBtn(activity.getString(R.string.btn_connect_channel)) {
                            connectOrSaveChannel("vps", etUrl.text.toString(), prefs.vpsE2eKey)
                        })
                        if (isServerOnline) {
                            container.addView(makeOutlinedBtn(activity.getString(R.string.btn_push_to_server)) {
                                pendingPhoneTokens["vps"] = etPhoneTok.text.toString().trim()
                                provisionChannelOnServer(
                                    type = "vps",
                                    addr = etUrl.text.toString(),
                                    phoneToken = etPhoneTok.text.toString(),
                                    shakeAddr = etUrl,
                                    shakeToken = etPhoneTok
                                )
                            })
                        }
                    } else if (isServerOnline) {
                        container.addView(makeTonalBtn(activity.getString(R.string.btn_push_to_server)) {
                            pendingPhoneTokens["vps"] = etPhoneTok.text.toString().trim()
                            provisionChannelOnServer(
                                type = "vps",
                                addr = etUrl.text.toString(),
                                phoneToken = etPhoneTok.text.toString(),
                                shakeAddr = etUrl,
                                shakeToken = etPhoneTok
                            )
                        })
                    } else {
                        container.addView(TextView(activity).apply {
                            text = activity.getString(R.string.conn_offline_provision_hint)
                            textSize = 11.5f
                            setTextColor(onSurfaceMuted)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = (2 * d).toInt() }
                        })
                    }
                }
            }
        }
    }

    companion object {
        private const val PAYLOAD_HEADER = "header"
        private const val PAYLOAD_EXPAND = "expand"
    }
}
