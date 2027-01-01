package ru.gsmbridge.client

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import ru.gsmbridge.shared.MotionTokens

/** Shared Material 3 Bottom Sheet UI builders for AudioCompatSheet and ChargeCompatSheet. */
internal object CompatSheetUi {

    data class BannerWidgets(
        val card: LinearLayout,
        val icon: ImageView,
        val title: TextView,
        val body: TextView,
        val actionBtn: MaterialButton
    )

    data class SuggestionWidgets(
        val card: LinearLayout,
        val title: TextView,
        val reason: TextView,
        val diff: TextView,
        val btnApply: MaterialButton,
        val btnNext: MaterialButton
    )

    data class ManualSectionWidgets(
        val card: LinearLayout,
        val body: LinearLayout,
        val chevron: ImageView
    )

    fun createRoot(activity: AppCompatActivity): LinearLayout {
        val d = activity.resources.displayMetrics.density
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.surface))
                cornerRadii = floatArrayOf(24 * d, 24 * d, 24 * d, 24 * d, 0f, 0f, 0f, 0f)
            }
            setPadding((20 * d).toInt(), (10 * d).toInt(), (20 * d).toInt(), (20 * d).toInt())
        }
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.outline))
                cornerRadius = 2 * d
            }
            alpha = 0.7f
            layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (4 * d).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (14 * d).toInt()
            }
        })
        return root
    }

    fun addHeader(activity: AppCompatActivity, root: LinearLayout, titleText: String, subtitleText: String): TextView {
        val d = activity.resources.displayMetrics.density
        val tvTitle = TextView(activity).apply {
            text = titleText
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (4 * d).toInt() }
        }
        root.addView(tvTitle)
        root.addView(TextView(activity).apply {
            text = subtitleText
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * d).toInt() }
        })
        return tvTitle
    }

    fun addBannerCard(activity: AppCompatActivity, root: LinearLayout, actionTextRes: Int): BannerWidgets {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * d).toInt() }
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }
        val title = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(icon)
        topRow.addView(title)
        card.addView(topRow)

        val body = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }
        card.addView(body)

        val actionBtn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(actionTextRes)
            isAllCaps = false
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimary)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (20 * d).toInt()
            insetTop = 0
            insetBottom = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (42 * d).toInt()
            ).apply { topMargin = (10 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
        }
        card.addView(actionBtn)
        root.addView(card)
        return BannerWidgets(card, icon, title, body, actionBtn)
    }

    fun applyBannerState(
        activity: AppCompatActivity,
        banner: BannerWidgets,
        bgRes: Int,
        iconRes: Int,
        tintRes: Int,
        titleText: String,
        bodyText: String
    ) {
        val d = activity.resources.displayMetrics.density
        banner.card.background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(activity, bgRes))
            cornerRadius = 16 * d
        }
        banner.icon.setImageResource(iconRes)
        banner.icon.imageTintList = ContextCompat.getColorStateList(activity, tintRes)
        banner.title.text = titleText
        banner.title.setTextColor(ContextCompat.getColor(activity, tintRes))
        banner.body.text = bodyText
    }

    fun createSurfaceHighCard(activity: AppCompatActivity, padV: Int = 12): LinearLayout {
        val d = activity.resources.displayMetrics.density
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.surface_high))
                cornerRadius = 16 * d
            }
            setPadding((14 * d).toInt(), (padV * d).toInt(), (14 * d).toInt(), (padV * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * d).toInt() }
        }
    }

    fun addSymptomGrid(
        activity: AppCompatActivity,
        root: LinearLayout,
        labelRes: Int,
        items: List<Pair<String, String>>,
        targetMap: MutableMap<String, MaterialButton>,
        onPick: (String) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        root.addView(TextView(activity).apply {
            text = activity.getString(labelRes)
            textSize = 12f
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

        val rows = items.chunked(2)
        rows.forEachIndexed { rowIdx, pair ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = ((if (rowIdx == rows.lastIndex) 12 else 8) * d).toInt() }
            }
            pair.forEachIndexed { colIdx, (symptomKey, label) ->
                val btn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = label
                    isAllCaps = false
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(onSurface)
                    strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                    cornerRadius = (16 * d).toInt()
                    insetTop = 0
                    insetBottom = 0
                    setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, (56 * d).toInt(), 1f).apply {
                        if (colIdx == 0 && pair.size > 1) marginEnd = (8 * d).toInt()
                    }
                    MotionTokens.attachPressSquash(this, 0.97f)
                    setOnClickListener { onPick(symptomKey) }
                }
                targetMap[symptomKey] = btn
                row.addView(btn)
            }
            root.addView(row)
        }
    }

    fun updateSymptomHighlights(
        activity: AppCompatActivity,
        buttons: Map<String, MaterialButton>,
        selectedSymptom: String?
    ) {
        val d = activity.resources.displayMetrics.density
        val strokeSelected = (2 * d).toInt().coerceAtLeast(2)
        val strokeNormal = (1 * d).toInt().coerceAtLeast(1)
        for ((key, btn) in buttons) {
            val active = key == selectedSymptom
            btn.strokeColor = ContextCompat.getColorStateList(activity, if (active) R.color.primary else R.color.outline)
            btn.strokeWidth = if (active) strokeSelected else strokeNormal
            btn.backgroundTintList = ContextCompat.getColorStateList(
                activity,
                if (active) R.color.primary_container else android.R.color.transparent
            )
            btn.setTextColor(
                ContextCompat.getColor(activity, if (active) R.color.on_primary_container else R.color.on_surface)
            )
        }
    }

    fun addSuggestionCard(activity: AppCompatActivity, root: LinearLayout): SuggestionWidgets {
        val d = activity.resources.displayMetrics.density
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.primary_container))
                cornerRadius = 16 * d
            }
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * d).toInt() }
        }
        val title = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onPrimaryContainer)
        }
        val reason = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(onPrimaryContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }
        val diff = TextView(activity).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(onPrimaryContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * d).toInt() }
        }
        val btnApply = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.audio_compat_btn_apply_method)
            isAllCaps = false
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimary)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (20 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (42 * d).toInt(), 1.3f).apply {
                marginEnd = (8 * d).toInt()
            }
            MotionTokens.attachPressSquash(this, 0.97f)
        }
        val btnNext = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.audio_compat_btn_next_method)
            isAllCaps = false
            textSize = 13f
            setTextColor(onPrimaryContainer)
            strokeColor = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (20 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (42 * d).toInt(), 1f)
            MotionTokens.attachPressSquash(this, 0.97f)
        }
        btnRow.addView(btnApply)
        btnRow.addView(btnNext)
        card.addView(title)
        card.addView(reason)
        card.addView(diff)
        card.addView(btnRow)
        root.addView(card)
        return SuggestionWidgets(card, title, reason, diff, btnApply, btnNext)
    }

    fun addRollbackButton(activity: AppCompatActivity, root: LinearLayout, onClick: () -> Unit): MaterialButton {
        val d = activity.resources.displayMetrics.density
        val btn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.audio_compat_btn_rollback)
            isAllCaps = false
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.primary))
            strokeColor = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (20 * d).toInt()
            insetTop = 0
            insetBottom = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (42 * d).toInt()
            ).apply { bottomMargin = (12 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { onClick() }
        }
        root.addView(btn)
        return btn
    }

    fun addManualSection(
        activity: AppCompatActivity,
        root: LinearLayout,
        titleRes: Int,
        onToggle: (expanded: Boolean) -> Unit
    ): ManualSectionWidgets {
        val d = activity.resources.displayMetrics.density
        val card = createSurfaceHighCard(activity, padV = 10)
        var expanded = false
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * d).toInt() }
        }
        val chevron = ImageView(activity).apply {
            setImageResource(R.drawable.ic_chevron_down)
            imageTintList = ContextCompat.getColorStateList(activity, R.color.on_surface_muted)
            layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt())
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (36 * d).toInt()
            setOnClickListener {
                expanded = !expanded
                body.visibility = if (expanded) View.VISIBLE else View.GONE
                chevron.animate().rotation(if (expanded) 180f else 0f).setDuration(150L).start()
                onToggle(expanded)
            }
        }
        header.addView(TextView(activity).apply {
            text = activity.getString(titleRes)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(chevron)
        card.addView(header)
        card.addView(body)
        root.addView(card)
        return ManualSectionWidgets(card, body, chevron)
    }

    fun addManualCycleRow(activity: AppCompatActivity, container: LinearLayout, label: String, value: String, onTap: () -> Unit) {
        val d = activity.resources.displayMetrics.density
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (40 * d).toInt()
            setOnClickListener { onTap() }
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(activity).apply {
            text = value
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.primary))
        })
        container.addView(row)
    }

    fun addUtilityAndDoneButtons(
        activity: AppCompatActivity,
        root: LinearLayout,
        sheet: BottomSheetDialog,
        onProbe: () -> Unit,
        onReset: () -> Unit,
        onCopyReport: () -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)

        val utilRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * d).toInt() }
        }
        val items = listOf(
            Triple(R.string.audio_compat_btn_probe, 6, onProbe),
            Triple(R.string.audio_compat_btn_reset_auto, 6, onReset),
            Triple(R.string.audio_compat_btn_copy_report, 0, onCopyReport)
        )
        for ((textRes, endDp, action) in items) {
            utilRow.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = activity.getString(textRes)
                isAllCaps = false
                textSize = 12f
                setTextColor(onSurface)
                strokeColor = ContextCompat.getColorStateList(activity, R.color.outline)
                cornerRadius = (18 * d).toInt()
                insetTop = 0
                insetBottom = 0
                setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f).apply {
                    if (endDp > 0) marginEnd = (endDp * d).toInt()
                }
                MotionTokens.attachPressSquash(this, 0.97f)
                setOnClickListener { action() }
            })
        }
        root.addView(utilRow)

        root.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.btn_diag_done)
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimary)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (24 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (46 * d).toInt()
            )
            MotionTokens.attachPressSquash(this, 0.97f)
            setOnClickListener { sheet.dismiss() }
        })
    }

    fun attachAndShowExpanded(activity: AppCompatActivity, sheet: BottomSheetDialog, root: LinearLayout) {
        val scroll = NestedScrollView(activity).apply {
            isFillViewport = true
            addView(root)
        }
        sheet.setContentView(scroll)
        sheet.setOnShowListener {
            val bottomSheet = sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
            if (bottomSheet != null) {
                BottomSheetBehavior.from(bottomSheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }
        sheet.show()
    }
}
