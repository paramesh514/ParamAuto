package com.parampilot.auto

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.annotation.MainThread
import java.util.WeakHashMap

/**
 * ParamAuto motion system (wow 2/10 fix, 2026-12-31).
 * Material 3 tokens + Android for Cars: driving = informative
 * micro only, no decoration (SA-1), tap feedback <250ms.
 * Transform/alpha only. Reduced motion via animator scale.
 * Callers pass explicit [Mode]; no conflicting defaults.
 */
object Motion {
    const val MICRO_MS = 150L
    const val SHORT_MS = 200L
    const val MEDIUM_MS = 300L
    const val SCREEN_MS = 400L
    const val STAGGER_MS = 40L
    const val MAX_STAGGER_CHILDREN = 8
    private const val DIALOG_RISE_DP = 24f
    private const val SCREEN_RISE_DP = 16f
    private const val DIALOG_SCALE = 0.98f
    private const val PRESS_SCALE = 0.97f
    private const val FOCUS_SCALE = 1.02f

    // Lazy: pure policy below stays JVM-unit-testable.
    private val emphasizedDecelerate by lazy {
        PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    }
    private val standard by lazy { PathInterpolator(0.2f, 0f, 0f, 1f) }

    enum class Mode { PARKED, DRIVING }

    fun durationMs(baseMs: Long, mode: Mode, reducedMotion: Boolean): Long {
        val safe = baseMs.coerceAtLeast(0L)
        return when {
            reducedMotion -> 0L
            mode == Mode.DRIVING -> minOf(safe, MICRO_MS)
            else -> safe
        }
    }

    fun staggerDelayMs(index: Int, mode: Mode, reducedMotion: Boolean): Long =
        if (reducedMotion || mode == Mode.DRIVING) 0L
        else index.coerceIn(0, MAX_STAGGER_CHILDREN - 1) * STAGGER_MS

    fun reducedMotion(): Boolean = !ValueAnimator.areAnimatorsEnabled()

    // Only views Motion touched, with resting alpha: cancel
    // never clobbers disabled/intentional alpha or allocates
    // animators on untouched children.
    // @MainThread-confined.
    private val restingAlpha = WeakHashMap<View, Float>()

    @MainThread
    private fun track(view: View) {
        if (!restingAlpha.containsKey(view)) restingAlpha[view] = view.alpha
    }

    @MainThread
    private fun View.resetTransforms(resting: Float = 1f) {
        animate().cancel()
        alpha = resting
        translationY = 0f
        scaleX = 1f
        scaleY = 1f
    }

    /** Cancel root + first-level stagger children, reset all:
     *  hide/re-entry can never leave controls invisible. */
    @MainThread
    fun cancelTree(root: View) {
        root.animate().cancel()
        root.translationY = 0f
        val touched = restingAlpha.keys.toList()
        for (view in touched) {
            var v: View? = view
            var inside = false
            while (v != null) {
                if (v === root) { inside = true; break }
                v = v.parent as? View
            }
            if (!inside) continue
            val resting = restingAlpha.remove(view) ?: continue
            view.resetTransforms(resting)
        }
    }

    private fun staggerTarget(group: ViewGroup): ViewGroup =
        (group.getChildAt(0) as? ViewGroup) ?: group

    /** Prepare before show(): no first-frame flash, no fight
     *  with system window animation. Pair with [startDialog]. */
    @MainThread
    fun prepareDialog(dialog: Dialog, mode: Mode) {
        if (dialog.isShowing) return
        dialog.create() // onCreate/window features before decor
        val decor = dialog.window?.decorView ?: return
        decor.resetTransforms()
        // Replace system window motion (enter+exit) with ours;
        // also under reduced motion, so nothing animates.
        dialog.window?.setWindowAnimations(0)
        if (durationMs(MEDIUM_MS, mode, reducedMotion()) == 0L) return
        decor.alpha = 0f
        decor.translationY = DIALOG_RISE_DP * decor.resources.displayMetrics.density
        decor.scaleX = DIALOG_SCALE
        decor.scaleY = DIALOG_SCALE
    }

    /** Rollback prepareDialog when show is aborted/fails. */
    @MainThread
    fun resetDialog(dialog: Dialog) {
        dialog.window?.decorView?.resetTransforms()
    }

    @MainThread
    fun startDialog(dialog: Dialog, mode: Mode) {
        val decor = dialog.window?.decorView ?: return
        if (!dialog.isShowing) {
            decor.resetTransforms()
            return
        }
        val dur = durationMs(MEDIUM_MS, mode, reducedMotion())
        if (dur == 0L) {
            decor.resetTransforms()
            return
        }
        decor.animate().alpha(1f).translationY(0f)
            .scaleX(1f).scaleY(1f).setDuration(dur)
            .setInterpolator(emphasizedDecelerate).start()
    }

    /** Parked screen: container translates only (no compound
     *  alpha), children stagger-fade. */
    @MainThread
    fun screenEnter(root: View, mode: Mode) {
        cancelTree(root)
        val reduced = reducedMotion()
        val dur = durationMs(SCREEN_MS, mode, reduced)
        if (dur == 0L) return
        root.translationY = SCREEN_RISE_DP * root.resources.displayMetrics.density
        root.animate().translationY(0f).setDuration(dur)
            .setInterpolator(emphasizedDecelerate).start()
        if (root is ViewGroup) staggerChildren(root, mode, reduced)
    }

    private fun staggerChildren(group: ViewGroup, mode: Mode, reduced: Boolean) {
        if (reduced || mode == Mode.DRIVING) return
        val fadeDur = durationMs(SHORT_MS, mode, reduced)
        if (fadeDur == 0L) return
        val column = staggerTarget(group)
        var visible = 0
        for (i in 0 until column.childCount) {
            if (visible >= MAX_STAGGER_CHILDREN) break
            val child = column.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE) continue
            val delay = staggerDelayMs(visible++, mode, reduced)
            track(child)
            val targetAlpha = restingAlpha[child] ?: 1f
            child.alpha = 0f
            child.animate().alpha(targetAlpha)
                .setStartDelay(delay).setDuration(fadeDur)
                .setInterpolator(emphasizedDecelerate)
                .withEndAction { restingAlpha.remove(child) }.start()
        }
    }

    /** Press feedback via StateListAnimator: pressed + focused (rotary/D-pad), no touch-listener clobber, honors
     *  animator scale, scroll pre-press delay respected. */
    @MainThread
    fun pressFeedback(view: View) {
        // Flat views only: never destroy elevation animator.
        if (view.stateListAnimator != null) return
        fun scale(to: Float) = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(view, View.SCALE_X, to),
                ObjectAnimator.ofFloat(view, View.SCALE_Y, to)
            )
            duration = MICRO_MS
            interpolator = standard
        }
        view.stateListAnimator = StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed), scale(PRESS_SCALE))
            addState(intArrayOf(android.R.attr.state_focused), scale(FOCUS_SCALE))
            addState(intArrayOf(), scale(1f))
        }
    }

    /** Informative state scale (alert icon), driving-safe. */
    @MainThread
    fun stateScale(view: View, target: Float, mode: Mode) {
        view.animate().cancel() // pre-frame toggle safety
        if (view.scaleX == target && view.scaleY == target) return
        val dur = durationMs(MICRO_MS, mode, reducedMotion())
        if (dur == 0L) {
            view.scaleX = target
            view.scaleY = target
            return
        }
        view.animate().scaleX(target).scaleY(target)
            .setDuration(dur).setInterpolator(standard).start()
    }
}
