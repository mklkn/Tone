package ru.gsmbridge.client

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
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
import java.util.UUID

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

    fun buildSection(channelType: String, cfBuiltInAvailable: Boolean): LinearLayout {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineColor = ContextCompat.getColor(activity, R.color.outline)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt(); bottomMargin = (6 * d).toInt() }
        }

        val chProf = prefs.getTransportProfiles().firstOrNull { it.type == channelType }
        val builtInTitle = activity.getString(R.string.turn_profile_builtin_name)
        val resolved = TurnProfile.resolveForChannel(
            customLibrary = prefs.getTurnProfiles(),
            channelProfile = chProf,
            cfBuiltInAvailable = cfBuiltInAvailable,
            builtInName = builtInTitle
        )

        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.turn_profiles_title)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (2 * d).toInt() }
        })

        if (resolved.size >= 2) {
            root.addView(TextView(activity).apply {
                text = activity.getString(R.string.turn_profiles_hint)
                textSize = 11f
                setTextColor(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            })
        }

        if (resolved.isEmpty()) {
            root.addView(TextView(activity).apply {
                text = activity.getString(R.string.turn_profiles_empty)
                textSize = 11.5f
                setTextColor(onSurfaceMuted)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            })
        } else {
            val rv = NonClippingRecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity)
                isNestedScrollingEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                itemAnimator = null
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            var dragHelper: ItemTouchHelper? = null
            val adapter = TurnListAdapter(
                channelType = channelType,
                initialRows = resolved,
                onStartDrag = { vh -> dragHelper?.startDrag(vh) },
                onCommitOrder = { newOrderIds -> persistChannelOrder(channelType, newOrderIds) },
                onToggle = { item, enabled -> persistChannelToggle(channelType, item, enabled) }
            )
            if (resolved.size >= 2) {
                val cb = object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
                    private var orderDirty = false

                    override fun isLongPressDragEnabled(): Boolean = false

                    override fun onMove(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                        target: RecyclerView.ViewHolder
                    ): Boolean {
                        val from = viewHolder.adapterPosition
                        val to = target.adapterPosition
                        if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) return false
                        adapter.moveItem(from, to)
                        orderDirty = true
                        return true
                    }

                    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

                    override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                        super.onSelectedChanged(viewHolder, actionState)
                        if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                            rv.parent?.requestDisallowInterceptTouchEvent(true)
                            (viewHolder as? TurnListAdapter.VH)?.setDragging(true)
                        }
                    }

                    override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                        super.clearView(recyclerView, viewHolder)
                        rv.parent?.requestDisallowInterceptTouchEvent(false)
                        (viewHolder as? TurnListAdapter.VH)?.setDragging(false)
                        if (orderDirty) {
                            orderDirty = false
                            adapter.commitCurrentOrder()
                        }
                    }
                }
                dragHelper = ItemTouchHelper(cb).also { it.attachToRecyclerView(rv) }
            }
            rv.adapter = adapter
            root.addView(rv)
        }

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
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44 * d).toInt()
            ).apply { topMargin = (6 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { showAddTurnDialog() }
        }
        root.addView(btnAdd)

        // Subtle divider separating TURN block from action buttons below
        root.addView(View(activity).apply {
            setBackgroundColor(outlineColor)
            alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * d).toInt().coerceAtLeast(1)
            ).apply { topMargin = (8 * d).toInt(); bottomMargin = (4 * d).toInt() }
        })
        return root
    }

    private fun persistChannelOrder(channelType: String, newOrderIds: List<String>) {
        val profiles = prefs.getTransportProfiles()
        val updated = profiles.map { p ->
            if (p.type == channelType) p.copy(turnOrder = newOrderIds) else p
        }
        prefs.saveTransportProfiles(updated)
        ClientService.instance?.pushTurnProfilesToServer(prefs.getTurnProfiles(), updated)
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
        onChanged()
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
            uriType: Boolean = false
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
                    password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    uriType -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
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
            imeAction = EditorInfo.IME_ACTION_DONE
        )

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
                        isBuiltInCf = false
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

        etPass.setOnEditorActionListener { _, actionId, _ ->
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

    private inner class TurnListAdapter(
        private val channelType: String,
        initialRows: List<ResolvedTurnProfile>,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
        private val onCommitOrder: (List<String>) -> Unit,
        private val onToggle: (ResolvedTurnProfile, Boolean) -> Unit
    ) : RecyclerView.Adapter<TurnListAdapter.VH>() {

        private val rows = initialRows.toMutableList()

        fun moveItem(from: Int, to: Int) {
            if (from !in rows.indices || to !in rows.indices || from == to) return
            val moved = rows.removeAt(from)
            rows.add(to, moved)
            notifyItemMoved(from, to)
        }

        fun commitCurrentOrder() {
            onCommitOrder(rows.map { it.profile.id })
        }

        inner class VH(val card: LinearLayout) : RecyclerView.ViewHolder(card) {
            lateinit var dragHandle: ImageView
            lateinit var tvTitle: TextView
            lateinit var tvBadge: TextView
            lateinit var tvSub: TextView
            lateinit var swEnable: MaterialSwitch
            lateinit var ivChevron: ImageView
            lateinit var headerRow: LinearLayout
            lateinit var expandBox: LinearLayout

            fun setDragging(active: Boolean) {
                val d = activity.resources.displayMetrics.density
                card.elevation = if (active) 6 * d else 0f
                val bg = card.background as? GradientDrawable ?: return
                bg.setStroke(
                    (if (active) 1.5f * d else 1f * d).toInt().coerceAtLeast(1),
                    ContextCompat.getColor(activity, if (active) R.color.primary else R.color.outline)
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
            val badgeStroke = androidx.core.graphics.ColorUtils.setAlphaComponent(outlineColor, 180)

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(surfaceHigh)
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
                setPadding((6 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val dragHandle = ImageView(activity).apply {
                setImageResource(R.drawable.ic_drag_handle)
                setColorFilter(onSurfaceMuted)
                setPadding((8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt())
                layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (40 * d).toInt())
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (6 * d).toInt()
                }
            }

            val tvTitle = TextView(activity).apply {
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val subRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (2 * d).toInt() }
            }
            val tvSub = TextView(activity).apply {
                textSize = 11.5f
                setTextColor(onSurfaceMuted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            val tvBadge = TextView(activity).apply {
                text = activity.getString(R.string.turn_profile_builtin_badge)
                textSize = 10.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                setTextColor(onSurfaceMuted)
                setPadding((6 * d).toInt(), (1.5f * d).toInt(), (6 * d).toInt(), (1.5f * d).toInt())
                background = GradientDrawable().apply {
                    setColor(surfaceColor)
                    cornerRadius = 6 * d
                    setStroke((1 * d).toInt().coerceAtLeast(1), badgeStroke)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (6 * d).toInt() }
                visibility = View.GONE
            }
            subRow.addView(tvSub)
            subRow.addView(tvBadge)
            textCol.addView(tvTitle)
            textCol.addView(subRow)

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

            return VH(card).apply {
                this.dragHandle = dragHandle
                this.tvTitle = tvTitle
                this.tvBadge = tvBadge
                this.tvSub = tvSub
                this.swEnable = swEnable
                this.ivChevron = ivChevron
                this.headerRow = header
                this.expandBox = expandBox
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = rows[position]
            val p = item.profile
            val builtInTitle = activity.getString(R.string.turn_profile_builtin_name)
            val title = p.displayTitle(builtInTitle)
            val probe = ClientService.turnProbes[p.id]
            val successColor = ContextCompat.getColor(activity, R.color.success)
            val warnColor = ContextCompat.getColor(activity, R.color.sim2)
            val mutedColor = ContextCompat.getColor(activity, R.color.on_surface_muted)

            val d = activity.resources.displayMetrics.density
            val showDrag = rows.size >= 2
            holder.headerRow.setPadding(
                (if (showDrag) 4 * d else 14 * d).toInt(),
                (10 * d).toInt(),
                (10 * d).toInt(),
                (10 * d).toInt()
            )
            holder.tvTitle.text = title
            holder.tvBadge.visibility = if (p.isBuiltInCf) View.VISIBLE else View.GONE
            holder.dragHandle.visibility = if (showDrag) View.VISIBLE else View.GONE
            holder.dragHandle.setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && rows.size >= 2) {
                    onStartDrag(holder)
                }
                false
            }

            val hostPart = if (p.isBuiltInCf) "" else TurnProfile.hostSummary(p.url)
            val statusStr = when {
                !item.enabled -> activity.getString(R.string.turn_profile_status_off)
                probe != null && probe.ok && probe.rttMs > 0L -> activity.getString(R.string.turn_profile_status_on_rtt, probe.rttMs)
                probe != null && !probe.ok -> activity.getString(R.string.turn_profile_status_err)
                else -> activity.getString(R.string.turn_profile_status_on)
            }
            holder.tvSub.text = if (hostPart.isNotBlank()) "$statusStr · $hostPart" else statusStr
            holder.tvSub.setTextColor(
                when {
                    !item.enabled -> mutedColor
                    probe != null && !probe.ok -> warnColor
                    else -> successColor
                }
            )

            holder.swEnable.setOnCheckedChangeListener(null)
            holder.swEnable.isChecked = item.enabled
            holder.swEnable.setOnCheckedChangeListener { _, checked ->
                onToggle(item, checked)
            }

            val expanded = expandedByChannel[channelType] == p.id
            holder.ivChevron.rotation = if (expanded) 180f else 0f
            holder.expandBox.visibility = if (expanded) View.VISIBLE else View.GONE
            holder.expandBox.removeAllViews()
            if (expanded) {
                populateExpanded(holder.expandBox, item)
            }

            holder.headerRow.setOnClickListener {
                transitionRootProvider()?.let { MotionTokens.beginExpandTransition(it) }
                val prevId = expandedByChannel[channelType]
                expandedByChannel[channelType] = if (prevId == p.id) null else p.id
                notifyDataSetChanged()
            }
        }

        private fun populateExpanded(box: LinearLayout, item: ResolvedTurnProfile) {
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
                        btnRefresh.isEnabled = false
                        btnRefresh.text = activity.getString(R.string.turn_profile_refreshing)
                        ClientService.instance?.refreshCfBuiltInTurnAsync { ok, rttMs, detail ->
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
                                onChanged()
                            }
                        }
                    }
                }
                box.addView(btnRefresh)
                return
            }

            val (nameView, etName) = makeInputField(activity.getString(R.string.turn_profile_hint_name), p.name)
            val (urlView, etUrl) = makeInputField(activity.getString(R.string.hint_turn_url), p.url)
            val (userView, etUser) = makeInputField(activity.getString(R.string.hint_turn_user), p.user)
            val (passView, etPass) = makeInputField(activity.getString(R.string.hint_turn_pass), p.pass, password = true)
            box.addView(nameView)
            box.addView(urlView)
            box.addView(userView)
            box.addView(passView)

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
                            val updatedProfile = p.copy(name = newName, url = cleanUrl, user = newUser, pass = newPass)
                            val updatedLib = prefs.getTurnProfiles().map { if (it.id == p.id) updatedProfile else it }
                            prefs.saveTurnProfiles(updatedLib)
                            ClientService.turnProbes[p.id] = probe
                            ClientService.instance?.pushTurnProfilesToServer(updatedLib)
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.turn_profile_toast_saved, updatedProfile.displayTitle(), probe.rttMs),
                                Toast.LENGTH_SHORT
                            ).show()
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
                    val delDlg = AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.turn_profile_delete_title))
                        .setMessage(activity.getString(R.string.turn_profile_delete_msg, p.displayTitle()))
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
                                activity.getString(R.string.turn_profile_toast_deleted, p.displayTitle()),
                                Toast.LENGTH_SHORT
                            ).show()
                            onChanged()
                        }
                        .setNegativeButton(activity.getString(R.string.btn_cancel), null)
                        .show()
                    onShowDialog(delDlg)
                }
            }

            btnRow.addView(btnSave)
            btnRow.addView(btnDelete)
            box.addView(btnRow)
        }
    }
}
