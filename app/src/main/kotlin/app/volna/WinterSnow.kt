package app.volna

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.widget.LinearLayout
import java.util.Calendar
import kotlin.random.Random

internal fun winterEnabled(context: Context): Boolean {
    val preferences = Prefs.get(context)
    if (!preferences.getBoolean("winter", true)) return false
    if (preferences.getBoolean("winter_always", false)) return true
    val today = Calendar.getInstance()
    val month = today.get(Calendar.MONTH)
    val day = today.get(Calendar.DAY_OF_MONTH)
    return (month == Calendar.NOVEMBER && day >= 29) || month == Calendar.DECEMBER ||
        month == Calendar.JANUARY || month == Calendar.FEBRUARY
}

internal class WinterSnow(context: Context, color: Int, private val clock: Clock) : LinearLayout(context) {
    class Clock {
        var elapsed = 0L
        val finished get() = elapsed >= 12_000L
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val density = resources.displayMetrics.density
    private val random = Random(127)
    private val flakes = Array(14) {
        Flake(random.nextFloat(), random.nextFloat(), 0.75f + random.nextFloat() * 1.25f,
            7f + random.nextFloat() * 10f)
    }
    private var appearingSince = 0L
    private var enabled = false

    private class Flake(val x: Float, val phase: Float, val radius: Float, val speed: Float)

    init {
        setWillNotDraw(false)
    }

    fun setPlaying(play: Boolean) {
        if (enabled == play) return
        enabled = play
        if (!play) pauseClock()
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) pauseClock()
        invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate() else pauseClock()
    }

    override fun onDetachedFromWindow() {
        pauseClock()
        super.onDetachedFromWindow()
    }

    private fun pauseClock() {
        if (appearingSince != 0L) clock.elapsed += SystemClock.uptimeMillis() - appearingSince
        appearingSince = 0
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (clock.finished || !enabled || !hasWindowFocus() || windowVisibility != VISIBLE || width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()
        if (appearingSince == 0L) appearingSince = now
        val elapsed = clock.elapsed + now - appearingSince
        if (elapsed >= 12_000L) return
        val seconds = elapsed / 1000f
        val fade = minOf(1f, elapsed / 650f, (12_000L - elapsed) / 1700f)
        for (flake in flakes) {
            val radius = flake.radius * density
            val y = (flake.phase * height + seconds * flake.speed * density) % height
            val x = flake.x * width + seconds * flake.radius * density
            paint.alpha = (fade * (66 + flake.radius * 25)).toInt()
            canvas.drawCircle(x % width, y, radius, paint)
        }
        postInvalidateDelayed(64L)
    }
}
