package house.homehub.telly

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.random.Random

/** Art for a live channel, which has none: soft fields of colour and ribbons in its own hue. */
object Abstract {
    const val PREFIX = "live:"

    fun isArt(title: String) = title.startsWith(PREFIX)

    /** [title]'s ("live:<number>") picture, [width] px wide and 16:9. */
    fun draw(title: String, width: Int): Bitmap {
        val number = title.removePrefix(PREFIX).toIntOrNull() ?: 0
        val w = width.coerceAtLeast(16)
        val h = w * 9 / 16
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(b)
        val r = Random(number * 7919 + 3)
        val hue = (number * GOLDEN_ANGLE) % 360f
        fun colour(turn: Float, s: Float, v: Float, a: Int) =
            Color.HSVToColor(a, floatArrayOf((hue + turn + 360f) % 360f, s, v))
        canvas.drawColor(colour(0f, 0.55f, 0.13f, 255))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        for ((turn, a) in listOf(0f to 170, 38f to 140, -46f to 120, 160f to 60)) {
            val x = w * r.nextFloat()
            val y = h * r.nextFloat()
            val radius = w * (0.45f + r.nextFloat() * 0.4f)
            paint.shader = RadialGradient(x, y, radius, colour(turn, 0.7f, 0.75f, a),
                colour(turn, 0.7f, 0.75f, 0), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        repeat(3) { i ->
            val y0 = h * (0.2f + r.nextFloat() * 0.6f)
            val path = Path().apply {
                moveTo(-w * 0.1f, y0)
                cubicTo(w * 0.3f, y0 + h * (r.nextFloat() - 0.5f), w * 0.7f, y0 + h * (r.nextFloat() - 0.5f),
                    w * 1.1f, h * (0.2f + r.nextFloat() * 0.6f))
            }
            paint.strokeWidth = w * (0.02f + r.nextFloat() * 0.05f)
            paint.shader = LinearGradient(0f, 0f, w.toFloat(), 0f,
                intArrayOf(colour(20f * i, 0.4f, 1f, 0), colour(20f * i, 0.4f, 1f, 70), colour(20f * i, 0.4f, 1f, 0)),
                null, Shader.TileMode.CLAMP)
            canvas.drawPath(path, paint)
        }
        return b
    }

    private const val GOLDEN_ANGLE = 137.508f // each channel's hue far from the one before
}
