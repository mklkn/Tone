package ru.gsmbridge.shared

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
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
            if (!isReducedMotion(v.context)) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate().scaleX(pressedScale).scaleY(pressedScale)
                            .setDuration(DUR_INSTANT).setInterpolator(EASE_OUT).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
}
