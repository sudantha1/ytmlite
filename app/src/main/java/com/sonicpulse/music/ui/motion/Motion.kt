package com.sonicpulse.music.ui.motion

import android.animation.ValueAnimator
import android.app.Activity
import com.sonicpulse.music.R
import com.sonicpulse.music.data.AccountPrefs
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.view.doOnPreDraw
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView

/** One motion vocabulary for the whole app, so every surface moves the same way. */
object Motion {
    /** Fast start, long soft landing. */
    val emphasized = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** False in Minimal mode, or when system animations are switched off. */
    val enabled: Boolean
        get() = !AccountPrefs.minimalMotion && ValueAnimator.areAnimatorsEnabled()

    /** A duration that collapses to nothing when motion is off. */
    fun ms(duration: Long): Long = if (enabled) duration else 0L

    /**
     * Call before super.onCreate(). Minimal mode swaps the press animation for none and removes
     * window and bottom-sheet transitions through a theme overlay.
     */
    fun applyMode(activity: Activity) {
        AccountPrefs.init(activity)
        if (!AccountPrefs.minimalMotion) return
        activity.theme.applyStyle(R.style.ThemeOverlay_SonicPulse_Minimal, true)
        activity.window.setWindowAnimations(0)
    }

    fun spring(
        view: View,
        property: DynamicAnimation.ViewProperty,
        target: Float,
        stiffness: Float = 420f,
        damping: Float = 0.72f
    ) {
        if (!enabled) {
            property.setValue(view, target)
            return
        }
        val key = property.hashCode() or 0x7f000000
        @Suppress("UNCHECKED_CAST")
        val anim = view.getTag(key) as? SpringAnimation
            ?: SpringAnimation(view, property).also { view.setTag(key, it) }
        anim.spring = SpringForce(target).setStiffness(stiffness).setDampingRatio(damping)
        anim.start()
    }

    /** Slides and fades a view in from an offset (in dp). */
    fun enter(view: View, dxDp: Float = 0f, dyDp: Float = 0f, delay: Long = 0L, duration: Long = 420L) {
        if (!enabled) return
        val density = view.resources.displayMetrics.density
        view.animate().cancel()
        view.alpha = 0f
        view.translationX = dxDp * density
        view.translationY = dyDp * density
        view.animate()
            .alpha(1f).translationX(0f).translationY(0f)
            .setStartDelay(delay).setDuration(duration)
            .setInterpolator(emphasized)
            .withEndAction { view.animate().startDelay = 0L }
            .start()
    }

    /** Cascades in the rows that are on screen after the next layout pass. */
    fun cascade(list: RecyclerView) {
        if (!enabled) return
        list.doOnPreDraw {
            for (i in 0 until minOf(list.childCount, 8)) {
                enter(list.getChildAt(i), dyDp = 28f, delay = i * 38L)
            }
        }
        list.invalidate()
    }

    /** A quick overshooting "pop", for likes and toggles. */
    fun pop(view: View, from: Float = 0.6f) {
        if (!enabled) return
        view.scaleX = from
        view.scaleY = from
        spring(view, DynamicAnimation.SCALE_X, 1f, stiffness = 500f, damping = 0.4f)
        spring(view, DynamicAnimation.SCALE_Y, 1f, stiffness = 500f, damping = 0.4f)
    }
}
