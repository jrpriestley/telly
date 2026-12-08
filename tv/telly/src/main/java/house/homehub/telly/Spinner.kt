package house.homehub.telly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/** A turning arc in the accent: tuning or buffering. Redraws only while shown. */
class Spinner(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Themes.color(context, R.attr.tellyAccent)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val track = Paint(arc).apply { alpha = 50 }
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        val stroke = width * 0.09f
        arc.strokeWidth = stroke
        track.strokeWidth = stroke
        box.set(stroke, stroke, width - stroke, height - stroke)
        canvas.drawOval(box, track)
        val turn = (SystemClock.uptimeMillis() % 900) / 900f * 360f
        canvas.drawArc(box, turn, 100f, false, arc)
        if (isShown) postInvalidateOnAnimation()
    }
}
