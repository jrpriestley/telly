package house.homehub.telly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * The banner's line through the programme: the part watched filled, a dot where the TV
 * is, and a tick at the live point. Watching live, the dot sits on the live point in
 * its colour.
 */
class ProgressLine(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Themes.color(context, R.attr.tellyText) }
    private val live = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Themes.color(context, R.attr.tellyAccent) }
    private var at = 0f
    private var livePoint = -1f
    private var isLive = false

    /** [at] and [livePoint] are fractions of the programme (livePoint < 0: none). */
    fun set(at: Float, livePoint: Float, isLive: Boolean = false) {
        val l = if (livePoint in 0f..1f) livePoint else -1f
        val a = if (isLive && l >= 0f) l else at.coerceIn(0f, 1f)
        if (a != this.at || l != this.livePoint || isLive != this.isLive) {
            this.at = a
            this.livePoint = l
            this.isLive = isLive
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val mid = h / 2
        val line = h * 0.28f
        val dot = h * 0.42f
        val left = dot // room for the dot at either end
        val w = width - 2 * dot
        canvas.drawRoundRect(left, mid - line / 2, left + w, mid + line / 2, line, line, track)
        canvas.drawRoundRect(left, mid - line / 2, left + w * at, mid + line / 2, line, line, fill)
        val onLive = isLive && livePoint >= 0f
        if (livePoint >= 0f && !onLive) {
            val x = left + w * livePoint
            canvas.drawRect(x - h * 0.08f, 0f, x + h * 0.08f, h, live)
        }
        canvas.drawCircle(left + w * at, mid, dot, if (onLive) live else fill)
    }
}
