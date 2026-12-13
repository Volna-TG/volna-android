package app.volna

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.TextView

internal enum class GuideStep(val title: String, val hint: String) {
    POWER("Включите прокси", "Нажмите кнопку питания на главном экране «Волны»."),
    OPEN("Перейдите в Telegram", "Нажмите «Открыть Telegram». «Волна» передаст приложению адрес и пароль прокси."),
    PROXY("Подтвердите подключение", "Подтвердите прокси в Telegram. Если он уже добавлен, нажмите «Далее»."),
    SEND("Попробуйте отправить", "Нажмите стрелку рядом с сообщением. Это учебный чат, сообщение никуда не уйдёт."),
    SENT("Сообщение отправлено", "Одна галочка — сообщение в облаке Telegram. Нажмите на сообщение, чтобы увидеть, как выглядит прочитанное."),
    READ("Сообщение прочитано", "В личном чате две галочки означают, что собеседник открыл переписку и прочитал сообщение."),
    PROFILE("Откройте список", "На главном экране «Волны» нажмите карточку «Профиль». Название профиля у вас может отличаться."),
    ADD("Добавьте профиль", "Под списком профилей нажмите «Добавить профиль»."),
    IMPORT("Вставьте ссылку", "Вставьте ссылку VLESS, Hysteria 2 или HTTPS-подписку и нажмите «Импортировать».")
}

internal class Lesson(val importing: Boolean, start: Int = 0) {
    private val steps = if (importing) arrayOf(GuideStep.PROFILE, GuideStep.ADD, GuideStep.IMPORT)
        else arrayOf(GuideStep.POWER, GuideStep.OPEN, GuideStep.PROXY, GuideStep.SEND, GuideStep.SENT, GuideStep.READ)
    val size get() = steps.size
    var index = start.coerceIn(0, steps.lastIndex)
        private set
    val current get() = steps[index]
    val last get() = index == steps.lastIndex
    fun move(forward: Boolean): Boolean {
        val position = index + if (forward) 1 else -1
        if (position !in steps.indices) return false
        index = position
        return true
    }
}

internal class GuideInput(context: Context, value: String) : TextView(context) {
    private var count = value.length
    init {
        text = value
        textDirection = TEXT_DIRECTION_LTR
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    fun reveal(fraction: Float) {
        val next = (fraction.coerceIn(0f, 1f) * text.length).toInt()
        if (next != count) {
            count = next
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val line = layout
        if (line == null || count >= text.length) return super.onDraw(canvas)
        canvas.save()
        canvas.clipRect(0f, 0f, compoundPaddingLeft + line.getPrimaryHorizontal(count), height.toFloat())
        super.onDraw(canvas)
        canvas.restore()
    }
}

internal class GuidePreview(
    context: Context,
    scene: View,
    private val target: View,
    private val input: GuideInput?,
    private val motion: () -> Boolean
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val bounds = Rect()
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val hand = Path().apply {
        moveTo(-3f, 14f)
        lineTo(-3f, 2f)
        cubicTo(-3f, -2f, 3f, -2f, 3f, 2f)
        lineTo(3f, 10f)
        quadTo(7f, 8f, 9f, 12f)
        quadTo(13f, 10f, 15f, 14f)
        quadTo(21f, 13f, 20f, 19f)
        lineTo(18f, 27f)
        quadTo(17f, 31f, 14f, 31f)
        lineTo(3f, 31f)
        quadTo(1f, 31f, -1f, 28f)
        lineTo(-10f, 17f)
        cubicTo(-13f, 13f, -9f, 10f, -6f, 12f)
        close()
    }
    private var time = 1f
    private var player: ValueAnimator? = null
    private var pending = true

    init {
        addView(scene, LayoutParams(-1, -2))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        target.getDrawingRect(bounds)
        offsetDescendantRectToMyCoords(target, bounds)
        playIfReady()
    }

    fun replay() {
        player?.cancel()
        pending = true
        playIfReady()
    }

    private fun playIfReady() {
        if (!pending || bounds.isEmpty || !isAttachedToWindow || !hasWindowFocus() || !isShown || windowVisibility != VISIBLE) return
        pending = false
        if (!motion()) {
            stop()
            return
        }
        player?.let {
            it.start()
            return
        }
        val typing = if (input == null) 0f else 1250f
        val playback = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (typing + 2550f).toLong()
            interpolator = LinearInterpolator()
            addUpdateListener {
                val elapsed = it.animatedFraction * it.duration
                input?.reveal((elapsed - 150f) / 1100f)
                val next = ((elapsed - typing) / 2550f).coerceIn(0f, 1f)
                if (next != time) {
                    time = next
                    invalidate()
                }
            }
        }
        player = playback
        playback.start()
    }

    private fun stop() {
        player?.cancel()
        player = null
        time = 1f
        input?.reveal(1f)
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) playIfReady() else stop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) playIfReady() else stop()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (time <= 0f || time >= 1f || bounds.isEmpty) return
        val alpha = (255f * minOf(1f, time * 6f, (1f - time) * 5f)).toInt()
        val approach = (1f - time / 0.43f).coerceAtLeast(0f)
        val pulse = ((time - 0.43f) / 0.42f).coerceIn(0f, 1f)
        canvas.save()
        canvas.translate(bounds.exactCenterX(), bounds.exactCenterY() + minOf(9f * density, bounds.height() * 0.15f))
        canvas.scale(density, density)
        if (pulse > 0f && pulse < 1f) {
            brush.style = Paint.Style.STROKE
            brush.strokeWidth = 3.5f
            brush.color = 0xff285ce8.toInt()
            brush.alpha = (alpha * (1f - pulse)).toInt()
            canvas.drawCircle(0f, 0f, 5f + pulse * 17f, brush)
            brush.strokeWidth = 1.8f
            brush.color = Color.WHITE
            brush.alpha = (alpha * (1f - pulse)).toInt()
            canvas.drawCircle(0f, 0f, 5f + pulse * 17f, brush)
        }
        canvas.translate(16f * approach * approach, 9f * approach)
        canvas.rotate(-16f)
        val scale = 1f - 0.13f * (1f - kotlin.math.abs(time - 0.45f) * 9f).coerceAtLeast(0f)
        canvas.scale(scale, scale)
        brush.style = Paint.Style.FILL
        brush.color = Color.WHITE
        brush.alpha = alpha
        canvas.drawPath(hand, brush)
        brush.style = Paint.Style.STROKE
        brush.strokeWidth = 1.6f
        brush.color = 0xff172844.toInt()
        brush.alpha = alpha
        canvas.drawPath(hand, brush)
        canvas.restore()
    }
}
