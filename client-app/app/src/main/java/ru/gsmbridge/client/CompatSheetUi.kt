package ru.gsmbridge.client

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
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
        val actionBtn: MaterialButton,
        val dismissBtn: MaterialButton
    )

    data class SummaryDetailsWidgets(
        val card: LinearLayout,
        val title: TextView,
        val statusPill: TextView,
        val subtitle: TextView,
        val detailsBody: LinearLayout,
        val chevron: ImageView
    )

    data class SymptomItem(
        val key: String,
        val label: String,
        val iconRes: Int
    )

    data class SymptomTile(
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView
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
            setPadding((20 * d).toInt(), (10 * d).toInt(), (20 * d).toInt(), (24 * d).toInt())
        }
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.outline))
                cornerRadius = 2 * d
            }
            alpha = 0.55f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (4 * d).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (14 * d).toInt()
            }
        })
        return root
    }

    fun addHeader(
        activity: AppCompatActivity,
        root: LinearLayout,
        sheet: BottomSheetDialog,
        titleText: String,
        subtitleText: String
    ): TextView {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        }
        val tvTitle = TextView(activity).apply {
            text = titleText
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (4 * d).toInt() }
        }
        textCol.addView(tvTitle)
        textCol.addView(TextView(activity).apply {
            text = subtitleText
            textSize = 13f
            setLineSpacing(0f, 1.35f)
            setTextColor(onSurfaceMuted)
        })
        headerRow.addView(textCol)

        // Accessible 48x48dp close control (WCAG 2.5.7 non-drag alternative to swipe-down dismiss)
        val btnClose = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(onSurfaceMuted)
            contentDescription = activity.getString(R.string.cd_close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding((14 * d).toInt(), (14 * d).toInt(), (14 * d).toInt(), (14 * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(surfaceHigh, 190))
            }
            layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt())
            MotionTokens.attachPressSquash(this, 0.92f)
            setOnClickListener { sheet.dismiss() }
        }
        headerRow.addView(btnClose)
        root.addView(headerRow)
        return tvTitle
    }

    fun addBannerCard(activity: AppCompatActivity, root: LinearLayout, actionTextRes: Int): BannerWidgets {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outline = ContextCompat.getColor(activity, R.color.outline)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (14 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = ImageView(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }
        val title = TextView(activity).apply {
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setLineSpacing(0f, 1.2f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(icon)
        topRow.addView(title)
        card.addView(topRow)

        val body = TextView(activity).apply {
            textSize = 13f
            setLineSpacing(0f, 1.35f)
            setTextColor(onSurface)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }
        card.addView(body)

        val actionBtn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(actionTextRes)
            isAllCaps = false
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            cornerRadius = (12 * d).toInt()
            insetTop = 0
            insetBottom = 0
            minHeight = (46 * d).toInt()
            setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
        }
        card.addView(actionBtn)

        val dismissBtn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.audio_compat_btn_dismiss_alert)
            isAllCaps = false
            textSize = 12.5f
            setTextColor(onSurfaceMuted)
            strokeColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(outline, 110))
            strokeWidth = (1 * d).toInt().coerceAtLeast(1)
            cornerRadius = (12 * d).toInt()
            insetTop = 0
            insetBottom = 0
            minHeight = (42 * d).toInt()
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * d).toInt() }
            MotionTokens.attachPressSquash(this, 0.97f)
        }
        card.addView(dismissBtn)

        root.addView(card)
        return BannerWidgets(card, icon, title, body, actionBtn, dismissBtn)
    }

    fun applyBannerState(
        activity: AppCompatActivity,
        banner: BannerWidgets,
        bgRes: Int,
        iconRes: Int,
        tintRes: Int,
        titleText: String,
        bodyText: String,
        usePrimaryActionStyle: Boolean = false
    ) {
        val d = activity.resources.displayMetrics.density
        val tintColor = ContextCompat.getColor(activity, tintRes)
        val bgColor = ContextCompat.getColor(activity, bgRes)
        banner.card.background = GradientDrawable().apply {
            setColor(bgColor)
            setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(tintColor, 72))
            cornerRadius = 16 * d
        }
        banner.icon.setImageResource(iconRes)
        banner.icon.imageTintList = ColorStateList.valueOf(tintColor)
        banner.title.text = titleText
        banner.title.setTextColor(tintColor)
        banner.body.text = bodyText

        // Harmonize banner CTA with card semantics: avoid bright green pill inside amber warning cards.
        if (usePrimaryActionStyle) {
            banner.actionBtn.backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            banner.actionBtn.setTextColor(ContextCompat.getColor(activity, R.color.on_primary))
            banner.actionBtn.strokeWidth = 0
        } else {
            banner.actionBtn.backgroundTintList = ContextCompat.getColorStateList(activity, R.color.surface)
            banner.actionBtn.setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            banner.actionBtn.strokeColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(tintColor, 170))
            banner.actionBtn.strokeWidth = (1.5f * d).toInt().coerceAtLeast(2)
        }
    }

    fun createSurfaceHighCard(activity: AppCompatActivity, padV: Int = 14): LinearLayout {
        val d = activity.resources.displayMetrics.density
        val outline = ContextCompat.getColor(activity, R.color.outline)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.surface_high))
                setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(outline, 64))
                cornerRadius = 16 * d
            }
            setPadding((14 * d).toInt(), (padV * d).toInt(), (14 * d).toInt(), (padV * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
    }

    /**
     * Compact summary card with a right-aligned status pill and an expandable "Technical details"
     * drawer (collapsed by default to keep raw HAL/sysfs telemetry out of the primary scan path).
     */
    fun addSummaryDetailsCard(
        activity: AppCompatActivity,
        root: LinearLayout,
        detailsToggleRes: Int = R.string.audio_compat_details_toggle
    ): SummaryDetailsWidgets {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outline = ContextCompat.getColor(activity, R.color.outline)

        val card = createSurfaceHighCard(activity, padV = 14)

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        }
        val statusPill = TextView(activity).apply {
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setPadding((8 * d).toInt(), (3 * d).toInt(), (8 * d).toInt(), (3 * d).toInt())
            visibility = View.GONE
        }
        topRow.addView(title)
        topRow.addView(statusPill)
        card.addView(topRow)

        val subtitle = TextView(activity).apply {
            textSize = 12.5f
            fontFeatureSettings = "tnum"
            setLineSpacing(0f, 1.3f)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }
        card.addView(subtitle)

        card.addView(View(activity).apply {
            setBackgroundColor(ColorUtils.setAlphaComponent(outline, 52))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * d).toInt().coerceAtLeast(1)
            ).apply { topMargin = (10 * d).toInt() }
        })

        var expanded = false
        val detailsBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).toInt() }
        }
        val chevron = ImageView(activity).apply {
            setImageResource(R.drawable.ic_chevron_down)
            imageTintList = ColorStateList.valueOf(onSurfaceMuted)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams((18 * d).toInt(), (18 * d).toInt())
        }
        val toggleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (36 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * d).toInt() }
            setOnClickListener {
                expanded = !expanded
                MotionTokens.beginExpandTransition(root, MotionTokens.DUR_BASE)
                detailsBody.visibility = if (expanded) View.VISIBLE else View.GONE
                MotionTokens.animateChevron(chevron, expanded, MotionTokens.DUR_BASE)
            }
        }
        toggleRow.addView(TextView(activity).apply {
            text = activity.getString(detailsToggleRes)
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        toggleRow.addView(chevron)
        card.addView(toggleRow)
        card.addView(detailsBody)
        root.addView(card)
        return SummaryDetailsWidgets(card, title, statusPill, subtitle, detailsBody, chevron)
    }

    fun applyStatusPill(
        activity: AppCompatActivity,
        pill: TextView,
        text: String,
        bgRes: Int,
        textRes: Int
    ) {
        val d = activity.resources.displayMetrics.density
        pill.text = text
        pill.setTextColor(ContextCompat.getColor(activity, textRes))
        pill.background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(activity, bgRes))
            cornerRadius = 10 * d
        }
        pill.visibility = View.VISIBLE
    }

    fun addSymptomGrid(
        activity: AppCompatActivity,
        root: LinearLayout,
        labelRes: Int,
        items: List<SymptomItem>,
        targetMap: MutableMap<String, SymptomTile>,
        onPick: (String) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)

        root.addView(TextView(activity).apply {
            text = activity.getString(labelRes)
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurfaceMuted)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (2 * d).toInt()
                bottomMargin = (8 * d).toInt()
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
                ).apply { bottomMargin = ((if (rowIdx == rows.lastIndex) 14 else 8) * d).toInt() }
            }
            pair.forEachIndexed { colIdx, item ->
                val tile = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.TOP or Gravity.START
                    minimumHeight = (74 * d).toInt()
                    setPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
                    isClickable = true
                    isFocusable = true
                    contentDescription = item.label
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (colIdx == 0 && pair.size > 1) marginEnd = (8 * d).toInt()
                    }
                    MotionTokens.attachPressSquash(this, 0.97f)
                    setOnClickListener { onPick(item.key) }
                }
                val iv = ImageView(activity).apply {
                    setImageResource(item.iconRes)
                    imageTintList = ColorStateList.valueOf(onSurfaceMuted)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt()).apply {
                        bottomMargin = (8 * d).toInt()
                    }
                }
                val tv = TextView(activity).apply {
                    text = item.label
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setLineSpacing(0f, 1.15f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(onSurface)
                }
                tile.addView(iv)
                tile.addView(tv)
                targetMap[item.key] = SymptomTile(tile, iv, tv)
                row.addView(tile)
            }
            root.addView(row)
        }
    }

    fun updateSymptomHighlights(
        activity: AppCompatActivity,
        tiles: Map<String, SymptomTile>,
        selectedSymptom: String?
    ) {
        val d = activity.resources.displayMetrics.density
        val strokeSelected = (1.5f * d).toInt().coerceAtLeast(2)
        val strokeNormal = (1 * d).toInt().coerceAtLeast(1)
        val surfaceHigh = ContextCompat.getColor(activity, R.color.surface_high)
        val primary = ContextCompat.getColor(activity, R.color.primary)
        val primaryContainer = ContextCompat.getColor(activity, R.color.primary_container)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)
        val onSurface = ContextCompat.getColor(activity, R.color.on_surface)
        val onSurfaceMuted = ContextCompat.getColor(activity, R.color.on_surface_muted)
        val outlineSubtle = ColorUtils.setAlphaComponent(ContextCompat.getColor(activity, R.color.outline), 78)

        for ((key, tile) in tiles) {
            val active = key == selectedSymptom
            tile.container.isSelected = active
            tile.container.background = GradientDrawable().apply {
                setColor(if (active) primaryContainer else surfaceHigh)
                setStroke(if (active) strokeSelected else strokeNormal, if (active) primary else outlineSubtle)
                cornerRadius = 16 * d
            }
            tile.icon.imageTintList = ColorStateList.valueOf(if (active) primary else onSurfaceMuted)
            tile.label.setTextColor(if (active) onPrimaryContainer else onSurface)
            tile.label.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    fun addSuggestionCard(activity: AppCompatActivity, root: LinearLayout): SuggestionWidgets {
        val d = activity.resources.displayMetrics.density
        val primary = ContextCompat.getColor(activity, R.color.primary)
        val onPrimary = ContextCompat.getColor(activity, R.color.on_primary)
        val onPrimaryContainer = ContextCompat.getColor(activity, R.color.on_primary_container)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.primary_container))
                setStroke((1 * d).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(primary, 96))
                cornerRadius = 16 * d
            }
            setPadding((14 * d).toInt(), (14 * d).toInt(), (14 * d).toInt(), (14 * d).toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * d).toInt() }
        }
        val title = TextView(activity).apply {
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onPrimaryContainer)
        }
        val reason = TextView(activity).apply {
            textSize = 12.5f
            setLineSpacing(0f, 1.35f)
            setTextColor(onPrimaryContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }
        val diff = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(onPrimaryContainer)
            alpha = 0.9f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * d).toInt() }
        }
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * d).toInt() }
        }
        val btnApply = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.audio_compat_btn_apply_method)
            isAllCaps = false
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimary)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.primary)
            cornerRadius = (12 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (46 * d).toInt(), 1.3f).apply {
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
            cornerRadius = (12 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (46 * d).toInt(), 1f)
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
            cornerRadius = (14 * d).toInt()
            insetTop = 0
            insetBottom = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44 * d).toInt()
            ).apply { bottomMargin = (14 * d).toInt() }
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
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt())
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (40 * d).toInt()
            setOnClickListener {
                expanded = !expanded
                MotionTokens.beginExpandTransition(root, MotionTokens.DUR_BASE)
                body.visibility = if (expanded) View.VISIBLE else View.GONE
                MotionTokens.animateChevron(chevron, expanded, MotionTokens.DUR_BASE)
                onToggle(expanded)
            }
        }
        header.addView(TextView(activity).apply {
            text = activity.getString(titleRes)
            textSize = 13.5f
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
            minimumHeight = (44 * d).toInt()
            setOnClickListener { onTap() }
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(activity).apply {
            text = value
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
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
        val outline = ContextCompat.getColor(activity, R.color.outline)
        val outlineSubtle = ColorStateList.valueOf(ColorUtils.setAlphaComponent(outline, 96))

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
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(onSurface)
                strokeColor = outlineSubtle
                cornerRadius = (12 * d).toInt()
                insetTop = 0
                insetBottom = 0
                setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f).apply {
                    if (endDp > 0) marginEnd = (endDp * d).toInt()
                }
                MotionTokens.attachPressSquash(this, 0.97f)
                setOnClickListener { action() }
            })
        }
        root.addView(utilRow)

        // Calm tonal "Done" button (accent restraint: keep green strictly for active/apply actions).
        root.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = activity.getString(R.string.btn_diag_done)
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(onSurface)
            backgroundTintList = ContextCompat.getColorStateList(activity, R.color.surface_high)
            strokeColor = outlineSubtle
            strokeWidth = (1 * d).toInt().coerceAtLeast(1)
            cornerRadius = (14 * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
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
