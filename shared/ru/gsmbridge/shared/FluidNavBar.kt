package ru.gsmbridge.shared

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils

/**
 * Floating adaptive-pill navigation bar (64dp tall, fluid-ui-controls):
 * - Fixed outer capsule width (edges never wobble)
 * - Active glass pill adapts snugly to each tab's label width
 * - Remaining space distributes evenly across inactive icon slots with centered icons
 * - GPU translateX + synchronized width exchange (460ms, cubic-bezier(0.32, 0.72, 0, 1))
 * - Decoupled two-phase label fade-out (140ms) and reveal (140ms delay -> 280ms)
 * - Interruptible retargeting, unread badge bump, light/dark Z-order safety, and reduced-motion support.
 */
class FluidNavBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    data class TabSpec(
        val id: Int,
        @DrawableRes val iconRes: Int,
        val label: String
    )

    data class Style(
        @DrawableRes val capsuleBgRes: Int,
        @DrawableRes val pillBgRes: Int,
        @ColorRes val activeFgRes: Int,
        @ColorRes val badgeBgRes: Int,
        @ColorRes val badgeFgRes: Int
    )

    private data class TabHolder(
        val spec: TabSpec,
        val root: FrameLayout,
        val icon: ImageView,
        val label: TextView,
        val badge: TextView,
        val naturalActivePx: Int,
        var badgeCount: Int = 0
    )

    private val d = resources.displayMetrics.density
    private val padPx = (6 * d).toInt()
    private val gapPx = (4 * d).toInt()
    private val itemHeightPx = (52 * d).toInt() // 52dp pill + 2*6dp pad = 64dp total capsule height
    private val iconSizePx = (24 * d).toInt()
    private val activeIconLeadPx = (14 * d).toInt()
    private val iconTextGapPx = (8 * d).toInt()
    private val labelTrailPx = (16 * d).toInt()
    private val minInactiveSlotPx = (52 * d).toInt()

    private val pillView: View
    private val row: LinearLayout
    private val holders = mutableListOf<TabHolder>()

    private var activeFgColor = 0
    private var inactiveFgColor = 0
    private var innerTotalPx = (220 * d).toInt()
    private var selectedIndex = 0
    private var currentAnimator: ValueAnimator? = null
    private var onTabSelected: ((Int) -> Unit)? = null
    private var isInitialized = false

    val selectedTabId: Int
        get() = holders.getOrNull(selectedIndex)?.spec?.id ?: View.NO_ID

    init {
        elevation = 8 * d
        clipToPadding = false
        clipChildren = false

        pillView = View(context).apply {
            elevation = 2 * d
        }
        addView(pillView, LayoutParams(minInactiveSlotPx, itemHeightPx).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        })

        // Keep icons & labels above the elevated pillView (especially opaque white pill in light theme).
        row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padPx, padPx, padPx, padPx)
            clipChildren = false
            clipToPadding = false
            outlineProvider = null
            translationZ = 4 * d
        }
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        isInitialized = true
    }

    private fun cancelRunningAnimations() {
        currentAnimator?.cancel()
        currentAnimator = null
        holders.forEach { h ->
            h.label.animate().cancel()
            h.badge.animate().cancel()
        }
    }

    override fun onDetachedFromWindow() {
        cancelRunningAnimations()
        super.onDetachedFromWindow()
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        if (!isInitialized || holders.isEmpty()) return
        cancelRunningAnimations()
        applyLayoutSnapshot(computeSlotWidths(selectedIndex), selectedIndex)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!isInitialized || w <= 0 || w == oldw || holders.isEmpty()) return
        val newInner = computeInnerTotalPx(w)
        if (newInner != innerTotalPx) {
            cancelRunningAnimations()
            innerTotalPx = newInner
            applyLayoutSnapshot(computeSlotWidths(selectedIndex), selectedIndex)
            post {
                if (isAttachedToWindow && holders.isNotEmpty()) {
                    applyLayoutSnapshot(computeSlotWidths(selectedIndex), selectedIndex)
                }
            }
        }
    }

    private fun computeInnerTotalPx(maxCapsuleWidthPx: Int): Int {
        val maxNaturalActive = holders.maxOfOrNull { it.naturalActivePx } ?: minInactiveSlotPx
        val desiredCapsule = 2 * padPx + maxNaturalActive + (holders.size - 1) * (minInactiveSlotPx + gapPx)
        val capsuleTotal = desiredCapsule.coerceAtMost(maxCapsuleWidthPx)
        return (capsuleTotal - 2 * padPx).coerceAtLeast(holders.size + (holders.size - 1) * gapPx)
    }

    fun setTabs(
        tabs: List<TabSpec>,
        style: Style,
        initialId: Int = tabs.firstOrNull()?.id ?: View.NO_ID,
        listener: (Int) -> Unit
    ) {
        cancelRunningAnimations()
        onTabSelected = listener
        holders.clear()
        row.removeAllViews()
        if (tabs.isEmpty()) return

        setBackgroundResource(style.capsuleBgRes)
        pillView.setBackgroundResource(style.pillBgRes)
        activeFgColor = ContextCompat.getColor(context, style.activeFgRes)
        inactiveFgColor = ColorUtils.setAlphaComponent(activeFgColor, (255 * 0.56f).toInt())

        val measureTv = TextView(context).apply {
            textSize = 14.5f
            typeface = Typeface.DEFAULT
        }
        val naturalWidths = tabs.map { spec ->
            val lblW = measureTv.paint.measureText(spec.label).toInt()
            (activeIconLeadPx + iconSizePx + iconTextGapPx + lblW + labelTrailPx).coerceAtLeast(minInactiveSlotPx)
        }

        val initialIdx = tabs.indexOfFirst { it.id == initialId }.coerceAtLeast(0)
        selectedIndex = initialIdx

        tabs.forEachIndexed { idx, spec ->
            val isSelected = idx == initialIdx
            val slot = FrameLayout(context).apply {
                isClickable = true
                isFocusable = true
                this.isSelected = isSelected
                contentDescription = spec.label
                clipChildren = false
                clipToPadding = false
            }

            val iv = ImageView(context).apply {
                setImageResource(spec.iconRes)
                setColorFilter(if (isSelected) activeFgColor else inactiveFgColor)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            slot.addView(iv, LayoutParams(iconSizePx, iconSizePx).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = activeIconLeadPx
            })

            val tv = TextView(context).apply {
                text = spec.label
                textSize = 14.5f
                setTextColor(activeFgColor)
                typeface = Typeface.DEFAULT
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isHorizontalFadingEdgeEnabled = false
                setFadingEdgeLength((18 * d).toInt())
                alpha = if (isSelected) 1f else 0f
                visibility = View.VISIBLE
            }
            slot.addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = activeIconLeadPx + iconSizePx + iconTextGapPx
                marginEnd = (10 * d).toInt()
            })

            val badgeBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 99 * d
                setColor(ContextCompat.getColor(context, style.badgeBgRes))
            }
            val badgeTv = TextView(context).apply {
                background = badgeBg
                setTextColor(ContextCompat.getColor(context, style.badgeFgRes))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minWidth = (16 * d).toInt()
                minHeight = (16 * d).toInt()
                setPadding((4 * d).toInt(), 0, (4 * d).toInt(), 0)
                visibility = View.GONE
            }
            slot.addView(badgeTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.START or Gravity.TOP
                marginStart = activeIconLeadPx + iconSizePx - (9 * d).toInt()
                topMargin = (4 * d).toInt()
            })

            slot.setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectTab(spec.id, animate = true, notify = true)
            }

            row.addView(slot, LinearLayout.LayoutParams(minInactiveSlotPx, itemHeightPx).apply {
                if (idx > 0) marginStart = gapPx
            })
            holders.add(TabHolder(spec, slot, iv, tv, badgeTv, naturalWidths[idx]))
        }

        val screenAvail = (resources.displayMetrics.widthPixels - (28 * d).toInt()).coerceAtLeast((220 * d).toInt())
        val availWidth = if (width > 0) minOf(width, screenAvail) else screenAvail
        innerTotalPx = computeInnerTotalPx(availWidth)

        val widths = computeSlotWidths(initialIdx)
        applyLayoutSnapshot(widths, initialIdx)
    }

    fun selectTab(tabId: Int, animate: Boolean = true, notify: Boolean = true) {
        val targetIdx = holders.indexOfFirst { it.spec.id == tabId }
        if (targetIdx < 0) return
        val changed = targetIdx != selectedIndex
        val prevIdx = selectedIndex
        selectedIndex = targetIdx

        if (changed) {
            animateTransition(prevIdx, targetIdx, animate && !MotionTokens.isReducedMotion(context))
        }
        if (notify) onTabSelected?.invoke(tabId)
    }

    fun setBadge(tabId: Int, count: Int) {
        val holder = holders.firstOrNull { it.spec.id == tabId } ?: return
        val grew = count > holder.badgeCount && count > 0
        holder.badgeCount = count
        if (count <= 0) {
            holder.badge.visibility = View.GONE
            return
        }
        holder.badge.text = if (count > 99) "99+" else count.toString()
        holder.badge.visibility = View.VISIBLE
        if (grew && !MotionTokens.isReducedMotion(context)) {
            holder.badge.animate().cancel()
            holder.badge.scaleX = 0.75f
            holder.badge.scaleY = 0.75f
            holder.badge.animate().scaleX(1f).scaleY(1f)
                .setDuration(MotionTokens.DUR_BASE)
                .setInterpolator(MotionTokens.EASE_OUT)
                .start()
        }
    }

    private val rtlSign: Float
        get() = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f

    /** Computes exact slot widths summing to innerTotalPx (minus gaps), snug to the active tab's label. */
    private fun computeSlotWidths(activeIdx: Int): IntArray {
        val n = holders.size
        val totalGaps = (n - 1) * gapPx
        val avail = (innerTotalPx - totalGaps).coerceAtLeast(n)
        val minSlot = minOf(minInactiveSlotPx, avail / n).coerceAtLeast(1)
        val maxActive = (avail - (n - 1) * minSlot).coerceAtLeast(minSlot)
        val activeW = holders[activeIdx].naturalActivePx.coerceIn(minSlot, maxActive)
        if (n == 1) return intArrayOf(avail)
        val inactiveCount = n - 1
        val rem = avail - activeW
        val baseInactive = rem / inactiveCount
        var extra = rem - baseInactive * inactiveCount
        return IntArray(n) { idx ->
            if (idx == activeIdx) activeW
            else {
                val bonus = if (extra > 0) { extra--; 1 } else 0
                baseInactive + bonus
            }
        }
    }

    private fun iconOffsetFor(slotWidth: Int, isActive: Boolean): Float {
        if (isActive) return 0f
        return rtlSign * (((slotWidth - iconSizePx) / 2f) - activeIconLeadPx)
    }

    private fun pillXFor(widths: IntArray, activeIdx: Int): Float {
        var x = padPx
        for (i in 0 until activeIdx) x += widths[i] + gapPx
        return rtlSign * x.toFloat()
    }

    private fun applyLayoutSnapshot(widths: IntArray, activeIdx: Int) {
        val capsuleW = innerTotalPx + 2 * padPx
        val rowLp = row.layoutParams
        if (rowLp.width != capsuleW) {
            rowLp.width = capsuleW
            row.layoutParams = rowLp
        }
        holders.forEachIndexed { idx, h ->
            val active = idx == activeIdx
            val w = widths[idx]
            h.root.layoutParams = (h.root.layoutParams as LinearLayout.LayoutParams).apply { width = w }
            h.root.isSelected = active
            val tx = iconOffsetFor(w, active)
            h.icon.translationX = tx
            h.icon.setColorFilter(if (active) activeFgColor else inactiveFgColor)
            h.label.alpha = if (active) 1f else 0f
            h.label.isHorizontalFadingEdgeEnabled = false
            h.badge.translationX = tx
            h.badge.scaleX = 1f
            h.badge.scaleY = 1f
        }
        pillView.layoutParams = (pillView.layoutParams as LayoutParams).apply { width = widths[activeIdx] }
        pillView.translationX = pillXFor(widths, activeIdx)
        row.requestLayout()
    }

    private fun animateTransition(fromIdx: Int, toIdx: Int, spatial: Boolean) {
        currentAnimator?.cancel()
        val targetWidths = computeSlotWidths(toIdx)

        if (!spatial) {
            holders.forEach { it.label.animate().cancel() }
            applyLayoutSnapshot(targetWidths, toIdx)
            return
        }

        val startWidths = holders.map { it.root.layoutParams.width }
        val startIconTx = holders.map { it.icon.translationX }
        val targetIconTx = holders.indices.map { idx -> iconOffsetFor(targetWidths[idx], idx == toIdx) }
        val startPillX = pillView.translationX
        val targetPillX = pillXFor(targetWidths, toIdx)
        val startPillW = pillView.layoutParams.width
        val targetPillW = targetWidths[toIdx]

        // Decoupled two-phase label choreography (0..140ms exit, 140..420ms reveal).
        holders.forEachIndexed { idx, h ->
            val active = idx == toIdx
            h.root.isSelected = active
            h.icon.setColorFilter(if (active) activeFgColor else inactiveFgColor)
            h.label.animate().cancel()
            if (active) {
                h.label.isHorizontalFadingEdgeEnabled = true
                h.label.alpha = 0f
                h.label.animate()
                    .alpha(1f)
                    .setStartDelay(MotionTokens.DUR_LABEL_OUT)
                    .setDuration(MotionTokens.DUR_LABEL_IN)
                    .setInterpolator(MotionTokens.EASE_OUT)
                    .withEndAction { h.label.isHorizontalFadingEdgeEnabled = false }
                    .start()
            } else if (idx == fromIdx || h.label.alpha > 0f) {
                h.label.isHorizontalFadingEdgeEnabled = true
                h.label.animate()
                    .alpha(0f)
                    .setStartDelay(0L)
                    .setDuration(MotionTokens.DUR_LABEL_OUT)
                    .setInterpolator(MotionTokens.EASE_IN)
                    .withEndAction { h.label.isHorizontalFadingEdgeEnabled = false }
                    .start()
            }
        }

        val targetSlotSum = targetWidths.sum()
        currentAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MotionTokens.DUR_FLUID_NAV
            interpolator = MotionTokens.EASE_FLUID
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                pillView.translationX = startPillX + (targetPillX - startPillX) * f
                val pw = (startPillW + (targetPillW - startPillW) * f).toInt()
                if (pillView.layoutParams.width != pw) {
                    pillView.layoutParams.width = pw
                    pillView.requestLayout()
                }
                val frameWidths = IntArray(holders.size) { idx ->
                    (startWidths[idx] + (targetWidths[idx] - startWidths[idx]) * f).toInt()
                }
                val remainder = targetSlotSum - frameWidths.sum()
                if (remainder != 0 && toIdx in frameWidths.indices) {
                    frameWidths[toIdx] = (frameWidths[toIdx] + remainder).coerceAtLeast(1)
                }
                var widthChanged = false
                holders.forEachIndexed { idx, h ->
                    val w = frameWidths[idx]
                    if (h.root.layoutParams.width != w) {
                        h.root.layoutParams.width = w
                        widthChanged = true
                    }
                    val tx = startIconTx[idx] + (targetIconTx[idx] - startIconTx[idx]) * f
                    h.icon.translationX = tx
                    h.badge.translationX = tx
                }
                if (widthChanged) row.requestLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (currentAnimator === animation) currentAnimator = null
                }
            })
            start()
        }
    }
}
