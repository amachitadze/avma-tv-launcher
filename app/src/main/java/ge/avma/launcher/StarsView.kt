package ge.avma.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Background of softly twinkling stars. Cheap: ~140 circles, redrawn ~12 times a second. */
class StarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private class Star(val x: Float, val y: Float, val r: Float, val phase: Float, val speed: Float, val base: Int)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEEEDFE.toInt() }
    private var stars: List<Star> = emptyList()
    private var running = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val rnd = Random(1987)
        val d = resources.displayMetrics.density
        stars = List(140) {
            Star(
                x = rnd.nextFloat() * w,
                // denser at the top, thinner near the app row
                y = (rnd.nextFloat() * rnd.nextFloat()) * h * 0.95f,
                r = (0.6f + rnd.nextFloat() * 1.4f) * d,
                phase = rnd.nextFloat() * 2f * PI.toFloat(),
                speed = 0.4f + rnd.nextFloat() * 1.2f,
                base = 90 + rnd.nextInt(120),
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t = System.currentTimeMillis() / 1000f
        for (s in stars) {
            val tw = (sin(t * s.speed + s.phase) + 1f) / 2f // 0..1
            paint.alpha = (s.base * (0.45f + 0.55f * tw)).toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.r, paint)
        }
        if (running) postInvalidateDelayed(80)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        running = visibility == VISIBLE
        if (running) invalidate()
    }
}
