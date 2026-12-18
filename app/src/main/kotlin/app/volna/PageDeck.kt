package app.volna

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.roundToLong

internal class RoutePage(context: Context, val index: Int, private var pendingOffset: Int) : ScrollView(context) {
    val offset get() = if (pendingOffset > 0) pendingOffset else scrollY

    init {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (pendingOffset > 0 && height > 0) {
            scrollTo(0, pendingOffset)
            pendingOffset = 0
        }
    }
}

internal class TabStrip(context: Context, fill: Int) : LinearLayout(context) {
    private val indicator = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val radius = 17f * resources.displayMetrics.density
    var position = 0f
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val start = getChildAt(0)
        val end = getChildAt(1)
        val left = start.left + (end.left - start.left) * position
        val right = start.right + (end.right - start.right) * position
        canvas.drawRoundRect(left, paddingTop.toFloat(), right, (height - paddingBottom).toFloat(),
            radius, radius, indicator)
    }
}

internal class PageDeck(context: Context, private val tabs: TabStrip, private val onSettled: (Int) -> Unit) :
    FrameLayout(context) {
    private val easing = PathInterpolator(0.25f, 0.06f, 0.15f, 1f)
    private var slide: ValueAnimator? = null

    fun existing(index: Int): RoutePage? {
        for (i in 0 until childCount) {
            val child = getChildAt(i) as RoutePage
            if (child.index == index) return child
        }
        return null
    }

    fun show(target: RoutePage, animate: Boolean) {
        val old = slide
        slide = null
        old?.cancel()
        if (target.parent == null) addView(target, LayoutParams(-1, -1))
        for (i in 0 until childCount) {
            val child = getChildAt(i) as RoutePage
            val active = child === target
            child.importantForAccessibility = if (active) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            child.descendantFocusability = if (active) FOCUS_AFTER_DESCENDANTS else FOCUS_BLOCK_DESCENDANTS
            if (!active && child.hasFocus()) child.clearFocus()
        }
        for (i in 0 until tabs.childCount) tabs.getChildAt(i).isSelected = i == target.index
        val from = tabs.position
        val to = target.index.toFloat()
        if (!animate || width == 0 || from == to) {
            settle(target)
            return
        }
        place(from)
        val animator = ValueAnimator.ofFloat(from, to).apply {
            duration = (270f * abs(to - from)).roundToLong().coerceAtLeast(95L)
            interpolator = easing
            addUpdateListener { place(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animation === slide) {
                        slide = null
                        settle(target)
                    }
                }
            })
        }
        slide = animator
        animator.start()
    }

    private fun place(position: Float) {
        tabs.position = position
        val span = if (layoutDirection == LAYOUT_DIRECTION_RTL) -width else width
        for (i in 0 until childCount) {
            val child = getChildAt(i) as RoutePage
            child.translationX = (child.index - position) * span
        }
    }

    private fun settle(target: RoutePage) {
        for (i in childCount - 1 downTo 0) {
            if (getChildAt(i) !== target) removeViewAt(i)
        }
        place(target.index.toFloat())
        onSettled(target.index)
    }

    fun finish() { slide?.end() }

    override fun onInterceptTouchEvent(event: MotionEvent) = slide != null || super.onInterceptTouchEvent(event)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (slide != null) place(tabs.position)
    }
}
