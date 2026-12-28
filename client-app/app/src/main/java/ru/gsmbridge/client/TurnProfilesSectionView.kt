package ru.gsmbridge.client

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.method.DigitsKeyListener
import android.util.TypedValue
import kotlin.math.roundToLong
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.ResolvedTurnProfile
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TurnProbe
import ru.gsmbridge.shared.TurnProbeResult
import ru.gsmbridge.shared.TurnProfile
import ru.gsmbridge.shared.TurnRole
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap

/**
 * Reusable TURN Profiles manager embedded inside both Cloudflare and Tone Relay channel cards.
 * Shares custom TURN profiles and built-in Cloudflare Realtime TURN across both channels,
 * while giving each channel independent enable/disable switches and drag-to-reorder priority.
 */
internal class TurnProfilesSectionHelper(
    private val activity: AppCompatActivity,
    private val prefs: ClientPrefs,
    private val onChanged: () -> Unit,
    private val onShowDialog: (Dialog) -> Unit,
    private val transitionRootProvider: () -> ViewGroup?
) {
    private val expandedByChannel = HashMap<String, String?>()
    private val activeSections = Collections.newSetFromMap(WeakHashMap<TurnProfilesSectionView, Boolean>())
    private var cfQuotaResult: CloudflareQuotaClient.QuotaResult? = null
    private var cfQuotaTokenHash: Int = 0
    private var cfQuotaLoading: Boolean = false

    fun buildSection(
        channelType: String,
        cfBuiltInAvailableProvider: () -> Boolean
    ): TurnProfilesSectionView = TurnProfilesSectionView(channelType, cfBuiltInAvailableProvider).also {
        activeSections.add(it)
    }

    fun refreshAllActiveSections() {
        for (sec in activeSections.toList()) {
            sec.refreshInPlace()
        }
    }

    private fun isNightMode(): Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun applySelectableRipple(view: View) {
        val tv = TypedValue()
        if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
            view.setBackgroundResource(tv.resourceId)
        }
    }

    private fun probeTurnProfileAsync(channelType: String, profile: TurnProfile) {
        if (profile.isBuiltInCf) {
            ClientService.instance?.refreshCfBuiltInTurnAsync { _, _, _ ->
                ClientService.instance?.evaluateAutoTurnPriority(channelType)
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        refreshAllActiveSections()
                        onChanged()
                    }
                }
            }
            return
        }
        Thread({
            val res = TurnProbe.probe(profile.url, profile.user, profile.pass)
            ClientService.turnProbes[profile.id] = res
            ClientService.instance?.evaluateAutoTurnPriority(channelType)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    refreshAllActiveSections()
                    onChanged()
                }
            }
        }, "turn-probe-toggle").start()
    }

    private fun currentCfQuotaState(): Pair<CloudflareQuotaClient.QuotaResult?, Boolean> {
        val token = prefs.cfApiToken
        if (token.isBlank()) {
            cfQuotaTokenHash = 0
            cfQuotaLoading = false
            cfQuotaResult = CloudflareQuotaClient.QuotaResult.MissingToken
            return cfQuotaResult to false
        }
        val hash = token.hashCode()
        if (hash != cfQuotaTokenHash) {
            cfQuotaTokenHash = hash
            cfQuotaResult = null
        }
        CloudflareQuotaClient.getCachedResult()?.let { cached ->
            cfQuotaResult = cached
            return cached to false
        }
        return cfQuotaResult to cfQuotaLoading
    }

    private fun fetchCfQuotaAsync(forceRefresh: Boolean = false) {
        val token = prefs.cfApiToken
        if (token.isBlank()) {
            cfQuotaTokenHash = 0
            cfQuotaLoading = false
            cfQuotaResult = CloudflareQuotaClient.QuotaResult.MissingToken
            refreshAllActiveSections()
            return
        }
        val tokenHash = token.hashCode()
        cfQuotaTokenHash = tokenHash
        if (!forceRefresh) {
            CloudflareQuotaClient.getCachedResult()?.let { cached ->
                cfQuotaResult = cached
                cfQuotaLoading = false
                refreshAllActiveSections()
                return
            }
        }
        if (cfQuotaLoading) return
        cfQuotaLoading = true
        val cachedAcctId = prefs.cfAccountId
        Thread({
            val res = CloudflareQuotaClient.fetchMonthlyQuota(
                apiToken = token,
                cachedAccountId = cachedAcctId,
                forceRefresh = forceRefresh,
                onAccountIdResolved = { acctId ->
                    if (acctId.isNotBlank()) prefs.cfAccountId = acctId
                }
            )
            activity.runOnUiThread {
                cfQuotaLoading = false
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (prefs.cfApiToken.hashCode() == tokenHash) {
                    cfQuotaResult = res
                }
                refreshAllActiveSections()
            }
        }, "cf-quota-fetch").start()
    }

    private fun formatGb(gb: Double): String {
        if (gb <= 0.0) return "0"
        val raw = if (gb < 1.0) String.format(Locale.US, "%.2f", gb) else String.format(Locale.US, "%.1f", gb)
        return raw.trimEnd('0').trimEnd('.')
    }

    private fun quotaBarColor(fraction: Double): Int = when {
        fraction > 0.95 -> ContextCompat.getColor(activity, R.color.danger)
        fraction >= 0.80 -> 0xFFF59E0B.toInt()
        else -> ContextCompat.getColor(activity, R.color.primary)
    }

    private fun addQuotaBarViews(box: LinearLayout, title: String, usedBytes: Long, limitBytes: Long) {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val safeUsed = usedBytes.coerceAtLeast(0L)
        val safeLimit = limitBytes.coerceAtLeast(1L)
        val fraction = safeUsed.toDouble() / safeLimit.toDouble()
        val barColor = quotaBarColor(fraction)

        box.addView(TextView(activity).apply {
            text = title
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (4 * d).toInt() }
        })

        val fillWeight = when {
            safeUsed <= 0L -> 0f
            else -> (fraction.toFloat() * 1000f).coerceIn(18f, 1000f)
        }
        val track = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1000f
            background = GradientDrawable().apply {
                setColor(ColorUtils.setAlphaComponent(outlineColor, 95))
                cornerRadius = 3 * d
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (6 * d).toInt()
            ).apply { bottomMargin = (4 * d).toInt() }
        }
        if (fillWeight > 0f) {
            track.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    setColor(barColor)
                    cornerRadius = 3 * d
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, fillWeight)
            })
        }
        if (fillWeight < 1000f) {
            track.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1000f - fillWeight)
            })
        }
        box.addView(track)

        val usedGb = formatGb(safeUsed / CloudflareQuotaClient.BYTES_PER_GB_DECIMAL)
        val limitGb = formatGb(safeLimit / CloudflareQuotaClient.BYTES_PER_GB_DECIMAL)
        val usageText = if (safeUsed >= safeLimit) {
            activity.getString(R.string.turn_quota_over_fmt, usedGb, limitGb)
        } else {
            val leftGb = formatGb((safeLimit - safeUsed) / CloudflareQuotaClient.BYTES_PER_GB_DECIMAL)
            activity.getString(R.string.turn_quota_used_fmt, usedGb, limitGb, leftGb)
        }
        val usageColor = when {
            fraction > 0.95 -> ContextCompat.getColor(activity, R.color.danger_text)
            fraction >= 0.80 -> ContextCompat.getColor(activity, R.color.sim2)
            else -> onSurfaceMuted
        }
        box.addView(TextView(activity).apply {
            text = usageText
            textSize = 11.5f
            setTextColor(usageColor)
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })
    }

    private fun renderCfQuotaBox(box: LinearLayout): Boolean {
        val (result, loading) = currentCfQuotaState()
        val sig = Triple(result, loading, prefs.cfApiToken.isBlank())
        if (box.tag == sig && box.childCount > 0) return false
        box.tag = sig
        box.removeAllViews()

        val d = activity.resources.displayMetrics.density
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        box.background = GradientDrawable().apply {
            setColor(surfaceColor)
            cornerRadius = 10 * d
            setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(outlineColor, 160))
        }
        box.setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())

        when (result) {
            is CloudflareQuotaClient.QuotaResult.Ok -> {
                addQuotaBarViews(
                    box = box,
                    title = activity.getString(R.string.turn_quota_cf_title),
                    usedBytes = result.usedBytes,
                    limitBytes = result.limitBytes
                )
            }
            is CloudflareQuotaClient.QuotaResult.MissingPermission -> {
                box.addView(TextView(activity).apply {
                    text = activity.getString(R.string.turn_quota_cf_no_perm)
                    textSize = 11.5f
                    setTextColor(onSurfaceMuted)
                })
            }
            is CloudflareQuotaClient.QuotaResult.MissingToken -> {
                box.addView(TextView(activity).apply {
                    text = activity.getString(R.string.turn_quota_cf_no_token)
                    textSize = 11.5f
                    setTextColor(onSurfaceMuted)
                })
            }
            is CloudflareQuotaClient.QuotaResult.Error -> {
                box.addView(TextView(activity).apply {
                    text = activity.getString(R.string.turn_quota_cf_err, result.detail)
                    textSize = 11.5f
                    setTextColor(onSurfaceMuted)
                })
            }
            null -> {
                box.addView(TextView(activity).apply {
                    text = activity.getString(R.string.turn_quota_cf_loading)
                    textSize = 11.5f
                    setTextColor(onSurfaceMuted)
                })
                if (!loading) fetchCfQuotaAsync(forceRefresh = false)
            }
        }
        return true
    }

    private fun renderCustomQuotaBox(box: LinearLayout, profile: TurnProfile): Boolean {
        if (profile.monthlyLimitGb <= 0.0) {
            val wasVisible = box.visibility != View.GONE
            box.visibility = View.GONE
            box.tag = null
            box.removeAllViews()
            return wasVisible
        }
        val effectiveResetDay = TurnProfile.effectiveResetDay(profile.resetDayOfMonth, TurnProfile.todayDayOfMonth())
        val usedBytes = prefs.getTurnCycleBytes(profile.id, effectiveResetDay)
        val limitBytes = (profile.monthlyLimitGb * 1_000_000_000.0).roundToLong().coerceAtLeast(1L)
        val sig = Triple(profile.monthlyLimitGb, effectiveResetDay, usedBytes)
        box.visibility = View.VISIBLE
        if (box.tag == sig && box.childCount > 0) return false
        box.tag = sig
        box.removeAllViews()

        val d = activity.resources.displayMetrics.density
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        box.background = GradientDrawable().apply {
            setColor(surfaceColor)
            cornerRadius = 10 * d
            setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(outlineColor, 160))
        }
        box.setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())

        addQuotaBarViews(
            box = box,
            title = activity.getString(R.string.turn_quota_custom_title),
            usedBytes = usedBytes,
            limitBytes = limitBytes
        )

        val locale = activity.resources.configuration.locales[0] ?: Locale.getDefault()
        val nextResetMs = TurnProfile.nextResetDateMs(System.currentTimeMillis(), effectiveResetDay)
        val resetDateStr = SimpleDateFormat("d MMM", locale).format(Date(nextResetMs)).trimEnd('.')

        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }
        footerRow.addView(TextView(activity).apply {
            text = activity.getString(R.string.turn_quota_resets_fmt, resetDateStr)
            textSize = 11f
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        })
        footerRow.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.turn_quota_reset_btn)
            isAllCaps = false
            textSize = 11.5f
            setTextColor(onSurfaceMuted)
            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
            cornerRadius = (14 * d).toInt()
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            minHeight = (30 * d).toInt()
            minimumHeight = minHeight
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                prefs.resetTurnCycleBytes(profile.id, effectiveResetDay)
                Toast.makeText(activity, activity.getString(R.string.turn_quota_reset_toast), Toast.LENGTH_SHORT).show()
                refreshAllActiveSections()
            }
        })
        box.addView(footerRow)
        return true
    }

    internal inner class TurnProfilesSectionView(
        private val channelType: String,
        private val cfBuiltInAvailableProvider: () -> Boolean
    ) : LinearLayout(activity) {

        private val swAutoTurn: MaterialSwitch
        private val tvHint: TextView
        private val tvEmpty: TextView
        private val rv: NonClippingRecyclerView
        private val adapter: TurnListAdapter
        private var dragHelper: ItemTouchHelper? = null
        private var isDragging = false

        private val autoSwitchListener = CompoundButton.OnCheckedChangeListener { _, checked ->
            val profiles = prefs.getTransportProfiles()
            val updated = profiles.map { p ->
                if (p.type == channelType) p.copy(autoTurnPriority = checked) else p
            }
            prefs.saveTransportProfiles(updated)
            ClientService.instance?.markPendingProfileSync()
            tvHint.text = activity.getString(
                if (checked) R.string.turn_profiles_hint_auto else R.string.turn_profiles_hint
            )
            Toast.makeText(
                activity,
                activity.getString(
                    if (checked) R.string.toast_turn_auto_priority_on else R.string.toast_turn_auto_priority_off
                ),
                Toast.LENGTH_SHORT
            ).show()
            if (checked) {
                ClientService.instance?.evaluateAutoTurnPriority(channelType)
                refreshInPlace()
                val currentResolved = resolveProfiles()
                if (ClientService.turnProbes.isEmpty() ||
                    currentResolved.any { it.enabled && ClientService.turnProbes[it.profile.id] == null }
                ) {
                    ClientService.instance?.probeTurnProfilesAsync()
                }
            }
        }

        private fun isAutoTurnPriorityEnabled(): Boolean =
            prefs.getTransportProfiles().firstOrNull { it.type == channelType }?.autoTurnPriority ?: true

        init {
            val d = activity.resources.displayMetrics.density
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
            val outlineColor = ContextCompat.getColor(activity, R.color.outline)

            orientation = VERTICAL
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt(); bottomMargin = (6 * d).toInt() }

            val initialResolved = resolveProfiles()
            val initialAuto = isAutoTurnPriorityEnabled()

            val headerBar = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            }
            headerBar.addView(TextView(activity).apply {
                text = activity.getString(R.string.turn_profiles_title_short)
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * d).toInt()
                }
            })
            headerBar.addView(TextView(activity).apply {
                text = activity.getString(R.string.turn_auto_priority_label)
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(onSurfaceMuted)
                layoutParams = LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * d).toInt() }
            })
            swAutoTurn = MaterialSwitch(activity).apply {
                minHeight = (48 * d).toInt()
                minimumHeight = minHeight
                isChecked = initialAuto
                jumpDrawablesToCurrentState()
                layoutParams = LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT
                )
                setOnCheckedChangeListener(autoSwitchListener)
            }
            headerBar.addView(swAutoTurn)
            addView(headerBar)

            tvHint = TextView(activity).apply {
                text = activity.getString(
                    if (initialAuto) R.string.turn_profiles_hint_auto else R.string.turn_profiles_hint
                )
                textSize = 12f
                setLineSpacing(0f, 1.18f)
                setTextColor(onSurfaceMuted)
                visibility = if (initialResolved.size >= 2) View.VISIBLE else View.GONE
                layoutParams = LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            }
            addView(tvHint)

            tvEmpty = TextView(activity).apply {
                text = activity.getString(R.string.turn_profiles_empty)
                textSize = 11.5f
                setTextColor(onSurfaceMuted)
                visibility = if (initialResolved.isEmpty()) View.VISIBLE else View.GONE
                layoutParams = LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            }
            addView(tvEmpty)

            rv = NonClippingRecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity)
                isNestedScrollingEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                itemAnimator = null
                visibility = if (initialResolved.isEmpty()) View.GONE else View.VISIBLE
                layoutParams = LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT
                )
            }
            adapter = TurnListAdapter(
                channelType = channelType,
                initialRows = initialResolved,
                onStartDrag = { vh -> dragHelper?.startDrag(vh) },
                onToggle = { item, enabled -> persistChannelToggle(channelType, item, enabled) },
                onRequestLayout = { rv.requestLayout() }
            )
            val cb = object : ItemTouchHelper.Callback() {
                private var preDragOrder: List<String>? = null

                override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int =
                    if (adapter.itemCount >= 2) makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) else 0

                override fun isLongPressDragEnabled(): Boolean = false
                override fun isItemViewSwipeEnabled(): Boolean = false

                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder
                ): Boolean {
                    val from = viewHolder.adapterPosition
                    val to = target.adapterPosition
                    if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) return false
                    adapter.moveItem(from, to)
                    return true
                }

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

                override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                    super.onSelectedChanged(viewHolder, actionState)
                    if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                        isDragging = true
                        preDragOrder = adapter.currentOrderIds()
                        rv.parent?.requestDisallowInterceptTouchEvent(true)
                        (viewHolder as? TurnListAdapter.VH)?.setDragging(true)
                    }
                }

                override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                    super.clearView(recyclerView, viewHolder)
                    rv.parent?.requestDisallowInterceptTouchEvent(false)
                    (viewHolder as? TurnListAdapter.VH)?.setDragging(false)
                    isDragging = false
                    val before = preDragOrder
                    preDragOrder = null
                    val currentOrder = adapter.currentOrderIds()
                    if (before != null && currentOrder != before) {
                        val wasAuto = isAutoTurnPriorityEnabled()
                        persistChannelOrder(channelType, currentOrder, disableAutoPriority = wasAuto)
                        if (wasAuto) {
                            swAutoTurn.setOnCheckedChangeListener(null)
                            swAutoTurn.isChecked = false
                            swAutoTurn.jumpDrawablesToCurrentState()
                            swAutoTurn.setOnCheckedChangeListener(autoSwitchListener)
                            tvHint.text = activity.getString(R.string.turn_profiles_hint)
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.toast_turn_auto_priority_manual_off),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            dragHelper = ItemTouchHelper(cb).also { it.attachToRecyclerView(rv) }
            rv.adapter = adapter
            addView(rv)

            val btnAdd = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = activity.getString(R.string.turn_profile_add_btn)
                isAllCaps = false
                textSize = 13f
                setTextColor(onSurface)
                icon = ContextCompat.getDrawable(activity, R.drawable.ic_add)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconPadding = (6 * d).toInt()
                iconSize = (18 * d).toInt()
                iconTint = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
                strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                cornerRadius = (22 * d).toInt()
                insetTop = 0
                insetBottom = 0
                layoutParams = LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    (44 * d).toInt()
                ).apply { topMargin = (6 * d).toInt() }
                MotionTokens.attachPressSquash(this, 0.97f)
                setOnClickListener { showAddTurnDialog() }
            }
            addView(btnAdd)

            // Subtle divider separating TURN block from action buttons below
            addView(View(activity).apply {
                setBackgroundColor(outlineColor)
                alpha = 0.45f
                layoutParams = LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    (1 * d).toInt().coerceAtLeast(1)
                ).apply { topMargin = (8 * d).toInt(); bottomMargin = (4 * d).toInt() }
            })
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            activeSections.add(this)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            activeSections.remove(this)
        }

        private fun resolveProfiles(): List<ResolvedTurnProfile> {
            val chProf = prefs.getTransportProfiles().firstOrNull { it.type == channelType }
            val builtInTitle = activity.getString(R.string.turn_profile_builtin_name)
            return TurnProfile.resolveForChannel(
                customLibrary = prefs.getTurnProfiles(),
                channelProfile = chProf,
                cfBuiltInAvailable = cfBuiltInAvailableProvider(),
                builtInName = builtInTitle
            )
        }

        /** Updates TURN rows, roles, pings, and quota widgets in-place without tearing down focused inputs. */
        fun refreshInPlace() {
            if (isDragging) return
            val autoEnabled = isAutoTurnPriorityEnabled()
            swAutoTurn.setOnCheckedChangeListener(null)
            if (swAutoTurn.isChecked != autoEnabled) {
                swAutoTurn.isChecked = autoEnabled
                swAutoTurn.jumpDrawablesToCurrentState()
            }
            swAutoTurn.setOnCheckedChangeListener(autoSwitchListener)
            val resolved = resolveProfiles()
            tvHint.text = activity.getString(
                if (autoEnabled) R.string.turn_profiles_hint_auto else R.string.turn_profiles_hint
            )
            tvHint.visibility = if (resolved.size >= 2) View.VISIBLE else View.GONE
            tvEmpty.visibility = if (resolved.isEmpty()) View.VISIBLE else View.GONE
            rv.visibility = if (resolved.isEmpty()) View.GONE else View.VISIBLE
            val structureChanged = adapter.updateRows(resolved)
            if (structureChanged) {
                rv.requestLayout()
            }
        }
    }

    private fun persistChannelOrder(
        channelType: String,
        newOrderIds: List<String>,
        disableAutoPriority: Boolean = false
    ) {
        val profiles = prefs.getTransportProfiles()
        val updated = profiles.map { p ->
            if (p.type == channelType) {
                p.copy(
                    turnOrder = newOrderIds,
                    autoTurnPriority = if (disableAutoPriority) false else p.autoTurnPriority
                )
            } else p
        }
        prefs.saveTransportProfiles(updated)
        ClientService.instance?.pushTurnProfilesToServer(prefs.getTurnProfiles(), updated)
        refreshAllActiveSections()
        onChanged()
    }

    private fun persistChannelToggle(channelType: String, item: ResolvedTurnProfile, enabled: Boolean) {
        val profiles = prefs.getTransportProfiles()
        val updated = profiles.map { p ->
            if (p.type == channelType) {
                p.copy(disabledTurnIds = TurnProfile.toggleDisabled(p.disabledTurnIds, item.profile.id, enabled))
            } else p
        }
        prefs.saveTransportProfiles(updated)
        ClientService.instance?.pushTurnProfilesToServer(prefs.getTurnProfiles(), updated)
        val title = item.profile.displayTitle(activity.getString(R.string.turn_profile_builtin_name))
        Toast.makeText(
            activity,
            activity.getString(
                if (enabled) R.string.turn_profile_toast_toggled_on else R.string.turn_profile_toast_toggled_off,
                title
            ),
            Toast.LENGTH_SHORT
        ).show()
        refreshAllActiveSections()
        onChanged()
        if (enabled) {
            probeTurnProfileAsync(channelType, item.profile)
        }
    }

    private fun showAddTurnDialog() {
        val d = activity.resources.displayMetrics.density
        val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val primaryColor = ContextCompat.getColor(activity, R.color.primary)
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)
        val dangerColor = ContextCompat.getColor(activity, R.color.danger)

        val sheet = BottomSheetDialog(activity)
        val sheetRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadii = floatArrayOf(24 * d, 24 * d, 24 * d, 24 * d, 0f, 0f, 0f, 0f)
            }
            setPadding((20 * d).toInt(), (10 * d).toInt(), (20 * d).toInt(), (20 * d).toInt())
        }

        // Grabber pill
        sheetRoot.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(outlineColor)
                cornerRadius = 2 * d
            }
            alpha = 0.7f
            layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (4 * d).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (14 * d).toInt()
            }
        })

        sheetRoot.addView(TextView(activity).apply {
            text = activity.getString(R.string.turn_profile_add_title)
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        })

        fun makeOutlinedTil(
            label: String,
            placeholder: String? = null,
            helper: String? = null,
            password: Boolean = false,
            imeAction: Int = EditorInfo.IME_ACTION_NEXT,
            uriType: Boolean = false,
            numeric: Boolean = false,
            decimal: Boolean = false,
            maxLength: Int = 0,
            initialText: String = ""
        ): Pair<TextInputLayout, TextInputEditText> {
            val til = TextInputLayout(activity).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                setBoxCornerRadii(14 * d, 14 * d, 14 * d, 14 * d)
                boxStrokeColor = primaryColor
                hint = label
                if (placeholder != null) placeholderText = placeholder
                if (helper != null) {
                    isHelperTextEnabled = true
                    helperText = helper
                }
                if (password) {
                    endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                    setEndIconTintList(ContextCompat.getColorStateList(activity, R.color.on_surface_muted))
                }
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
                inputType = when {
                    decimal -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    numeric -> InputType.TYPE_CLASS_NUMBER
                    password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    uriType -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                if (decimal) {
                    keyListener = DigitsKeyListener.getInstance("0123456789.,")
                    setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
                }
                if (maxLength > 0) filters = arrayOf(InputFilter.LengthFilter(maxLength))
                if (initialText.isNotEmpty()) setText(initialText)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            til.addView(et)
            return til to et
        }

        val (tilName, etName) = makeOutlinedTil(
            label = activity.getString(R.string.turn_field_name),
            placeholder = activity.getString(R.string.turn_field_name_placeholder)
        )
        val (tilUrl, etUrl) = makeOutlinedTil(
            label = activity.getString(R.string.turn_field_url),
            helper = activity.getString(R.string.turn_field_url_helper),
            uriType = true
        )
        val (tilUser, etUser) = makeOutlinedTil(
            label = activity.getString(R.string.turn_field_user)
        )
        val (tilPass, etPass) = makeOutlinedTil(
            label = activity.getString(R.string.turn_field_pass),
            password = true,
            imeAction = EditorInfo.IME_ACTION_NEXT
        )
        val (tilLimitGb, etLimitGb) = makeOutlinedTil(
            label = activity.getString(R.string.turn_field_limit_gb),
            placeholder = activity.getString(R.string.turn_field_limit_placeholder),
            decimal = true,
            maxLength = 8,
            imeAction = EditorInfo.IME_ACTION_NEXT
        )
        val (tilResetDay, etResetDay) = makeOutlinedTil(
            label = activity.getString(R.string.turn_field_reset_day),
            numeric = true,
            maxLength = 2,
            initialText = TurnProfile.todayDayOfMonth().toString(),
            imeAction = EditorInfo.IME_ACTION_DONE
        )
        val quotaFieldsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * d).toInt() }
        }
        tilLimitGb.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = (8 * d).toInt()
        }
        tilResetDay.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        quotaFieldsRow.addView(tilLimitGb)
        quotaFieldsRow.addView(tilResetDay)

        val tvErr = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(dangerColor)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * d).toInt() }
        }

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }

        val btnCancel = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.btn_cancel)
            isAllCaps = false
            textSize = 14f
            setTextColor(onSurfaceMuted)
            strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (48 * d).toInt()
            ).apply { marginEnd = (10 * d).toInt() }
            setOnClickListener { sheet.dismiss() }
        }

        lateinit var btnSubmit: MaterialButton
        fun submitForm() {
            if (!btnSubmit.isEnabled) return
            tilUrl.error = null
            tilPass.error = null
            tilLimitGb.error = null
            tilResetDay.error = null
            tvErr.visibility = View.GONE

            val rawUrl = etUrl.text?.toString()?.trim().orEmpty()
            val cleanUrl = SharedHelpers.sanitizeTurnUrl(rawUrl)
            if (cleanUrl == null) {
                MotionTokens.shakeError(tilUrl)
                tilUrl.error = activity.getString(R.string.turn_profile_err_invalid_url)
                etUrl.requestFocus()
                return
            }
            val rawName = etName.text?.toString()?.trim().orEmpty()
            val rawUser = etUser.text?.toString()?.trim().orEmpty()
            val rawPass = etPass.text?.toString()?.trim().orEmpty()
            val rawLimit = etLimitGb.text?.toString()?.trim().orEmpty()
            val limitGb = TurnProfile.parseLimitGb(rawLimit)
            if (limitGb == null) {
                MotionTokens.shakeError(tilLimitGb)
                tilLimitGb.error = activity.getString(R.string.turn_err_limit_gb)
                etLimitGb.requestFocus()
                return
            }
            val parsedResetDay = etResetDay.text?.toString()?.trim().orEmpty().toIntOrNull()
            if (limitGb > 0.0 && (parsedResetDay == null || parsedResetDay !in 1..31)) {
                MotionTokens.shakeError(tilResetDay)
                tilResetDay.error = activity.getString(R.string.turn_err_reset_day)
                etResetDay.requestFocus()
                return
            }
            val resetDay = if (limitGb > 0.0) parsedResetDay!! else (parsedResetDay?.takeIf { it in 1..31 } ?: 0)

            btnSubmit.isEnabled = false
            btnSubmit.text = activity.getString(R.string.turn_profile_verifying)
            Thread({
                val probe = TurnProbe.probe(cleanUrl, rawUser, rawPass)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || !sheet.isShowing) return@runOnUiThread
                    btnSubmit.isEnabled = true
                    btnSubmit.text = activity.getString(R.string.turn_profile_verify_add)
                    if (!probe.ok) {
                        val errMsg = localizeProbeError(probe)
                        if (probe.detail.startsWith("auth_")) {
                            MotionTokens.shakeError(tilPass)
                            tilPass.error = errMsg
                        } else {
                            MotionTokens.shakeError(tilUrl)
                            tvErr.text = errMsg
                            tvErr.visibility = View.VISIBLE
                        }
                        return@runOnUiThread
                    }
                    val newProfile = TurnProfile(
                        id = "turn_${UUID.randomUUID().toString().take(8)}",
                        name = rawName.ifBlank { TurnProfile.hostSummary(cleanUrl) },
                        url = cleanUrl,
                        user = rawUser,
                        pass = rawPass,
                        isBuiltInCf = false,
                        monthlyLimitGb = limitGb,
                        resetDayOfMonth = resetDay
                    )
                    // Added to shared library -> automatically enabled at the bottom of BOTH Cloudflare and Tone Relay
                    val updatedLib = prefs.getTurnProfiles() + newProfile
                    prefs.saveTurnProfiles(updatedLib)
                    ClientService.turnProbes[newProfile.id] = probe
                    ClientService.instance?.pushTurnProfilesToServer(updatedLib)
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.turn_profile_toast_added, newProfile.displayTitle(), probe.rttMs),
                        Toast.LENGTH_LONG
                    ).show()
                    sheet.dismiss()
                    refreshAllActiveSections()
                    onChanged()
                }
            }, "turn-probe-add").start()
        }

        btnSubmit = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.turn_profile_verify_add)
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
            setOnClickListener { submitForm() }
        }

        etResetDay.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitForm()
                true
            } else false
        }

        btnRow.addView(btnCancel)
        btnRow.addView(btnSubmit)

        sheetRoot.addView(tilName)
        sheetRoot.addView(tilUrl)
        sheetRoot.addView(tilUser)
        sheetRoot.addView(tilPass)
        sheetRoot.addView(quotaFieldsRow)
        sheetRoot.addView(tvErr)
        sheetRoot.addView(btnRow)

        val scroll = NestedScrollView(activity).apply {
            isFillViewport = true
            addView(sheetRoot)
        }
        sheet.setContentView(scroll)
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        sheet.setOnShowListener {
            val bottomSheet = sheet.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
            sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            sheet.behavior.skipCollapsed = true
        }
        onShowDialog(sheet)
        sheet.show()
    }

    private fun localizeProbeError(res: TurnProbeResult): String = when {
        res.detail == "invalid_url" -> activity.getString(R.string.turn_profile_err_invalid_url)
        res.detail.startsWith("auth_") -> activity.getString(R.string.turn_profile_err_auth)
        res.detail == "timeout" -> activity.getString(R.string.turn_profile_err_timeout)
        res.detail.startsWith("dns") -> activity.getString(R.string.turn_profile_err_dns)
        else -> activity.getString(R.string.turn_profile_err_generic, res.detail)
    }

    private fun makeInputField(hintText: String, initialValue: String, password: Boolean = false): Pair<View, EditText> {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val bgSurface = ContextCompat.getColor(activity, R.color.bg)

        val et = EditText(activity).apply {
            hint = hintText
            setText(initialValue)
            textSize = 12.5f
            setTextColor(onSurface)
            setHintTextColor(onSurfaceMuted)
            isSingleLine = true
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            setPadding((10 * d).toInt(), (8 * d).toInt(), if (password) (42 * d).toInt() else (10 * d).toInt(), (8 * d).toInt())
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = 10 * d
                setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
            }
            layoutParams = if (password) {
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            } else {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = (6 * d).toInt()
                }
            }
        }
        if (!password) return et to et

        val wrap = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * d).toInt() }
        }
        var revealed = false
        val eye = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_visibility)
            setColorFilter(onSurfaceMuted)
            background = null
            contentDescription = activity.getString(R.string.cd_toggle_password)
            val sz = (40 * d).toInt()
            layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.END or Gravity.CENTER_VERTICAL)
            setOnClickListener {
                revealed = !revealed
                val sel = et.selectionEnd.coerceAtLeast(0)
                et.inputType = if (revealed) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                et.setSelection(sel.coerceAtMost(et.text.length))
                setImageResource(if (revealed) R.drawable.ic_visibility_off else R.drawable.ic_visibility)
            }
        }
        wrap.addView(et)
        wrap.addView(eye)
        return wrap to et
    }

    private fun makeLabeledNumericField(
        labelText: String,
        hintText: String,
        initialValue: String,
        maxLength: Int,
        decimal: Boolean = false
    ): Pair<LinearLayout, EditText> {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)
        val bgSurface = ContextCompat.getColor(activity, R.color.bg)

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(TextView(activity).apply {
            text = labelText
            textSize = 10.5f
            setTextColor(onSurfaceMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (2 * d).toInt() }
        })
        val et = EditText(activity).apply {
            hint = hintText
            setText(initialValue)
            textSize = 12.5f
            setTextColor(onSurface)
            setHintTextColor(onSurfaceMuted)
            isSingleLine = true
            inputType = if (decimal) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_NUMBER
            }
            if (decimal) {
                keyListener = DigitsKeyListener.getInstance("0123456789.,")
                setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
            }
            filters = arrayOf(InputFilter.LengthFilter(maxLength))
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = 10 * d
                setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        col.addView(et)
        return col to et
    }

    private inner class TurnListAdapter(
        private val channelType: String,
        initialRows: List<ResolvedTurnProfile>,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
        private val onToggle: (ResolvedTurnProfile, Boolean) -> Unit,
        private val onRequestLayout: () -> Unit
    ) : RecyclerView.Adapter<TurnListAdapter.VH>() {

        private val rows = initialRows.toMutableList()

        fun updateRows(newRows: List<ResolvedTurnProfile>): Boolean {
            val sameStructure = rows.size == newRows.size &&
                rows.indices.all { rows[it].profile.id == newRows[it].profile.id }
            if (!sameStructure) {
                rows.clear()
                rows.addAll(newRows)
                notifyDataSetChanged()
                return true
            }
            for (i in rows.indices) {
                rows[i] = newRows[i]
            }
            notifyItemRangeChanged(0, rows.size, PAYLOAD_STATUS)
            return false
        }

        fun moveItem(from: Int, to: Int) {
            if (from !in rows.indices || to !in rows.indices || from == to) return
            val moved = rows.removeAt(from)
            rows.add(to, moved)
            notifyItemMoved(from, to)
        }

        fun currentOrderIds(): List<String> = rows.map { it.profile.id }

        inner class VH(val card: LinearLayout) : RecyclerView.ViewHolder(card) {
            lateinit var dragHandle: ImageView
            lateinit var tvTitle: TextView
            lateinit var tvBadge: TextView
            lateinit var tvSub: TextView
            lateinit var swEnable: MaterialSwitch
            lateinit var ivChevron: ImageView
            lateinit var headerRow: LinearLayout
            lateinit var expandBox: LinearLayout
            var rawSubText: String = ""
            var normalStrokeColor: Int = ContextCompat.getColor(activity, R.color.outline)
            var normalStrokeWidthPx: Int = (1 * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            var expandedProfileId: String? = null
            var refreshQuota: ((ResolvedTurnProfile) -> Unit)? = null

            fun applyCleanSubText(full: String) {
                rawSubText = full
                val avail = (tvSub.width - tvSub.paddingLeft - tvSub.paddingRight).toFloat()
                if (avail <= 0f) {
                    tvSub.text = full
                    return
                }
                val ellipsized = TextUtils.ellipsize(full, tvSub.paint, avail, TextUtils.TruncateAt.END).toString()
                val cleaned = if (ellipsized.endsWith(".…") || ellipsized.endsWith("·…") || ellipsized.endsWith(" …")) {
                    ellipsized.dropLast(1).trimEnd('.', '·', ' ') + "…"
                } else {
                    ellipsized
                }
                if (tvSub.text.toString() != cleaned) {
                    tvSub.text = cleaned
                }
            }

            fun setDragging(active: Boolean) {
                val d = activity.resources.displayMetrics.density
                card.elevation = if (active) 6 * d else 0f
                val bg = card.background as? GradientDrawable ?: return
                bg.setStroke(
                    if (active) (1.5f * d).toInt().coerceAtLeast(2) else normalStrokeWidthPx,
                    if (active) ContextCompat.getColor(activity, R.color.primary) else normalStrokeColor
                )
            }
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val d = activity.resources.displayMetrics.density
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
            val surfaceColor = ContextCompat.getColor(activity, R.color.surface)
            val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
            val outlineColor = ContextCompat.getColor(activity, R.color.outline)
            val badgeStroke = ColorUtils.setAlphaComponent(outlineColor, 180)

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                clipToOutline = true
                background = GradientDrawable().apply {
                    setColor(surfaceColor)
                    cornerRadius = 12 * d
                    setStroke((1 * d).toInt().coerceAtLeast(1), outlineColor)
                }
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            }

            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                applySelectableRipple(this)
                setPadding((4 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val dragHandle = ImageView(activity).apply {
                setImageResource(R.drawable.ic_drag_handle)
                setColorFilter(onSurfaceMuted)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val pad = (12 * d).toInt()
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt())
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (4 * d).toInt()
                }
            }

            // Measures badge at its full intrinsic width first so "Встроенный" never clips, then clamps title only if needed.
            val titleRow = object : LinearLayout(activity) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED || childCount < 2) return
                    val badge = getChildAt(1)
                    if (badge.visibility != View.VISIBLE) return
                    val title = getChildAt(0)
                    val availW = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                    val lpBadge = badge.layoutParams as MarginLayoutParams
                    badge.measure(
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    )
                    val badgeTotal = badge.measuredWidth + lpBadge.marginStart + lpBadge.marginEnd
                    val maxTitleW = (availW - badgeTotal).coerceAtLeast(0)
                    val titleW = title.measuredWidth.coerceAtMost(maxTitleW)
                    title.measure(
                        MeasureSpec.makeMeasureSpec(titleW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(title.measuredHeight, MeasureSpec.EXACTLY)
                    )
                }
            }.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val tvTitle = TextView(activity).apply {
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val tvBadge = TextView(activity).apply {
                text = activity.getString(R.string.turn_profile_builtin_badge)
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                setTextColor(onSurfaceMuted)
                setPadding((5 * d).toInt(), (1.5f * d).toInt(), (5 * d).toInt(), (1.5f * d).toInt())
                background = GradientDrawable().apply {
                    setColor(surfaceHigh)
                    cornerRadius = 6 * d
                    setStroke((1 * d).toInt().coerceAtLeast(1), badgeStroke)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (5 * d).toInt() }
                visibility = View.GONE
            }
            val tvSub = TextView(activity).apply {
                textSize = 12f
                setTextColor(onSurfaceMuted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (2 * d).toInt() }
            }
            titleRow.addView(tvTitle)
            titleRow.addView(tvBadge)
            textCol.addView(titleRow)
            textCol.addView(tvSub)

            val swEnable = MaterialSwitch(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (10 * d).toInt() }
            }
            val ivChevron = ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_down)
                setColorFilter(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt())
            }

            header.addView(dragHandle)
            header.addView(textCol)
            header.addView(swEnable)
            header.addView(ivChevron)

            val expandBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * d).toInt(), (2 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
                visibility = View.GONE
            }

            card.addView(header)
            card.addView(expandBox)

            val vh = VH(card).apply {
                this.dragHandle = dragHandle
                this.tvTitle = tvTitle
                this.tvBadge = tvBadge
                this.tvSub = tvSub
                this.swEnable = swEnable
                this.ivChevron = ivChevron
                this.headerRow = header
                this.expandBox = expandBox
            }
            tvSub.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if ((right - left) != (oldRight - oldLeft) && vh.rawSubText.isNotEmpty()) {
                    tvSub.post { vh.applyCleanSubText(vh.rawSubText) }
                }
            }
            return vh
        }

        override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) {
                val item = rows[position]
                if (payloads.contains(PAYLOAD_STATUS)) {
                    bindHeader(holder, item, animateSwitch = true)
                    if (holder.expandBox.visibility == View.VISIBLE) {
                        holder.refreshQuota?.invoke(item)
                    }
                }
                if (payloads.contains(PAYLOAD_EXPAND)) {
                    bindExpanded(holder, item, animateChevron = true)
                }
                return
            }
            onBindViewHolder(holder, position)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = rows[position]
            bindHeader(holder, item, animateSwitch = false)

            holder.dragHandle.setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && rows.size >= 2) {
                    onStartDrag(holder)
                }
                false
            }

            holder.headerRow.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos !in rows.indices) return@setOnClickListener
                val clickedId = rows[pos].profile.id
                transitionRootProvider()?.let { MotionTokens.beginExpandTransition(it) }
                val prevId = expandedByChannel[channelType]
                val prevIdx = if (prevId != null) rows.indexOfFirst { it.profile.id == prevId } else -1
                expandedByChannel[channelType] = if (prevId == clickedId) null else clickedId
                if (prevIdx >= 0 && prevIdx != pos) notifyItemChanged(prevIdx, PAYLOAD_EXPAND)
                notifyItemChanged(pos, PAYLOAD_EXPAND)
                onRequestLayout()
            }

            bindExpanded(holder, item, animateChevron = false)
        }

        private fun bindHeader(holder: VH, item: ResolvedTurnProfile, animateSwitch: Boolean) {
            val p = item.profile
            val builtInTitle = activity.getString(R.string.turn_profile_builtin_name)
            val title = p.displayTitle(builtInTitle)
            val role = TurnProfile.roleForResolved(rows, p.id)
            val probe = ClientService.turnProbes[p.id]
            val successColor = ContextCompat.getColor(activity, R.color.success)
            val primaryColor = ContextCompat.getColor(activity, R.color.primary)
            val warnColor = ContextCompat.getColor(activity, R.color.sim2)
            val mutedColor = ContextCompat.getColor(activity, R.color.on_surface_muted)
            val outlineColor = ContextCompat.getColor(activity, R.color.outline)
            val d = activity.resources.displayMetrics.density

            val isActiveRole = role == TurnRole.ACTIVE
            holder.normalStrokeColor = if (isActiveRole) {
                ColorUtils.setAlphaComponent(primaryColor, if (isNightMode()) 165 else 190)
            } else {
                outlineColor
            }
            holder.normalStrokeWidthPx = if (isActiveRole) {
                (1.5f * d).toInt().coerceAtLeast(2)
            } else {
                (1 * d).toInt().coerceAtLeast(1)
            }
            (holder.card.background as? GradientDrawable)?.setStroke(
                holder.normalStrokeWidthPx,
                holder.normalStrokeColor
            )

            val showDrag = rows.size >= 2
            holder.headerRow.setPadding(
                (if (showDrag) 4 * d else 14 * d).toInt(),
                (8 * d).toInt(),
                (10 * d).toInt(),
                (8 * d).toInt()
            )
            holder.tvTitle.text = title
            holder.tvBadge.visibility = if (p.isBuiltInCf) View.VISIBLE else View.GONE
            holder.dragHandle.visibility = if (showDrag) View.VISIBLE else View.GONE

            val roleLabel = when (role) {
                TurnRole.ACTIVE -> activity.getString(R.string.turn_role_active)
                TurnRole.STANDBY -> activity.getString(R.string.turn_role_standby)
                TurnRole.BACKUP -> activity.getString(R.string.turn_role_backup)
                TurnRole.DISABLED -> activity.getString(R.string.turn_profile_status_off)
            }
            val probeFailed = role != TurnRole.DISABLED && probe != null && !probe.ok
            val statusStr = when {
                role == TurnRole.DISABLED -> roleLabel
                probe != null && probe.ok && probe.rttMs > 0L -> "$roleLabel · ${probe.rttMs} ms"
                probeFailed -> "$roleLabel · ${activity.getString(R.string.turn_profile_status_err)}"
                else -> roleLabel
            }
            val hostPart = if (p.isBuiltInCf) "" else TurnProfile.hostSummary(p.url).trim().trimEnd('.')
            holder.applyCleanSubText(if (hostPart.isNotBlank()) "$statusStr · $hostPart" else statusStr)
            holder.tvSub.setTextColor(
                when {
                    probeFailed -> warnColor
                    role == TurnRole.ACTIVE -> successColor
                    role == TurnRole.STANDBY -> warnColor
                    else -> mutedColor
                }
            )

            holder.swEnable.setOnCheckedChangeListener(null)
            if (holder.swEnable.isChecked != item.enabled) {
                holder.swEnable.isChecked = item.enabled
            }
            if (!animateSwitch) {
                holder.swEnable.jumpDrawablesToCurrentState()
            }
            holder.swEnable.setOnCheckedChangeListener { _, checked ->
                val pos = holder.adapterPosition
                val liveItem = if (pos in rows.indices) rows[pos] else item
                onToggle(liveItem, checked)
            }
        }

        private fun bindExpanded(holder: VH, item: ResolvedTurnProfile, animateChevron: Boolean) {
            val expanded = expandedByChannel[channelType] == item.profile.id
            if (animateChevron) {
                MotionTokens.animateChevron(holder.ivChevron, expanded)
            } else {
                holder.ivChevron.animate().cancel()
                holder.ivChevron.rotation = if (expanded) 180f else 0f
            }
            if (expanded) {
                if (holder.expandBox.visibility != View.VISIBLE || holder.expandedProfileId != item.profile.id) {
                    holder.expandBox.removeAllViews()
                    holder.refreshQuota = null
                    populateExpanded(holder, holder.expandBox, item)
                    holder.expandedProfileId = item.profile.id
                    holder.expandBox.visibility = View.VISIBLE
                } else {
                    holder.refreshQuota?.invoke(item)
                }
            } else {
                holder.expandBox.visibility = View.GONE
                holder.expandBox.removeAllViews()
                holder.refreshQuota = null
                holder.expandedProfileId = null
            }
        }

        private fun populateExpanded(holder: VH, box: LinearLayout, item: ResolvedTurnProfile) {
            val d = activity.resources.displayMetrics.density
            val p = item.profile
            val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
            val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
            val onPrimaryCont = ContextCompat.getColor(activity, R.color.on_primary_container)
            val dangerColor = ContextCompat.getColor(activity, R.color.danger)

            if (p.isBuiltInCf) {
                box.addView(TextView(activity).apply {
                    text = activity.getString(R.string.turn_profile_builtin_note)
                    textSize = 11.5f
                    setTextColor(onSurfaceMuted)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * d).toInt() }
                })
                val quotaBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * d).toInt() }
                }
                renderCfQuotaBox(quotaBox)
                holder.refreshQuota = {
                    if (renderCfQuotaBox(quotaBox)) onRequestLayout()
                }
                box.addView(quotaBox)

                lateinit var btnRefresh: MaterialButton
                btnRefresh = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = activity.getString(R.string.turn_profile_refresh_keys)
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(onSurface)
                    strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                    cornerRadius = (18 * d).toInt()
                    insetTop = 0
                    insetBottom = 0
                    minHeight = (40 * d).toInt()
                    minimumHeight = minHeight
                    setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setOnClickListener {
                        val svc = ClientService.instance ?: run {
                            Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        btnRefresh.isEnabled = false
                        btnRefresh.text = activity.getString(R.string.turn_profile_refreshing)
                        if (prefs.cfApiToken.isNotBlank()) {
                            fetchCfQuotaAsync(forceRefresh = true)
                        }
                        svc.refreshCfBuiltInTurnAsync { ok, rttMs, detail ->
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                btnRefresh.isEnabled = true
                                btnRefresh.text = activity.getString(R.string.turn_profile_refresh_keys)
                                Toast.makeText(
                                    activity,
                                    if (ok) activity.getString(R.string.turn_profile_toast_refreshed, rttMs)
                                    else activity.getString(R.string.turn_profile_toast_refresh_err, detail),
                                    Toast.LENGTH_SHORT
                                ).show()
                                refreshAllActiveSections()
                                onChanged()
                            }
                        }
                    }
                }
                box.addView(btnRefresh)
                return
            }

            val quotaBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * d).toInt() }
            }
            renderCustomQuotaBox(quotaBox, p)
            holder.refreshQuota = { latest ->
                if (renderCustomQuotaBox(quotaBox, latest.profile)) onRequestLayout()
            }
            box.addView(quotaBox)

            val (nameView, etName) = makeInputField(activity.getString(R.string.turn_profile_hint_name), p.name)
            val (urlView, etUrl) = makeInputField(activity.getString(R.string.hint_turn_url), p.url)
            val (userView, etUser) = makeInputField(activity.getString(R.string.hint_turn_user), p.user)
            val (passView, etPass) = makeInputField(activity.getString(R.string.hint_turn_pass), p.pass, password = true)
            val initialLimit = TurnProfile.formatLimitGb(p.monthlyLimitGb)
            val initialResetDay = (if (p.resetDayOfMonth in 1..31) p.resetDayOfMonth else TurnProfile.todayDayOfMonth()).toString()
            val (limitCol, etLimitGb) = makeLabeledNumericField(
                labelText = activity.getString(R.string.turn_field_limit_gb),
                hintText = activity.getString(R.string.turn_field_limit_placeholder),
                initialValue = initialLimit,
                maxLength = 8,
                decimal = true
            )
            val (resetDayCol, etResetDay) = makeLabeledNumericField(
                labelText = activity.getString(R.string.turn_field_reset_day),
                hintText = "1–31",
                initialValue = initialResetDay,
                maxLength = 2
            )
            val quotaInputRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            }
            limitCol.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * d).toInt()
            }
            resetDayCol.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            quotaInputRow.addView(limitCol)
            quotaInputRow.addView(resetDayCol)

            val settingsChevron = ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron_down)
                setColorFilter(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams((18 * d).toInt(), (18 * d).toInt())
            }
            val settingsToggleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (40 * d).toInt()
                setPadding((2 * d).toInt(), (6 * d).toInt(), (2 * d).toInt(), (6 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            settingsToggleRow.addView(TextView(activity).apply {
                text = activity.getString(R.string.turn_settings_toggle)
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            settingsToggleRow.addView(settingsChevron)

            val settingsContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (4 * d).toInt() }
            }
            settingsToggleRow.setOnClickListener {
                val nowOpen = settingsContainer.visibility != View.VISIBLE
                MotionTokens.beginExpandTransition(transitionRootProvider())
                settingsContainer.visibility = if (nowOpen) View.VISIBLE else View.GONE
                MotionTokens.animateChevron(settingsChevron, nowOpen)
                onRequestLayout()
            }

            settingsContainer.addView(nameView)
            settingsContainer.addView(urlView)
            settingsContainer.addView(userView)
            settingsContainer.addView(passView)
            settingsContainer.addView(quotaInputRow)
            box.addView(settingsToggleRow)
            box.addView(settingsContainer)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (4 * d).toInt() }
            }

            lateinit var btnSave: MaterialButton
            btnSave = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
                text = activity.getString(R.string.turn_profile_verify_save)
                isAllCaps = false
                textSize = 12f
                setTextColor(onPrimaryCont)
                backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary_container)
                cornerRadius = (18 * d).toInt()
                insetTop = 0
                insetBottom = 0
                minHeight = (40 * d).toInt()
                minimumHeight = minHeight
                setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (6 * d).toInt()
                }
                setOnClickListener {
                    val cleanUrl = SharedHelpers.sanitizeTurnUrl(etUrl.text.toString().trim())
                    if (cleanUrl == null) {
                        MotionTokens.shakeError(urlView)
                        Toast.makeText(activity, activity.getString(R.string.turn_profile_err_invalid_url), Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    val rawLimit = etLimitGb.text.toString().trim()
                    val newLimitGb = TurnProfile.parseLimitGb(rawLimit)
                    if (newLimitGb == null) {
                        MotionTokens.shakeError(limitCol)
                        Toast.makeText(activity, activity.getString(R.string.turn_err_limit_gb), Toast.LENGTH_SHORT).show()
                        etLimitGb.requestFocus()
                        return@setOnClickListener
                    }
                    val parsedResetDay = etResetDay.text.toString().trim().toIntOrNull()
                    if (newLimitGb > 0.0 && (parsedResetDay == null || parsedResetDay !in 1..31)) {
                        MotionTokens.shakeError(resetDayCol)
                        Toast.makeText(activity, activity.getString(R.string.turn_err_reset_day), Toast.LENGTH_SHORT).show()
                        etResetDay.requestFocus()
                        return@setOnClickListener
                    }
                    val newResetDay = if (newLimitGb > 0.0) parsedResetDay!! else (parsedResetDay?.takeIf { it in 1..31 } ?: 0)
                    val newName = etName.text.toString().trim().ifBlank { TurnProfile.hostSummary(cleanUrl) }
                    val newUser = etUser.text.toString().trim()
                    val newPass = etPass.text.toString().trim()
                    btnSave.isEnabled = false
                    btnSave.text = activity.getString(R.string.turn_profile_verifying)
                    Thread({
                        val probe = TurnProbe.probe(cleanUrl, newUser, newPass)
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            btnSave.isEnabled = true
                            btnSave.text = activity.getString(R.string.turn_profile_verify_save)
                            if (!probe.ok) {
                                MotionTokens.shakeError(if (probe.detail.startsWith("auth_")) passView else urlView)
                                Toast.makeText(activity, localizeProbeError(probe), Toast.LENGTH_LONG).show()
                                return@runOnUiThread
                            }
                            val updatedProfile = p.copy(
                                name = newName,
                                url = cleanUrl,
                                user = newUser,
                                pass = newPass,
                                monthlyLimitGb = newLimitGb,
                                resetDayOfMonth = newResetDay
                            )
                            val updatedLib = prefs.getTurnProfiles().map { if (it.id == p.id) updatedProfile else it }
                            prefs.saveTurnProfiles(updatedLib)
                            ClientService.turnProbes[p.id] = probe
                            ClientService.instance?.pushTurnProfilesToServer(updatedLib)
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.turn_profile_toast_saved, updatedProfile.displayTitle(), probe.rttMs),
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshAllActiveSections()
                            onChanged()
                        }
                    }, "turn-probe-save").start()
                }
            }

            val btnDelete = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = activity.getString(R.string.turn_profile_delete_btn)
                isAllCaps = false
                textSize = 12f
                setTextColor(dangerColor)
                strokeColor = ContextCompat.getColorStateList(activity, R.color.danger)
                cornerRadius = (18 * d).toInt()
                insetTop = 0
                insetBottom = 0
                minHeight = (40 * d).toInt()
                minimumHeight = minHeight
                setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    val curTitle = etName.text.toString().trim().ifBlank { p.displayTitle() }
                    val delDlg = AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.turn_profile_delete_title))
                        .setMessage(activity.getString(R.string.turn_profile_delete_msg, curTitle))
                        .setPositiveButton(activity.getString(R.string.turn_profile_delete_btn)) { _, _ ->
                            val updatedLib = prefs.getTurnProfiles().filter { it.id != p.id }
                            prefs.saveTurnProfiles(updatedLib)
                            val updatedTransports = prefs.getTransportProfiles().map { tp ->
                                tp.copy(
                                    turnOrder = tp.turnOrder.filter { it != p.id },
                                    disabledTurnIds = tp.disabledTurnIds - p.id
                                )
                            }
                            prefs.saveTransportProfiles(updatedTransports)
                            ClientService.turnProbes.remove(p.id)
                            if (expandedByChannel[channelType] == p.id) expandedByChannel[channelType] = null
                            ClientService.instance?.pushTurnProfilesToServer(updatedLib, updatedTransports)
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.turn_profile_toast_deleted, curTitle),
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshAllActiveSections()
                            onChanged()
                        }
                        .setNegativeButton(activity.getString(R.string.btn_cancel), null)
                        .show()
                    onShowDialog(delDlg)
                }
            }

            btnRow.addView(btnSave)
            btnRow.addView(btnDelete)
            settingsContainer.addView(btnRow)
        }
    }

    companion object {
        private const val PAYLOAD_STATUS = "status"
        private const val PAYLOAD_EXPAND = "expand"
    }
}
