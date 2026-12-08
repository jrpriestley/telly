package house.homehub.telly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.widget.ScrollView

/** A ScrollView with telly's thin scroll bar on the right while its content runs past it. */
class BarScrollView(context: Context) : ScrollView(context) {
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val text = Themes.color(context, R.attr.tellyText)
    private val dim = Themes.color(context, R.attr.tellyTextDim)

    init {
        isVerticalScrollBarEnabled = false
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val content = getChildAt(0)?.height?.toFloat() ?: return
        val view = height.toFloat()
        if (content <= view + 1) return
        val w = Stroke.LINE * dp * 2
        val x = scrollX + width - Space.S * dp
        val top = scrollY.toFloat()
        paint.color = dim
        paint.alpha = 60
        rect.set(x - w / 2, top, x + w / 2, top + view)
        canvas.drawRoundRect(rect, w, w, paint)
        val length = (view * view / content).coerceAtLeast(Space.XL * dp)
        val y = top + (view - length) * (scrollY / (content - view)).coerceIn(0f, 1f)
        paint.color = text
        paint.alpha = 200
        rect.set(x - w / 2, y, x + w / 2, y + length)
        canvas.drawRoundRect(rect, w, w, paint)
    }
}
