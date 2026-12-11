package app.volna

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal class GuidePreview(
    context: Context, screen: String, detail: String, label: String, style: Style,
    accent: Int, ink: Int, panel: Int, private val motion: () -> Boolean,
    private val typing: Boolean, next: () -> Unit
) : LinearLayout(context) {
    enum class Style { ACTION, POWER, COMPOSE, MESSAGE }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private val detailText = TextView(context)
    private val completeDetail = detail
    private var rippleFraction = 0f
    private val finger = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path().apply {
            moveTo(10f, 19f); lineTo(10f, 6f); quadTo(12f, 1f, 15f, 6f)
            lineTo(15f, 14f); lineTo(24f, 16f); quadTo(28f, 17f, 26f, 23f)
            lineTo(23f, 31f); lineTo(13f, 31f); lineTo(5f, 21f)
            quadTo(3f, 16f, 7f, 16f); close()
        }
        override fun onDraw(canvas: Canvas) {
            val scale = width / 34f
            canvas.save()
            canvas.scale(scale, scale)
            if (rippleFraction > 0f && rippleFraction < 1f) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f
                paint.color = accent
                paint.alpha = (220 * (1f - rippleFraction)).toInt()
                canvas.drawCircle(12f, 6f, 3f + 9f * rippleFraction, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.7f
            paint.color = Color.rgb(38, 51, 77)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
    }
    private var player: ValueAnimator? = null
    private var played = false

    init {
        orientation = VERTICAL
        background = rounded(panel, 18)
        setPadding(dp(16), dp(14), dp(16), dp(8))
        addView(TextView(context).apply {
            text = screen
            setTextColor(ink)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        detailText.text = detail
        detailText.setTextColor(ink)
        detailText.textSize = 15f
        detailText.setPadding(0, dp(12), 0, dp(14))
        if (style == Style.MESSAGE || style == Style.COMPOSE) {
            val bubble = style == Style.MESSAGE
            detailText.setTextColor(Color.rgb(29, 55, 62))
            detailText.background = rounded(if (bubble) Color.rgb(218, 243, 206) else Color.WHITE, 16)
            detailText.setPadding(dp(13), dp(9), dp(13), dp(9))
            addView(detailText, LayoutParams(if (bubble) -2 else -1, -2).apply {
                gravity = Gravity.END
                topMargin = dp(14)
                bottomMargin = dp(10)
            })
        } else {
            addView(detailText)
        }
        val target = FrameLayout(context)
        val button = android.widget.Button(context).apply {
            text = label
            isAllCaps = false
            background = rounded(accent, 14)
            setTextColor(Color.WHITE)
            minHeight = dp(48)
            setOnClickListener { next() }
        }
        val roundTarget = style == Style.POWER || style == Style.COMPOSE
        val size = dp(if (style == Style.POWER) 80 else 52)
        if (roundTarget) {
            val image = android.widget.ImageButton(context).apply {
                contentDescription = label
                val power = style == Style.POWER
                setImageResource(if (power) R.drawable.ic_power else R.drawable.ic_send)
                setColorFilter(if (power) accent else Color.WHITE)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = rounded(if (power) Color.WHITE else accent, 60)
                setOnClickListener { next() }
            }
            val align = if (style == Style.POWER) Gravity.CENTER_HORIZONTAL else Gravity.END
            target.addView(image, FrameLayout.LayoutParams(size, size, align).apply { bottomMargin = dp(22) })
        } else {
            target.addView(button, FrameLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })
        }
        finger.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val align = if (style == Style.POWER) Gravity.CENTER_HORIZONTAL else Gravity.END
        target.addView(finger, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or align).apply {
            if (style == Style.POWER) leftMargin = dp(12)
            else marginEnd = dp(if (roundTarget) 4 else 20)
        })
        addView(target)
    }

    private fun settle() {
        player?.cancel()
        player = null
        rippleFraction = 0f
        finger.invalidate()
        finger.translationY = 0f
        detailText.text = completeDetail
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused) { settle(); return }
        if (played || !motion()) return
        played = true
        player = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2200
            addUpdateListener {
                val t = it.animatedFraction
                rippleFraction = ((t - 0.47f) / 0.38f).coerceIn(0f, 1f)
                finger.invalidate()
                finger.translationY = dp(12) * (1f - t) - dp(7) * kotlin.math.sin(t * Math.PI).toFloat()
                if (typing) {
                    val count = (completeDetail.length * (t * 1.7f).coerceAtMost(1f)).toInt()
                    if (detailText.length() != count) detailText.text = completeDetail.take(count)
                }
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        settle()
        super.onDetachedFromWindow()
    }
}
