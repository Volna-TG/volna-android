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
    private val flakes = Random(127).let { random ->
        FloatArray(14 * 4) { index ->
            val value = random.nextFloat()
            when (index % 4) {
                2 -> 0.75f + value * 1.25f
                3 -> 7f + value * 10f
                else -> value
            }
        }
    }
    private var appearingSince = 0L
    private var enabled = false
    private var framePending = false
    private val nextFrame = Runnable {
        framePending = false
        invalidate()
    }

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

    fun elapsedMillis(): Long = if (appearingSince == 0L) clock.elapsed
        else clock.elapsed + (SystemClock.uptimeMillis() - appearingSince)

    private fun pauseClock() {
        if (framePending) {
            removeCallbacks(nextFrame)
            framePending = false
        }
        clock.elapsed = elapsedMillis()
        appearingSince = 0
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (clock.finished || !enabled || !hasWindowFocus() || windowVisibility != VISIBLE || width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()
        if (appearingSince == 0L) appearingSince = now
        val elapsed = clock.elapsed + now - appearingSince
        if (elapsed >= 12_000L) {
            pauseClock()
            return
        }
        val seconds = elapsed / 1000f
        val fade = minOf(1f, elapsed / 650f, (12_000L - elapsed) / 1700f)
        for (i in flakes.indices step 4) {
            val size = flakes[i + 2]
            val radius = size * density
            val y = (flakes[i + 1] * height + seconds * flakes[i + 3] * density) % height
            val x = flakes[i] * width + seconds * size * density
            paint.alpha = (fade * (66 + size * 25)).toInt()
            canvas.drawCircle(x % width, y, radius, paint)
        }
        requestFrame()
    }

    private fun requestFrame() {
        if (!framePending) framePending = postDelayed(nextFrame, 64L)
    }
}
