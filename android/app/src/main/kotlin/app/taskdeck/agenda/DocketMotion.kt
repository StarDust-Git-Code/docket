package app.taskdeck.agenda

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator

/** Animates only the local action that supplied a motion request. */
internal class DocketMotion(private val root: ViewGroup, private val distance: Float) {
    data class RowChange(
        val previous: Map<String, Int>,
        val entering: Set<String>,
        val outgoing: BitmapDrawable?,
    )

    private val ease = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val running = mutableSetOf<View>()
    private var fading: BitmapDrawable? = null
    private var fade: ValueAnimator? = null
    private var generation = 0

    fun capture(rows: Map<String, View>, entering: Set<String>, exiting: String? = null): RowChange? {
        if (!ValueAnimator.areAnimatorsEnabled() || !root.isLaidOut) return null
        val clipping = Rect()
        val view = rows[exiting]
        val ghost = if (view != null && view.width > 0 && view.height > 0 &&
            view.getLocalVisibleRect(clipping) && clipping.top == 0 && clipping.bottom == view.height) {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val child = IntArray(2).also(view::getLocationInWindow)
            val parent = IntArray(2).also(root::getLocationInWindow)
            BitmapDrawable(root.resources, bitmap).apply {
                setBounds(child[0] - parent[0], child[1] - parent[1],
                    child[0] - parent[0] + view.width, child[1] - parent[1] + view.height)
            }
        } else null
        return RowChange(rows.mapValues { location(it.value) }, entering, ghost)
    }

    fun settle() {
        generation++
        running.toList().forEach { view ->
            view.animate().cancel()
            view.alpha = 1f
            view.translationY = 0f
        }
        running.clear()
        fade?.cancel()
        fade = null
        fading?.let(root.overlay::remove)
        fading = null
    }

    fun rows(change: RowChange, current: Map<String, View>) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val ticket = generation
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                if (ticket != generation || !ValueAnimator.areAnimatorsEnabled()) return true
                current.forEach { (id, view) ->
                    val before = change.previous[id]
                    if (before != null) {
                        val offset = (before - location(view)).toFloat()
                        if (offset != 0f) animate(view, 1f, offset, 210)
                    } else if (id in change.entering) animate(view, 0.35f, distance, 200)
                }
                change.outgoing?.let(::fadeOutgoing)
                return true
            }
        })
    }

    fun enter(view: View, duration: Long = 180) {
        if (ValueAnimator.areAnimatorsEnabled()) animate(view, 0.45f, distance, duration)
    }

    private fun animate(view: View, alpha: Float, y: Float, duration: Long) {
        running.add(view)
        view.alpha = alpha
        view.translationY = y
        view.animate().alpha(1f).translationY(0f).setDuration(duration).setInterpolator(ease)
            .withEndAction { running.remove(view) }.start()
    }

    private fun fadeOutgoing(drawable: BitmapDrawable) {
        fading = drawable
        root.overlay.add(drawable)
        fade = ValueAnimator.ofInt(255, 0).apply {
            duration = 145
            interpolator = ease
            addUpdateListener {
                drawable.alpha = it.animatedValue as Int
                if (it.animatedFraction >= 1f) {
                    root.overlay.remove(drawable)
                    if (fading == drawable) fading = null
                }
            }
            start()
        }
    }

    private fun location(view: View): Int = IntArray(2).also(view::getLocationInWindow)[1]
}
