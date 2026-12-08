package house.homehub.telly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View

/**
 * What's on screen when nothing plays (off air, loading, homehub out of reach): a
 * quiet test card. Muted colour bars on a rounded panel, the message under them, and the
 * channel. Drawn once per change; nothing moves.
 */
class TestCard(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val sp = spUnit(resources)
    private val ground = Themes.color(context, R.attr.tellyGround)
    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Themes.color(context, R.attr.tellyCell) }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val headline = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Themes.color(context, R.attr.tellyText); textSize = Type.LARGE * sp; textAlign = Paint.Align.CENTER
    }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Themes.color(context, R.attr.tellyTextDim); textSize = Type.BODY * sp; textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val clip = Path()

    var text: CharSequence = ""
        set(value) { field = value; invalidate() }
    var detail: CharSequence = ""
        set(value) { field = value; invalidate() }

    fun setFonts(regular: Typeface, bold: Typeface) {
        headline.typeface = bold
        small.typeface = regular
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(ground)
        // Full size on the screen; scaled down to fit a small box (the guide's preview).
        val scale = minOf(1f, width * 0.85f / (560 * dp), height * 0.85f / (262 * dp))
        canvas.save()
        canvas.scale(scale, scale, width / 2f, height / 2f)
        val w = 560 * dp
        val barsH = 150 * dp
        val textH = 112 * dp
        val left = (width - w) / 2
        val top = (height - barsH - textH) / 2
        val radius = Corner.LARGE * dp
        rect.set(left, top, left + w, top + barsH + textH)
        canvas.drawRoundRect(rect, radius, radius, panel)
        // The bars, clipped to the panel's rounded top.
        canvas.save()
        clip.reset()
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.clipPath(clip)
        val each = w / BARS.size
        for ((i, color) in BARS.withIndex()) {
            bar.color = color
            canvas.drawRect(left + i * each, top, left + (i + 1) * each + 1, top + barsH, bar)
        }
        canvas.restore()
        val mid = width / 2f
        val line = TextUtils.ellipsize(text, headline, w - 2 * Space.XL * dp, TextUtils.TruncateAt.END)
        canvas.drawText(line, 0, line.length, mid, top + barsH + 50 * dp, headline)
        val sub = TextUtils.ellipsize(detail, small, w - 2 * Space.XL * dp, TextUtils.TruncateAt.END)
        canvas.drawText(sub, 0, sub.length, mid, top + barsH + 84 * dp, small)
        canvas.restore()
    }

    private companion object {
        /** A test card's bars, softened to sit in a dark room. */
        val BARS = intArrayOf(
            0xFF9C9C9C.toInt(), 0xFFA8A24C.toInt(), 0xFF4D9EA0.toInt(), 0xFF4F9452.toInt(),
            0xFF94508F.toInt(), 0xFF9A4D4F.toInt(), 0xFF4F5498.toInt(),
        )
    }
}
