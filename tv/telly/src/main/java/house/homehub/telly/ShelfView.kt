package house.homehub.telly

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/** The Library's titles as a grid of posters, a list, a cover flow or one large row. One view, drawn. */
class ShelfView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    enum class Layout(val label: String) { GRID("Grid"), LIST("List"), FLOW("Cover flow"), ROW("Large row") }

    var layout = Layout.GRID
        set(value) { field = value; arrange(); scroll = 0f; keepInView(); flowAt = flowTarget(focus); invalidate() }
    var titles: List<Shelved> = emptyList()
        private set
    var focus = 0
        private set
    /** Loads a poster [width] px wide; the view asks once per poster and size. */
    var loader: ((String, Int, (Bitmap?) -> Unit) -> Unit)? = null
    var onFocus: ((Int) -> Unit)? = null
    /** Once the first screenful's art is in (or it's taken too long): drawing starts then. */
    var onReady: (() -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val sp = spUnit(resources)
    private val accent = Themes.color(context, R.attr.tellyAccent)
    private val ground = Themes.color(context, R.attr.tellyGround)
    private val textColor = Themes.color(context, R.attr.tellyText)
    private val dim = Themes.color(context, R.attr.tellyTextDim)
    private val cellColor = Themes.color(context, R.attr.tellyCell)
    private val nowColor = Themes.color(context, R.attr.tellyCellNow)

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.BODY * sp; color = textColor }
    private val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.SMALL * sp; color = dim }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = Stroke.RING * dp; color = accent
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val art = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sideArt = Paint(art).apply { colorFilter = LightingColorFilter(0xFF8C8C8C.toInt(), 0) }
    private val mirror = Paint(art).apply { alpha = 70 }
    private val fade = Paint()
    private val rect = RectF()
    private val camera = Camera()
    private val matrix = Matrix()
    private val radius = Corner.SMALL * dp

    private val posters = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            val full = size > 90
            if (full && eldest != null) asked.remove(eldest.key)
            return full
        }
    }
    private val asked = HashSet<String>()

    private var scroll = 0f // grid and list: px scrolled down
    private var cells: List<Pair<Int, Int>> = emptyList() // per title: row, column
    private var headings: Map<Int, String> = emptyMap() // row -> the group heading over it
    private var breaks: List<Int> = emptyList() // titles that start a group
    private var waiting = false
    private var missing = 0
    private val giveUpWaiting = Runnable { ready() }
    private var flowAt = 0f
    private val flowing = ValueAnimator().apply {
        duration = 100
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            flowAt = it.animatedValue as Float
            invalidate()
        }
    }


    fun setFonts(regular: Typeface, bold: Typeface) {
        titlePaint.typeface = bold
        smallPaint.typeface = regular
        invalidate()
    }

    /** [hold]: draw nothing until the art on screen has loaded. */
    fun setTitles(list: List<Shelved>, keep: String? = null, hold: Boolean = false) {
        titles = list
        focus = list.indexOfFirst { it.id == keep }.coerceAtLeast(0)
        arrange()
        scroll = 0f
        flowAt = flowTarget(focus)
        keepInView()
        if (hold && list.isNotEmpty()) {
            waiting = true
            removeCallbacks(giveUpWaiting)
            postDelayed(giveUpWaiting, HOLD_MS)
        } else {
            ready()
        }
        invalidate()
        onFocus?.invoke(focus)
    }

    private fun ready() {
        removeCallbacks(giveUpWaiting)
        waiting = false
        invalidate()
        onReady?.invoke()
    }

    /** Rows and columns: each group starts a row, under its heading. */
    private fun arrange() {
        val placed = ArrayList<Pair<Int, Int>>(titles.size)
        val heads = HashMap<Int, String>()
        val starts = ArrayList<Int>()
        var row = 0
        var col = 0
        titles.forEachIndexed { i, t ->
            if (i > 0 && t.group != titles[i - 1].group) {
                if (col > 0) row++
                col = 0
                starts.add(i)
            }
            if (t.group.isNotEmpty() && (i == 0 || t.group != titles[i - 1].group)) heads[row] = t.group
            placed.add(row to col)
            col++
            if (col == columns) { col = 0; row++ }
        }
        cells = placed
        headings = heads
        breaks = starts
    }

    fun focused(): Shelved? = titles.getOrNull(focus)

    /** ◀ ▶; false at the edge, for the screen to handle. */
    /** The title after the focus, or before it at the end. */
    fun neighbour(): Shelved? = titles.getOrNull(focus + 1) ?: titles.getOrNull(focus - 1)

    fun moveAcross(step: Int): Boolean = when (layout) {
        Layout.GRID -> {
            val to = focus + step
            if (to in titles.indices && cells[to].first == cells[focus].first) go(to) else false
        }
        Layout.LIST -> false
        Layout.FLOW, Layout.ROW -> go(focus + step)
    }

    /** ▲ ▼; false past the top (to the bar above) or the bottom. */
    fun moveDown(step: Int): Boolean = when (layout) {
        Layout.GRID, Layout.LIST -> {
            val (row, col) = cells.getOrNull(focus) ?: return false
            val inRow = titles.indices.filter { cells[it].first == row + step }
            if (inRow.isEmpty()) false else go(inRow.lastOrNull { cells[it].second <= col } ?: inRow.first())
        }
        Layout.FLOW, Layout.ROW -> false
    }

    fun page(step: Int) {
        if (titles.isEmpty()) return
        val (row, col) = cells.getOrNull(focus) ?: return
        val target = row + step * visibleRows()
        val best = titles.indices.minByOrNull { abs(cells[it].first - target) * 100 + abs(cells[it].second - col) }
        best?.let { go(it) }
    }

    private fun go(to: Int): Boolean {
        if (to !in titles.indices) return false
        if (to == focus) return true
        focus = to
        if (layout == Layout.ROW) { // jumps: the ring and the row move together, at once
            flowing.cancel()
            flowAt = flowTarget(to)
            invalidate()
        } else if (layout == Layout.FLOW) {
            flowing.cancel()
            flowing.setFloatValues(flowAt, flowTarget(to))
            flowing.start()
        } else {
            keepInView()
            invalidate()
        }
        onFocus?.invoke(focus)
        return true
    }

    // Grid and list

    private val columns get() = if (layout == Layout.GRID) 7 else 1
    private val gap get() = Space.L * dp
    private val barRoom get() = Space.L * dp // the scroll bar's margin, on the right
    private val inner get() = width - barRoom
    private val posterWidth get() = (inner - gap * (columns - 1)) / columns
    private val noted get() = titles.any { it.note.isNotEmpty() }
    private val rowHeight get() = when (layout) {
        Layout.GRID -> posterWidth * 1.5f + (if (noted) 52 else 34) * dp
        else -> 104 * dp
    }
    private val rowGap get() = if (layout == Layout.GRID) gap else gap / 2
    private val headingHeight get() = 40 * dp

    private fun visibleRows() = max(1, ((height + rowGap) / (rowHeight + rowGap)).toInt())

    /** Where [row] starts, below the headings above it and its own. */
    private fun rowTop(row: Int): Float =
        row * (rowHeight + rowGap) + headings.keys.count { it <= row } * headingHeight

    private fun keepInView() {
        if (width == 0 || layout == Layout.FLOW || layout == Layout.ROW || titles.isEmpty()) return
        val row = cells.getOrNull(focus)?.first ?: return
        val top = rowTop(row) - (if (row in headings) headingHeight else 0f)
        val bottom = rowTop(row) + rowHeight
        if (top < scroll) scroll = top
        if (bottom > scroll + height) scroll = bottom - height
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        keepInView()
        flowAt = flowTarget(focus)
        val coverHeight = h * 0.62f
        val top = h * 0.42f + coverHeight / 2
        fade.shader = LinearGradient(0f, top, 0f, top + coverHeight * 0.45f,
            ground and 0x00FFFFFF, ground, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        if (titles.isEmpty()) return // still loading: the screen's spinner says so
        if (waiting) {
            // Asks for the art on screen without showing anything until it's all in.
            missing = 0
            val save = canvas.save()
            canvas.clipRect(0, 0, 0, 0)
            drawLayout(canvas)
            canvas.restoreToCount(save)
            if (missing == 0) ready()
            return
        }
        drawLayout(canvas)
        if (layout == Layout.GRID || layout == Layout.LIST) drawScroll(canvas)
    }

    /** A thin bar on the right when the titles run past the screen; the part on screen lit. */
    private fun drawScroll(canvas: Canvas) {
        val rows = cells.maxOfOrNull { it.first }?.let { it + 1 } ?: return
        val content = rowTop(rows - 1) + rowHeight
        if (content <= height + 1) return
        val view = height.toFloat()
        val x = width - barRoom / 2
        val w = Stroke.LINE * dp * 2
        barPaint.color = dim
        barPaint.alpha = 60
        rect.set(x - w / 2, 0f, x + w / 2, view)
        canvas.drawRoundRect(rect, w, w, barPaint)
        val length = (view * view / content).coerceAtLeast(Space.XL * dp)
        val y = (view - length) * (scroll / (content - view)).coerceIn(0f, 1f)
        barPaint.color = textColor
        barPaint.alpha = 200
        rect.set(x - w / 2, y, x + w / 2, y + length)
        canvas.drawRoundRect(rect, w, w, barPaint)
    }

    private fun drawLayout(canvas: Canvas) = when (layout) {
        Layout.GRID -> drawGrid(canvas)
        Layout.LIST -> drawList(canvas)
        Layout.FLOW -> drawFlow(canvas)
        Layout.ROW -> drawRow(canvas)
    }

    private fun drawHeadings(canvas: Canvas) {
        titlePaint.color = textColor
        for ((row, name) in headings) {
            val y = rowTop(row) - scroll
            if (y < 0 || y - headingHeight > height) continue
            canvas.drawText(name, 0f, y - Space.M * dp, titlePaint)
        }
    }

    private fun visible(i: Int): Float? {
        val y = rowTop(cells[i].first) - scroll
        return y.takeIf { it + rowHeight > 0 && it < height }
    }

    private fun drawGrid(canvas: Canvas) {
        val w = posterWidth
        val h = w * 1.5f
        val px = (w * 1.1f).roundToInt()
        drawHeadings(canvas)
        for (i in titles.indices) {
            val y = visible(i) ?: continue
            val x = cells[i].second * (w + gap)
            val t = titles[i]
            rect.set(x, y, x + w, y + h)
            drawPoster(canvas, t, px, rect, art)
            drawProgress(canvas, t, rect)
            if (i == focus) canvas.drawRoundRect(rect, radius, radius, ring)
            titlePaint.color = if (i == focus) textColor else dim
            titlePaint.textSize = Type.SMALL * sp
            canvas.drawText(fit(t.name, w, titlePaint), x, y + h + Space.XL * dp, titlePaint)
            if (t.note.isNotEmpty()) {
                smallPaint.color = dim
                smallPaint.textSize = Type.CAPTION * sp
                canvas.drawText(fit(t.note, w, smallPaint), x, y + h + (Space.XL + Space.L) * dp, smallPaint)
                smallPaint.textSize = Type.SMALL * sp
            }
        }
        titlePaint.textSize = Type.BODY * sp
    }

    private fun drawList(canvas: Canvas) {
        val h = rowHeight
        val pw = (h - Space.L * dp) / 1.5f
        val px = (pw * 1.1f).roundToInt()
        drawHeadings(canvas)
        for (i in titles.indices) {
            val y = visible(i) ?: continue
            val t = titles[i]
            rect.set(0f, y, inner, y + h)
            fill.color = if (i == focus) nowColor else cellColor
            canvas.drawRoundRect(rect, radius, radius, fill)
            if (i == focus) {
                fill.color = accent
                canvas.drawRect(0f, y, Space.XS * dp, y + h, fill)
            }
            rect.set(Space.L * dp, y + Space.S * dp, Space.L * dp + pw, y + h - Space.S * dp)
            drawPoster(canvas, t, px, rect, art)
            drawProgress(canvas, t, rect)
            val left = rect.right + Space.L * dp
            val room = inner - left - Space.L * dp
            titlePaint.color = textColor
            canvas.drawText(fit(t.name, room, titlePaint), left, y + 30 * dp, titlePaint)
            smallPaint.color = dim
            val kind = if (t.kind == "series") "Series" else "Movie"
            canvas.drawText(fit("$kind  ·  ${t.detail}", room, smallPaint), left, y + 54 * dp, smallPaint)
            canvas.drawText(fit(t.overview, room, smallPaint), left, y + 78 * dp, smallPaint)
        }
    }

    private fun drawFlow(canvas: Canvas) {
        val h = height * 0.62f
        val w = h / 1.5f
        val px = (w * 1.05f).roundToInt()
        val cx = width / 2f
        val cy = height * 0.42f
        val centre = flowAt.roundToInt()
        val at = slot(flowAt)
        // Far covers first, so nearer ones lie over them.
        for (reach in 7 downTo 0) {
            for (i in if (reach == 0) intArrayOf(centre) else intArrayOf(centre - reach, centre + reach)) {
                if (i !in titles.indices) continue
                val d = slot(i.toFloat()) - at
                val x = if (abs(d) < 1) d * w * 0.85f
                    else sign(d) * (w * 0.85f + (abs(d) - 1) * w * 0.3f)
                val turn = -(d.coerceIn(-1f, 1f)) * 55f
                drawCover(canvas, titles[i], px, w, h, cx + x, cy, turn, if (abs(d) < 0.5f) art else sideArt)
            }
        }
        canvas.drawRect(0f, cy + h / 2, width.toFloat(), height.toFloat(), fade)
        val t = titles.getOrNull(floor(flowAt + 0.5f).toInt()) ?: return
        rect.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        drawProgress(canvas, t, rect)
        if (t.group.isNotEmpty()) {
            smallPaint.color = dim
            canvas.drawText(t.group, cx - smallPaint.measureText(t.group) / 2, cy - h / 2 - Space.M * dp, smallPaint)
        }
        titlePaint.color = textColor
        val name = fit(t.name, width * 0.8f, titlePaint)
        canvas.drawText(name, cx - titlePaint.measureText(name) / 2, height - Space.EDGE * dp, titlePaint)
        val sub = fit(t.detail, width * 0.8f, smallPaint)
        smallPaint.color = dim
        canvas.drawText(sub, cx - smallPaint.measureText(sub) / 2, height - Space.S * dp, smallPaint)
    }

    // The large row: covers side by side at full height, scrolled so the focus stays in view.

    private val rowCoverHeight get() = (height - 100 * dp).coerceAtLeast(60 * dp)
    private val rowStep get() = rowCoverHeight / 1.5f + gap

    /** Cover flow: the focus. The large row: the first cover shown, so the focus sits second. */
    private fun flowTarget(to: Int): Float {
        if (layout != Layout.ROW || width == 0) return to.toFloat()
        val shown = (width / rowStep).toInt().coerceAtLeast(1)
        val last = (slot((titles.size - 1).toFloat()) - shown + 1).coerceAtLeast(0f)
        return (slot(to.toFloat()) - 1f).coerceIn(0f, last)
    }

    private fun drawRow(canvas: Canvas) {
        val h = rowCoverHeight
        val w = h / 1.5f
        val px = (w * 1.05f).roundToInt()
        val top = Space.EDGE * dp
        for (i in titles.indices) {
            val x = (slot(i.toFloat()) - flowAt) * rowStep
            if (x + w < 0) continue
            if (x > width) break
            val t = titles[i]
            rect.set(x, top, x + w, top + h)
            drawPoster(canvas, t, px, rect, if (i == focus) art else sideArt)
            drawProgress(canvas, t, rect)
        }
        val ringX = (slot(focus.toFloat()) - flowAt) * rowStep
        rect.set(ringX, top, ringX + w, top + h)
        canvas.drawRoundRect(rect, radius, radius, ring)
        // Each group's name over its covers, held at the left edge while they scroll past.
        smallPaint.color = dim
        val starts = listOf(0) + breaks
        for ((n, start) in starts.withIndex()) {
            val name = titles.getOrNull(start)?.group?.takeIf { it.isNotEmpty() } ?: continue
            val from = (slot(start.toFloat()) - flowAt) * rowStep
            val end = starts.getOrNull(n + 1)?.let { (slot(it.toFloat()) - flowAt) * rowStep - gap } ?: width.toFloat()
            val x = max(from, 0f).coerceAtMost(end - smallPaint.measureText(name) - gap)
            if (x + smallPaint.measureText(name) > 0 && x < width) canvas.drawText(name, x, top - Space.M * dp, smallPaint)
        }
        val t = titles.getOrNull(focus) ?: return
        val x = ((slot(focus.toFloat()) - flowAt) * rowStep).coerceIn(0f, max(0f, width - w))
        titlePaint.color = textColor
        canvas.drawText(fit(t.name, width - x, titlePaint), x, top + h + 30 * dp, titlePaint)
        smallPaint.color = dim
        canvas.drawText(fit(t.detail, width - x, smallPaint), x, top + h + 52 * dp, smallPaint)
    }

    /** A cover's place in the flow: each group after the first a little further along. */
    private fun slot(i: Float): Float = i + breaks.sumOf { b -> (i - (b - 1)).coerceIn(0f, 1f).toDouble() }.toFloat() * GROUP_GAP

    /** How far in: a bar along the art's bottom edge. */
    private fun drawProgress(canvas: Canvas, t: Shelved, box: RectF) {
        if (t.progress < 0f) return
        val h = 5 * dp
        fill.color = 0xB0000000.toInt()
        canvas.drawRect(box.left, box.bottom - h, box.right, box.bottom, fill)
        fill.color = accent
        canvas.drawRect(box.left, box.bottom - h, box.left + box.width() * t.progress.coerceIn(0f, 1f), box.bottom, fill)
    }

    private fun drawCover(canvas: Canvas, t: Shelved, px: Int, w: Float, h: Float,
                          x: Float, y: Float, turn: Float, paint: Paint) {
        val bitmap = poster(t, px)
        camera.save()
        camera.rotateY(turn)
        camera.getMatrix(matrix)
        camera.restore()
        val sx = w / (bitmap?.width ?: 1)
        val sy = h / (bitmap?.height ?: 1)
        val save = canvas.save()
        canvas.translate(x, y)
        canvas.concat(matrix)
        if (bitmap == null) {
            rect.set(-w / 2, -h / 2, w / 2, h / 2)
            fill.color = cellColor
            canvas.drawRect(rect, fill)
            titlePaint.color = dim
            canvas.drawText(fit(t.name, w - Space.L * dp, titlePaint), -w / 2 + Space.S * dp, 0f, titlePaint)
        } else {
            matrix.setScale(sx, sy)
            matrix.postTranslate(-w / 2, -h / 2)
            canvas.drawBitmap(bitmap, matrix, paint)
            matrix.setScale(sx, -sy)
            matrix.postTranslate(-w / 2, h * 1.5f + Space.HAIR * dp)
            canvas.drawBitmap(bitmap, matrix, mirror)
        }
        canvas.restoreToCount(save)
    }

    private fun drawPoster(canvas: Canvas, t: Shelved, px: Int, box: RectF, paint: Paint) {
        val bitmap = poster(t, px)
        if (bitmap == null) {
            fill.color = cellColor
            canvas.drawRoundRect(box, radius, radius, fill)
            return
        }
        val save = canvas.save()
        canvas.clipRect(box)
        matrix.setScale(box.width() / bitmap.width, box.height() / bitmap.height)
        matrix.postTranslate(box.left, box.top)
        canvas.drawBitmap(bitmap, matrix, paint)
        canvas.restoreToCount(save)
    }

    private fun poster(t: Shelved, px: Int): Bitmap? {
        val key = "${t.id}@$px"
        posters[key]?.let { return it }
        missing++
        if (asked.add(key)) {
            loader?.invoke(t.id, px) { got ->
                if (got != null) {
                    posters[key] = got
                    invalidate()
                }
            }
        }
        return posters[key]
    }

    private fun fit(text: String, room: Float, paint: TextPaint): String =
        TextUtils.ellipsize(text, paint, max(0f, room), TextUtils.TruncateAt.END).toString()

    private companion object {
        const val HOLD_MS = 1_500L
        const val GROUP_GAP = 0.8f // in covers' spacing
    }
}
