package ru.gsmbridge.shared

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator

/** Shared UX & motion tokens (ux-motion-principles + fluid-ui-controls). */
object MotionTokens {
    const val DUR_INSTANT = 80L
    const val DUR_FAST = 150L
    const val DUR_BASE = 220L
    const val DUR_SLOW = 280L
    const val DUR_FLUID_NAV = 460L
    const val DUR_LABEL_OUT = 140L
    const val DUR_LABEL_IN = 280L

    val EASE_FLUID = PathInterpolator(0.32f, 0.72f, 0f, 1f)
    val EASE_OUT = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    val EASE_IN = PathInterpolator(0.55f, 0f, 1f, 0.45f)
    val EASE_IN_OUT = PathInterpolator(0.65f, 0f, 0.35f, 1f)

    fun isReducedMotion(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    /** Principle #4 Squash & stretch + #6 Doherty threshold + #15 Interruptible press feedback. */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressSquash(view: View, pressedScale: Float = 0.95f) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!isReducedMotion(v.context)) {
                        v.animate().cancel()
                        v.animate().scaleX(pressedScale).scaleY(pressedScale)
                            .setDuration(DUR_INSTANT).setInterpolator(EASE_OUT).start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isReducedMotion(v.context)) {
                        v.animate().cancel()
                        v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(DUR_FAST).setInterpolator(EASE_OUT).start()
                    }
                }
            }
            false
        }
    }

    /** Principle #1 Exaggeration: subtle horizontal shake for failed/blocked actions. */
    fun shakeError(view: View) {
        if (isReducedMotion(view.context)) return
        val d = view.resources.displayMetrics.density
        ObjectAnimator.ofFloat(
            view, View.TRANSLATION_X,
            0f, -8f * d, 8f * d, -4f * d, 4f * d, 0f
        ).apply {
            duration = 340L
            interpolator = EASE_IN_OUT
            start()
        }
    }

    /**
     * Smooth contextual expand/collapse reflow (ChangeBounds + two-phase Fade, ease-out)
     * per product-ui-ux-craft. Skips animation cleanly when Reduced Motion is enabled.
     */
    fun beginExpandTransition(sceneRoot: ViewGroup?, durationMs: Long = DUR_BASE) {
        if (sceneRoot == null || isReducedMotion(sceneRoot.context)) return
        TransitionManager.endTransitions(sceneRoot)
        val set = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(ChangeBounds().apply {
                duration = durationMs
                interpolator = EASE_OUT
            })
            addTransition(Fade(Fade.IN).apply {
                duration = DUR_FAST
                startDelay = 40L
                interpolator = EASE_OUT
            })
            addTransition(Fade(Fade.OUT).apply {
                duration = DUR_INSTANT
                interpolator = EASE_IN
            })
        }
        TransitionManager.beginDelayedTransition(sceneRoot, set)
    }

    /** Smoothly rotates an expand/collapse chevron (0° <-> 180°), honoring Reduced Motion. */
    fun animateChevron(chevron: View, expanded: Boolean, durationMs: Long = DUR_BASE) {
        val target = if (expanded) 180f else 0f
        chevron.animate().cancel()
        if (isReducedMotion(chevron.context)) {
            chevron.rotation = target
        } else {
            chevron.animate()
                .rotation(target)
                .setDuration(durationMs)
                .setInterpolator(EASE_OUT)
                .start()
        }
    }
}
