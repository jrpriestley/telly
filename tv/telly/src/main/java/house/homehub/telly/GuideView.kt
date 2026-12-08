package house.homehub.telly

import android.content.Context
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.os.SystemClock
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The guide's grid, a cable guide, compact: the views as tabs along the top, then
 * channels down the left, half-hours across, each airing a one-line block as wide as it
 * runs, and a line at now (spec, "The guide").
 *
 * ⏪ ⏩ change the view from anywhere; ▲ from the top row also reaches the tabs, where
 * ◀ ▶ change it, and ▼ goes back down.
 * One view that paints only the cells on screen, from data already in memory, so a
 * focus move costs one frame however many channels there are. Nothing is allocated
 * while drawing except a cell's shortened text, which is kept.
 */
/** A row of the guide's list mode (Continue watching, Search): a tile, then one wide block. */
data class ListRow(
    val tile: String,
    val kind: String, // the tile's colour, as a channel's
    val title: String,
    val detail: String,
    val progress: Float = -1f, // 0..1 drawn along the block's foot; below 0: none
    val color: Int? = null, // the tile's own colour, over the kind's (a theme's swatch)
)

class GuideView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    /** Told when the highlight lands on a programme. */
    var onFocus: ((airing: Airing) -> Unit)? = null

    /** Told when ◀ ▶ on the tabs choose another view. */
    var onView: ((index: Int) -> Unit)? = null

    /** Told when the highlight lands on a row of the list. */
    var onListFocus: ((index: Int) -> Unit)? = null

    // List mode: rows instead of the grid, for Continue watching and Search.
    private var list: List<ListRow>? = null
    private var listEmpty = ""
    private var listRow = 0

    private var rows: List<GuideRow> = emptyList()
    private var line = IntArray(0) // each row's line, counting a heading line before each group

    private fun startsGroup(r: Int) = rows[r].channel.group.let { it.isNotEmpty() && (r == 0 || rows[r - 1].channel.group != it) }

    private fun placeHeadings() {
        var extra = 0
        line = IntArray(rows.size) { r -> if (startsGroup(r)) extra++; r + extra }
    }

    /** The line at the top: the first row's heading when it starts a group. */
    private fun topLine(): Int {
        val r = firstRow.coerceIn(0, max(0, rows.size - 1))
        return if (rows.isEmpty()) 0 else line[r] - if (startsGroup(r)) 1 else 0
    }

    private fun rowTop(r: Int, gridTop: Float) = gridTop + (line[r] - topLine()) * rowHeight

    /** How many rows from [firstRow] fit, their headings taking lines too. */
    private fun rowsFit(): Int {
        val lines = visibleRows()
        if (rows.isEmpty()) return lines
        var n = 0
        while (firstRow + n < rows.size && line[firstRow + n] - topLine() < lines) n++
        return max(1, n)
    }
    private var views: List<String> = emptyList()
    private var viewIndex = 0
    private var onTabs = false
    private var dataEnd = 0L
    private var row = 0 // the highlight's row
    private var cell = 0 // the highlight's airing, in its row
    private var anchor = 0L // the time ▲ ▼ keep to, as a cable guide does (GuideNav.focusTime)
    private var anchorNow = true // the time is now, moving with the clock
    private var firstRow = 0 // the top row on screen
    private var windowStart = 0L // the left edge's time: a half-hour
    private var openedAt = Long.MAX_VALUE // an earlier time the guide was opened at, else now
    private var watching = -1 // the row of the channel playing, marked on its tile
    private var now = { System.currentTimeMillis() }

    private val dp = resources.displayMetrics.density
    private val sp = spUnit(resources)
    private val tabsHeight = 38 * dp
    private val keyRowHeight = Space.L * dp // the key's own line, when it won't fit beside the tabs
    private val headerHeight = Space.XL * dp
    private val tileWidth = 168 * dp
    private val baseRow = 40 * dp
    private var rowHeight = baseRow
    private val gap = Space.HAIR * dp
    private val pad = Space.M * dp
    private val radius = Corner.SMALL * dp
    private val span = 2 * HOUR // across the screen

    private val accent = Themes.color(context, R.attr.tellyAccent)
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** A programme with a reminder set: a dot in its corner. */
    var reminded: (channel: Int, start: Long) -> Boolean = { _, _ -> false }
    private val ground = Themes.color(context, R.attr.tellyGround)
    private val text = Themes.color(context, R.attr.tellyText)
    private val dim = Themes.color(context, R.attr.tellyTextDim)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dim }
    private val arrowPath = Path()
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Themes.color(context, R.attr.tellyCell) }
    private val nowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Themes.color(context, R.attr.tellyCellNow) }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val tabPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Themes.color(context, R.attr.tellyCell) }
    private val tabFaint = Paint(tabPaint).apply { alpha = 110 }
    private val chosenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = text } // the tab on screen: light, so it stands out
    private val featuredRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = Stroke.LINE * dp; color = accent
    }
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val groupPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrollPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = Type.CAPTION * sp
        letterSpacing = 0.12f
    }
    private val lineNow = Paint().apply { color = accent; strokeWidth = Stroke.LINE * dp }
    private val lineEdge = Paint().apply { color = ground; strokeWidth = (Stroke.LINE + Space.HAIR) * dp }

    // Motion: short, and none while a key is held (presses closer together than HELD_MS).
    private var lastMove = 0L
    private var glideFrom: RectF? = null
    private var glide = 1f // the highlight's way from glideFrom to its cell; 1: there
    private var slide = 0f // a new view's way in; 0: in place
    private var slideDir = 0
    private var fill = 1f // the list's progress bars
    private var glideAnim: ValueAnimator? = null
    private var slideAnim: ValueAnimator? = null
    private var fillAnim: ValueAnimator? = null

    private fun held(): Boolean {
        val now = SystemClock.uptimeMillis()
        return (now - lastMove < HELD_MS).also { lastMove = now }
    }

    private fun run(old: ValueAnimator?, ms: Long, update: (Float) -> Unit): ValueAnimator {
        old?.cancel()
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener { update(it.animatedValue as Float); invalidate() }
            start()
        }
    }
    private val nowDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val nowGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.SMALL * sp }
    private val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.CAPTION * sp }
    private val tabText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.BODY * sp }
    private val keyText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.CAPTION * sp }
    private val rect = RectF()
    private val shortened = HashMap<String, String>() // text at a width → ellipsized
    private val clock = SimpleDateFormat("HH:mm", Locale.CANADA)
    private val clockDate = Date()

    init {
        // The activity hands it the keys; it takes focus only so that leaving the search
        // box has somewhere to put it (Android gives a cleared focus to the first taker).
        isFocusable = true
    }

    fun setFonts(regular: Typeface, bold: Typeface) {
        titlePaint.typeface = bold
        headingPaint.typeface = bold
        tabText.typeface = bold
        smallPaint.typeface = regular
        keyText.typeface = regular
        shortened.clear()
        invalidate()
    }

    fun setClock(serverNow: () -> Long) {
        now = serverNow
    }

    /**
     * The tabs. [order] is the order they're drawn and stepped through (indices into
     * [names]); a divider follows each index in [dividers]; [featured] is drawn in the accent.
     */
    fun setViews(names: List<String>, index: Int, order: List<Int> = names.indices.toList(),
                 dividers: Set<Int> = emptySet(), featured: Int = -1) {
        views = names
        viewIndex = index
        tabOrder = order
        tabDividers = dividers
        featuredTab = featured
        invalidate()
    }

    private var tabOrder: List<Int> = emptyList()
    private var tabDividers: Set<Int> = emptySet()
    private var featuredTab = -1

    /** The view's rows; the highlight stays on the same channel where it can. */
    fun setRows(guideRows: List<GuideRow>, to: Long, watchingNumber: Int, keep: Boolean) {
        val keepChannel = if (keep) rows.getOrNull(row)?.channel?.number else null
        rows = guideRows.map { GuideRow(it.channel, blocks(it.airings)) }
        placeHeadings()
        dataEnd = to
        val found = rows.indexOfFirst { it.channel.number == (keepChannel ?: watchingNumber) }
        row = if (found >= 0) found else 0
        watching = rows.indexOfFirst { it.channel.number == watchingNumber }
        cell = cellAt(row, max(focusAt(), earliest()))
        if (!keep) firstRow = max(0, row - visibleRows() / 3) // another view: scrolled afresh
        keepInView()
        invalidate()
        if (guideShown()) focused()?.let { onFocus?.invoke(it) }
    }

    private fun guideShown() = isShown && !onTabs

    /** Runs of short episodes as one cell of up to an hour, named by their series, so a
     *  channel of five-minute episodes stays readable. */
    private fun blocks(airings: List<Airing>): List<Airing> {
        val out = mutableListOf<Airing>()
        var first: Airing? = null
        for (a in airings) {
            val short = a.kind == "episode" && a.end - a.start < SHORT
            val run = first
            val last = out.lastOrNull()
            if (short && run != null && last != null && last.end == a.start && a.end - run.start <= BLOCK) {
                val names = (last.series.split(" · ") + a.series).distinct()
                out[out.size - 1] = run.copy(end = a.end, series = names.joinToString(" · "),
                    through = if (names.size == 1) "S${a.season} E${a.episode}" else "${names.size} shows")
            } else {
                out += a
                first = if (short) a else null
            }
        }
        return out
    }

    /** As far back as ◀ goes: a few hours before now, or earlier if the guide opened then. */
    private fun earliest() = min(now() - LOOK_BACK_MS, openedAt)
    private fun earliestHalfHour() = earliest().let { it - it % HALF_HOUR }

    /** The grid shows another time than now: Back comes back to now first. */
    val awayFromNow get() = list == null && !onTabs && rows.isNotEmpty() && !followNow

    private var followNow = true // left at now: the times move on with the clock
    private fun nowHalfHour() = now().let { it - it % HALF_HOUR }

    /** At now and left there: the times move on as the clock passes a half-hour. */
    private fun followClock() {
        if (!followNow || list != null || windowStart == nowHalfHour()) return
        windowStart = nowHalfHour()
        val t = now()
        val airing = rows.getOrNull(row)?.airings?.getOrNull(cell)
        if (airing != null && airing.end <= t) {
            cell = cellAt(row, t)
            anchor = t
            anchorNow = true
            post { focused()?.let { onFocus?.invoke(it) } }
        }
    }

    /** The time ▲ ▼ keep to now. */
    private fun focusAt() = if (anchorNow) now() else anchor

    /** [airing] highlighted: ▲ ▼ keep to the moment in it closest to now. */
    private fun focusOn(airing: Airing?) {
        airing ?: return
        val t = now()
        anchorNow = t >= airing.start && t < airing.end
        anchor = GuideNav.focusTime(airing.start, airing.end, t, windowStart, span)
    }

    fun toNow() {
        openedAt = Long.MAX_VALUE
        val t = now()
        windowStart = t - t % HALF_HOUR
        anchor = t
        anchorNow = true
        cell = cellAt(row, t)
        keepInView()
        changed()
    }

    /** Open on the channel playing (or the view's first), at [at]: now, or the earlier or
     *  later programme playing from the banner. */
    fun openAt(watchingNumber: Int, at: Long = now()) {
        openedAt = if (at < now()) at else Long.MAX_VALUE
        val t = at
        windowStart = t - t % HALF_HOUR
        anchor = t
        anchorNow = at >= now()
        onTabs = false
        watching = rows.indexOfFirst { it.channel.number == watchingNumber }
        row = max(watching, 0)
        cell = cellAt(row, t)
        firstRow = max(0, row - visibleRows() / 3)
        keepInView()
        focusOn(focused())
        invalidate()
        focused()?.let { onFocus?.invoke(it) }
    }

    fun focused(): Airing? =
        if (onTabs || list != null) null else rows.getOrNull(row)?.airings?.getOrNull(cell)

    fun focusedChannel(): Channel? = if (onTabs || list != null) null else rows.getOrNull(row)?.channel

    /** List mode, with [empty] said when there are no rows; null: back to the grid. */
    /** A big card of posters: the front one, then the rest stacked behind it, fading. */
    class Door(val label: String, val posters: List<android.graphics.Bitmap?>)

    /** The list's rows drawn as [Door]s side by side (◀ ▶ between them); null: as rows. */
    var doors: List<Door>? = null
        set(value) { field = value; invalidate() }

    fun setList(rows: List<ListRow>?, empty: String = "", keepPlace: Boolean = false) {
        doors = null
        list = rows
        listEmpty = empty
        if (!keepPlace) {
            listRow = 0
            firstRow = 0
        }
        listRow = listRow.coerceIn(0, max(0, (rows?.size ?: 1) - 1))
        invalidate()
        if (rows != null && rows.isNotEmpty() && !onTabs && isShown) onListFocus?.invoke(listRow)
    }

    fun inList() = list != null

    /** The list's highlight on row [i] (kept in view). */
    fun focusListRow(i: Int) {
        val rows = list ?: return
        if (i !in rows.indices) return
        listRow = i
        firstRow = max(0, listRow - visibleRows() + 1)
        invalidate()
        if (!onTabs && isShown) onListFocus?.invoke(listRow)
    }

    fun focusedListRow(): Int? = if (onTabs) null else list?.let { if (it.isEmpty()) null else listRow }

    fun onTabRow() = onTabs

    /** Off the tabs and onto the first row (the list's or the grid's). */
    /** Focus to the tab row, or off it to a page drawn by another view (Settings). */
    fun focusTabs(on: Boolean) {
        onTabs = on
        invalidate()
    }

    fun leaveTabs() {
        if (onTabs) moveRow(+1)
    }

    /** Highlight [number]'s airing that starts at [start], in the grid. */
    fun focusAiring(number: Int, start: Long) {
        val r = rows.indexOfFirst { it.channel.number == number }
        if (r < 0) return
        onTabs = false
        row = r
        val c = rows[r].airings.indexOfFirst { it.start == start }
        cell = if (c >= 0) c else cellAt(r, start)
        focusOn(rows[r].airings.getOrNull(cell))
        firstRow = max(0, row - visibleRows() / 3)
        keepInView()
        changed()
    }

    fun markWatching(number: Int) {
        watching = rows.indexOfFirst { it.channel.number == number }
        invalidate()
    }

    /** ▲ from a list's first row: true if that's taken (Search goes back to its box). */
    var onListTop: (() -> Boolean)? = null

    /** ▲ ▼: between channels, keeping to the same time; lists and channels roll round.
     *  The tab row is reached only by ⏪ ⏩, which land in the tab's content. */
    fun moveRow(step: Int) {
        val listed = list
        if (!onTabs && listed != null && doors != null) return // the doors: ◀ ▶ only
        if (onTabs) {
            if (step > 0 && (if (listed != null) listed.isNotEmpty() else rows.isNotEmpty())) {
                onTabs = false
                if (listed != null) {
                    invalidate()
                    onListFocus?.invoke(listRow)
                } else {
                    changed()
                }
            }
            return
        }
        if (listed != null) {
            if (listed.isEmpty()) return
            if (step < 0 && listRow == 0 && onListTop?.invoke() == true) return
            listRow = GuideNav.step(listRow, step, listed.size)
            val shown = visibleRows()
            if (listRow < firstRow) firstRow = listRow
            if (listRow >= firstRow + shown) firstRow = listRow - shown + 1
            invalidate()
            onListFocus?.invoke(listRow)
            return
        }
        if (rows.isEmpty()) return
        val from = Placed(cellRect(row, cell), firstRow, windowStart)
        row = GuideNav.step(row, step, rows.size)
        cell = cellAt(row, GuideNav.rowTime(focusAt(), windowStart, span))
        keepInView(holdTime = true)
        startGlide(from)
        changed()
    }

    /** ◀ ▶: a programme at a time through the day, or another view on the tabs. */
    fun moveTime(step: Int) {
        if (onTabs) return switchView(step)
        val listed = list
        if (listed != null) {
            if (doors != null) {
                val next = (listRow + step).coerceIn(0, max(0, listed.size - 1))
                if (next != listRow) {
                    listRow = next
                    invalidate()
                    onListFocus?.invoke(listRow)
                }
            }
            return
        }
        val airings = rows.getOrNull(row)?.airings ?: return
        val next = cell + step
        if (next !in airings.indices || (step < 0 && airings[next].end <= earliestHalfHour())) return
        val from = Placed(cellRect(row, cell), firstRow, windowStart)
        cell = next
        keepInView(holdTime = true, minShown = GuideNav.HALF_HOUR / 2)
        startGlide(from)
        focusOn(airings[cell])
        changed()
    }

    /** ⏪ ⏩: the next or previous view, from anywhere in the guide. */
    /** The next or previous view, round from the last to the first and back. */
    fun switchView(step: Int) {
        if (views.isEmpty()) return
        val order = tabOrder.ifEmpty { views.indices.toList() }
        val next = order[Math.floorMod(order.indexOf(viewIndex) + step, order.size)]
        viewIndex = next
        slideDir = if (step > 0) 1 else -1
        val go = !held()
        moving = go
        invalidate()
        onView?.invoke(next)
        moving = false
        if (!go) return
        slideAnim = run(slideAnim, SLIDE_MS) { slide = 1f - it }
        fill = 0f
        fillAnim = run(fillAnim, FILL_MS) { fill = it }
    }

    private var moving = false

    /** While a view change is under way, the side it came from (-1, 1); else 0. For Settings to match. */
    val slideIn get() = if (moving) slideDir else 0

    private data class Placed(val rect: RectF?, val firstRow: Int, val windowStart: Long)

    /** The highlight glides from where it was, unless the grid scrolled or a key is held. */
    private fun startGlide(from: Placed) {
        val held = held()
        if (held || onTabs || from.rect == null || from.firstRow != firstRow || from.windowStart != windowStart) {
            glideAnim?.cancel()
            glide = 1f
            glideFrom = null
            return
        }
        glideFrom = from.rect
        glideAnim = run(glideAnim, GLIDE_MS) { glide = it }
    }

    /** Where cell [i] of row [r] is drawn, if it's on screen. */
    private fun cellRect(r: Int, i: Int): RectF? {
        val airing = rows.getOrNull(r)?.airings?.getOrNull(i) ?: return null
        if (r < firstRow || r >= firstRow + rowsFit()) return null
        val windowEnd = windowStart + span
        if (airing.end <= windowStart || airing.start >= windowEnd) return null
        val gridLeft = tileWidth + gap
        val gridWidth = innerWidth - gridLeft
        val y0 = rowTop(r, gridTop())
        val x0 = gridLeft + gridWidth * (max(airing.start, windowStart) - windowStart) / span.toFloat()
        val x1 = gridLeft + gridWidth * (min(airing.end, windowEnd) - windowStart) / span.toFloat()
        return RectF(x0, y0, x1 - gap, y0 + rowHeight - gap)
    }

    fun pageRows(step: Int) = moveRow(step * max(1, visibleRows() - 1))

    private fun changed() {
        invalidate()
        focused()?.let { onFocus?.invoke(it) }
    }

    private fun cellAt(row: Int, t: Long): Int = rows.getOrNull(row)?.airings?.let { GuideNav.cellAt(it, t) } ?: 0

    private fun gridTop(): Float =
        (if (views.size > 1) tabsHeight else 0f) + (if (keyOnOwnRow()) keyRowHeight else 0f) + headerHeight

    private val tabGap get() = Space.HAIR * dp
    private fun tabWidth(name: String) = tabText.measureText(name) + pad * 1.4f

    private val dividerWidth get() = Space.L * dp

    private fun tabsWidth(): Float = tabOrder.ifEmpty { views.indices.toList() }
        .sumOf { (tabWidth(views[it]) + tabGap).toDouble() }.toFloat() + tabDividers.size * dividerWidth + 2 * arrowSpace

    /** ⏪ ⏩ at either end of the tabs: the keys that move through them. */
    private val arrowSpace get() = Space.XL * dp

    /** The Menu key's hint: what it does in the guide. */
    private fun hintWidth(): Float = MENU_ICON_DP * dp + Space.S * dp + keyText.measureText(MENU_HINT) + Space.L * dp

    /** The kinds in the view on screen, for the key. */
    private fun kindsShown() = KINDS.filter { (kind) -> rows.any { it.channel.kind == kind } }

    private fun keyWidth(): Float = kindsShown().sumOf {
        (keyText.measureText(it.second) + Space.XL * dp).toDouble()
    }.toFloat() + hintWidth()

    /** When the tabs and the key don't share a line, the key gets a slim one of its own. */
    private fun keyOnOwnRow(): Boolean =
        views.size > 1 && list == null && tabsWidth() + keyWidth() + Space.L * dp > innerWidth

    // Inside the padding: a TV's edges can be cut off, so the grid keeps clear of them.
    private val innerWidth get() = width - paddingLeft - paddingRight
    private val innerHeight get() = height - paddingTop - paddingBottom

    /**
     * Rows fill the space below the times exactly: the nearest whole number of rows, each a
     * little taller or shorter than [baseRow]. A view with fewer rows keeps [baseRow].
     */
    private fun visibleRows(): Int {
        val room = innerHeight - gridTop() + gap // the last row needs no gap below it
        if (room <= 0) return 1
        val fit = max(1, (room / baseRow).roundToInt())
        val count = list?.size ?: rows.size
        rowHeight = if (count >= fit) room / fit else baseRow
        return if (count >= fit) fit else max(1, (room / baseRow).toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Opened before it was measured: scrolled then as if one row fitted.
        if (list == null && oldh == 0) firstRow = max(0, row - visibleRows() / 3)
        keepInView()
    }

    /** [holdTime]: ▲ ▼ leave the times alone while the focused programme is partly on screen. */
    private fun keepInView(holdTime: Boolean = false, minShown: Long = 1) {
        if (list != null) return
        followClock()
        firstRow = GuideNav.firstRow(row, firstRow, visibleRows(), rows.size)
        while (firstRow < row && row >= firstRow + rowsFit()) firstRow++
        val airing = rows.getOrNull(row)?.airings?.getOrNull(cell) ?: return
        windowStart = GuideNav.windowStart(airing, windowStart, span, now(), earliestHalfHour(), dataEnd, holdTime, minShown)
        followNow = windowStart == nowHalfHour()
    }

    override fun onDraw(canvas: Canvas) {
        if (!Backdrop.drawUnder(this, canvas)) canvas.drawColor(ground)
        scrolled = null
        canvas.save()
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        canvas.clipRect(0, 0, innerWidth, innerHeight)
        drawGrid(canvas)
        canvas.restore()
        scrolled?.let { drawScroll(canvas, it) }
    }

    /** Where the rows on screen sit in the whole list: top and bottom on screen, then the
     *  first row shown, how many are shown, and how many there are. */
    private class Scrolled(val top: Float, val bottom: Float, val first: Int, val shown: Int, val total: Int)

    private var scrolled: Scrolled? = null

    private fun noteScroll(top: Float, bottom: Float, first: Int, shown: Int, total: Int) {
        if (total > shown) scrolled = Scrolled(top + paddingTop, bottom + paddingTop, first, shown, total)
    }

    /** A thin bar in the right margin: the track, and the part of it on screen. */
    private fun drawScroll(canvas: Canvas, at: Scrolled) {
        val x = width - paddingRight / 2f
        val w = Stroke.LINE * dp * 2
        val span = at.bottom - at.top
        scrollPaint.color = dim
        scrollPaint.alpha = 60
        rect.set(x - w / 2, at.top, x + w / 2, at.bottom)
        canvas.drawRoundRect(rect, w, w, scrollPaint)
        val minLength = Space.XL * dp
        val length = max(minLength, span * at.shown / at.total)
        val y = at.top + (span - length) * at.first / max(1, at.total - at.shown).toFloat()
        scrollPaint.color = text
        scrollPaint.alpha = 200
        rect.set(x - w / 2, y, x + w / 2, min(at.bottom, y + length))
        canvas.drawRoundRect(rect, w, w, scrollPaint)
    }

    private fun drawGrid(canvas: Canvas) {
        var top = 0f
        if (views.size > 1) {
            drawTabs(canvas)
            top = tabsHeight
            if (list == null) {
                if (keyOnOwnRow()) {
                    drawKey(canvas, top, top + keyRowHeight)
                    top += keyRowHeight
                } else {
                    drawKey(canvas, Space.XS * dp, tabsHeight - Space.S * dp)
                }
            } else if (tabsWidth() + hintWidth() <= innerWidth) {
                drawMenuHint(canvas, innerWidth.toFloat(), Space.XS * dp, tabsHeight - Space.S * dp)
            }
        }
        val sliding = slide > 0f
        if (sliding) {
            canvas.saveLayerAlpha(0f, top, innerWidth.toFloat(), innerHeight.toFloat(), ((1 - slide) * 255).toInt())
            canvas.translate(slideDir * slide * Space.XL * dp, 0f)
        }
        drawContent(canvas, top)
        if (sliding) canvas.restore()
    }

    private fun drawContent(canvas: Canvas, top: Float) {
        list?.let { return drawList(canvas, it, top) }
        if (rows.isEmpty()) {
            smallPaint.color = dim
            canvas.drawText(emptyText ?: "The guide is on its way…", pad, top + headerHeight + rowHeight / 2, smallPaint)
            return
        }
        followClock()
        visibleRows() // sizes the rows
        val gridLeft = tileWidth + gap
        val gridWidth = innerWidth - gridLeft
        val windowEnd = windowStart + span
        val t = now()

        // Half-hours along the top
        smallPaint.color = dim
        var mark = windowStart
        while (mark < windowEnd) {
            val x = gridLeft + gridWidth * (mark - windowStart) / span.toFloat()
            clockDate.time = mark
            canvas.drawText(clock.format(clockDate), x + pad / 2, top + headerHeight * 0.72f, smallPaint)
            mark += HALF_HOUR
        }

        val gridTop = top + headerHeight
        val last = min(rows.size, firstRow + rowsFit())
        val gridBottom = rowTop(last - 1, gridTop) + rowHeight - gap
        drawCells(canvas, gridTop, gridLeft, gridWidth, last, t)
        noteScroll(gridTop, gridTop + visibleRows() * rowHeight - gap, firstRow, last - firstRow, rows.size)
        if (t in windowStart until windowEnd) {
            // On top, with a dark edge either side so it stands apart from boxes and names.
            val x = gridLeft + gridWidth * (t - windowStart) / span.toFloat()
            val y = top + headerHeight * 0.8f
            canvas.drawLine(x, y, x, gridBottom, lineEdge)
            canvas.drawLine(x, y, x, gridBottom, lineNow)
            nowGlow.alpha = 70
            canvas.drawCircle(x, y, Space.S * dp, nowGlow)
            canvas.drawCircle(x, y, Space.XS * dp, nowDot)
        }

        if (awayFromNow) {
            val label = if (windowStart > t) "Later  ·  Back: now" else "Earlier  ·  Back: now"
            smallPaint.color = ground
            val w = smallPaint.measureText(label) + pad
            rect.set(innerWidth - w, top + Space.HAIR * dp, innerWidth.toFloat(), top + headerHeight - Space.HAIR * dp)
            canvas.drawRoundRect(rect, radius, radius, nowDot)
            canvas.drawText(label, rect.left + pad / 2, top + headerHeight * 0.72f, smallPaint)
        }
    }

    private fun drawCells(canvas: Canvas, gridTop: Float, gridLeft: Float, gridWidth: Float, last: Int, t: Long) {
        val windowEnd = windowStart + span
        val from = glideFrom?.takeIf { glide < 1f }
        var target: RectF? = null
        var targetAiring: Airing? = null
        for (r in firstRow until last) {
            val y0 = rowTop(r, gridTop)
            val y1 = y0 + rowHeight - gap
            if (startsGroup(r)) drawHeading(canvas, rows[r].channel.group, y0 - rowHeight, y0 - gap)
            drawTile(canvas, rows[r].channel, y0, y1, r == watching)
            for ((i, airing) in rows[r].airings.withIndex()) {
                if (airing.end <= windowStart) continue
                if (airing.start >= windowEnd) break
                val x0 = gridLeft + gridWidth * (max(airing.start, windowStart) - windowStart) / span.toFloat()
                val x1 = gridLeft + gridWidth * (min(airing.end, windowEnd) - windowStart) / span.toFloat()
                if (x1 - x0 < gap * 2) continue
                rect.set(x0, y0, x1 - gap, y1)
                var focused = !onTabs && r == row && i == cell
                if (focused && from != null) {
                    target = RectF(rect)
                    targetAiring = airing
                    focused = false // drawn plain; the highlight arrives over it
                }
                val paint = when {
                    focused -> focusPaint
                    airing.start <= t && t < airing.end -> nowPaint
                    else -> cellPaint
                }
                canvas.drawRoundRect(rect, radius, radius, paint)
                drawCellText(canvas, airing, rect, focused)
                if (reminded(rows[r].channel.number, airing.start)) {
                    markPaint.color = if (focused) ground else accent
                    canvas.drawCircle(rect.right - Space.S * dp, rect.top + Space.S * dp, Space.XS * dp, markPaint)
                }
            }
        }
        if (from != null && target != null && targetAiring != null) {
            val k = glide
            rect.set(from.left + (target.left - from.left) * k, from.top + (target.top - from.top) * k,
                from.right + (target.right - from.right) * k, from.bottom + (target.bottom - from.bottom) * k)
            canvas.drawRoundRect(rect, radius, radius, focusPaint)
            drawCellText(canvas, targetAiring, target, focused = k > 0.5f)
        }
    }

    private fun drawDoors(canvas: Canvas, doors: List<Door>, top: Float) {
        val behind = 4
        val gapBetween = 64 * dp
        val across = (width - paddingLeft - paddingRight - (doors.size - 1) * gapBetween) /
            (doors.size * (1 + behind * DOOR_STEP))
        val w = min((height - top - 72 * dp) / 1.5f, across) // as many doors as fit
        val h = w * 1.5f
        val step = w * DOOR_STEP
        val each = w + behind * step
        var x = (width - (doors.size * each + (doors.size - 1) * gapBetween)) / 2
        for ((i, door) in doors.withIndex()) {
            val chosen = i == listRow && !onTabs
            for (k in behind downTo 0) {
                val scale = 1f - k * 0.05f
                val pw = w * scale
                val ph = h * scale
                val left = x + k * step
                val y = top + (h - ph) / 2
                rect.set(left, y, left + pw, y + ph)
                val bitmap = door.posters.getOrNull(k)
                if (bitmap != null) {
                    doorMatrix.setScale(pw / bitmap.width, ph / bitmap.height)
                    doorMatrix.postTranslate(left, y)
                    val save = canvas.save()
                    canvas.clipRect(rect)
                    canvas.drawBitmap(bitmap, doorMatrix, doorArt)
                    canvas.restoreToCount(save)
                } else {
                    canvas.drawRoundRect(rect, radius, radius, tabPaint)
                }
                if (k > 0) {
                    doorShade.alpha = (40 + k * 30).coerceAtMost(180)
                    canvas.drawRect(rect, doorShade)
                }
            }
            rect.set(x, top, x + w, top + h)
            if (chosen) canvas.drawRoundRect(rect, radius, radius, doorRing)
            titlePaint.color = if (chosen) text else dim
            canvas.drawText(door.label, x, top + h + Space.XL * dp, titlePaint)
            x += each + gapBetween
        }
    }

    private val doorMatrix = android.graphics.Matrix()
    private val doorArt = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val doorShade = Paint().apply { color = Themes.color(context, R.attr.tellyGround) }
    private val doorRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = Stroke.RING * dp; color = Themes.color(context, R.attr.tellyAccent)
    }

    private fun drawList(canvas: Canvas, items: List<ListRow>, top: Float) {
        doors?.let { if (it.isNotEmpty()) drawDoors(canvas, it, top + Space.S * dp); return } // empty: on their way
        val gridTop = top + headerHeight
        if (items.isEmpty()) {
            smallPaint.color = dim
            canvas.drawText(listEmpty, pad, gridTop + rowHeight / 2, titlePaint.apply { color = dim })
            return
        }
        val last = min(items.size, firstRow + visibleRows())
        noteScroll(gridTop, gridTop + visibleRows() * rowHeight - gap, firstRow, last - firstRow, items.size)
        for (r in firstRow until last) {
            val item = items[r]
            val y0 = gridTop + (r - firstRow) * rowHeight
            val y1 = y0 + rowHeight - gap
            val baseline = (y0 + y1) / 2 + titlePaint.textSize * 0.35f
            // A row without a tile (a single value, as a setting's choices) takes the full width.
            val left = if (item.tile.isEmpty()) 0f else tileWidth + gap
            if (item.tile.isNotEmpty()) {
                tilePaint.color = item.color ?: kindColor(item.kind)
                rect.set(0f, y0, tileWidth, y1)
                canvas.drawRoundRect(rect, radius, radius, tilePaint)
                titlePaint.color = if (Color.luminance(tilePaint.color) > 0.5f) ground else text
                canvas.drawText(fit(item.tile, tileWidth - pad * 2, titlePaint), pad, baseline, titlePaint)
            }
            val focused = !onTabs && r == listRow
            rect.set(left, y0, innerWidth.toFloat(), y1)
            canvas.drawRoundRect(rect, radius, radius, if (focused) focusPaint else cellPaint)
            titlePaint.color = if (focused) ground else text
            smallPaint.color = if (focused) ground else dim
            val room = rect.width() - pad * 2
            val title = fit(item.title, room * 0.6f, titlePaint)
            canvas.drawText(title, left + pad, baseline, titlePaint)
            val used = titlePaint.measureText(title) + pad
            canvas.drawText(fit(item.detail, room - used, smallPaint), left + pad + used, baseline, smallPaint)
            if (item.progress >= 0f) {
                val barTop = y1 - Space.XS * dp
                lineNow.color = if (focused) ground else accent
                canvas.drawRect(left + pad, barTop, left + pad + (rect.width() - pad * 2) * item.progress.coerceIn(0f, 1f) * fill,
                    barTop + Space.HAIR * dp, lineNow)
                lineNow.color = accent
            }
        }
    }

    private fun drawTabs(canvas: Canvas) {
        // Scrolled, when the tabs don't all fit, so the chosen one is in view.
        val order = tabOrder.ifEmpty { views.indices.toList() }
        var chosenEnd = 0f
        for (i in order) {
            chosenEnd += tabWidth(views[i]) + tabGap + (if (i in tabDividers) dividerWidth else 0f)
            if (i == viewIndex) break
        }
        val y0 = Space.XS * dp
        val y1 = tabsHeight - Space.XS * dp
        val room = innerWidth - 2 * arrowSpace
        drawSkipArrows(canvas, arrowSpace / 2, (y0 + y1) / 2, -1)
        canvas.save()
        canvas.clipRect(arrowSpace, 0f, arrowSpace + room, tabsHeight)
        var x = arrowSpace - max(0f, chosenEnd - room + Space.XL * dp)
        for (i in order) {
            val name = views[i]
            val w = tabWidth(name)
            rect.set(x, y0, x + w, y1)
            val chosen = i == viewIndex
            val featured = i == featuredTab
            val round = Corner.SMALL * dp
            when {
                chosen -> canvas.drawRoundRect(rect, round, round, if (onTabs) focusPaint else chosenPaint)
                !featured -> canvas.drawRoundRect(rect, round, round, tabFaint)
            }
            if (featured && chosen) canvas.drawRoundRect(rect, round, round, featuredRing)
            tabText.color = when {
                chosen -> ground
                featured -> accent
                else -> dim
            }
            canvas.drawText(name, x + pad * 0.7f, rect.centerY() + tabText.textSize * 0.35f, tabText)
            x += w + tabGap
            if (i in tabDividers) {
                canvas.drawRect(x + dividerWidth / 2 - dp / 2, y0 + Space.XS * dp, x + dividerWidth / 2 + dp / 2, y1 - Space.XS * dp, tabFaint)
                x += dividerWidth
            }
        }
        canvas.restore()
        drawSkipArrows(canvas, min(x, arrowSpace + room) + arrowSpace / 2 - tabGap, (y0 + y1) / 2, +1)
    }

    /** A group's heading, on a line of its own above its first channel. */
    private fun drawHeading(canvas: Canvas, name: String, y0: Float, y1: Float) {
        val baseline = (y0 + y1) / 2 + headingPaint.textSize * 0.35f
        val label = name.uppercase()
        headingPaint.color = text
        canvas.drawText(label, pad / 2, baseline, headingPaint)
        val x = pad + headingPaint.measureText(label)
        groupPaint.color = dim
        canvas.drawRect(x, (y0 + y1) / 2, innerWidth.toFloat(), (y0 + y1) / 2 + Stroke.LINE * dp, groupPaint)
    }

    private fun drawTile(canvas: Canvas, channel: Channel, y0: Float, y1: Float, playing: Boolean) {
        tilePaint.color = kindColor(channel.kind)
        rect.set(0f, y0, tileWidth, y1)
        canvas.drawRoundRect(rect, radius, radius, tilePaint)
        if (playing) canvas.drawRect(0f, y0, Space.XS * dp, y1, focusPaint)
        val baseline = (y0 + y1) / 2 + titlePaint.textSize * 0.35f
        smallPaint.color = dim
        canvas.drawText(channel.number.toString(), pad, baseline, smallPaint)
        val nameLeft = pad + smallPaint.measureText("0000") + Space.HAIR * dp
        titlePaint.color = text
        canvas.drawText(fit(channel.name, tileWidth - nameLeft - pad, titlePaint), nameLeft, baseline, titlePaint)
    }

    /** One line: the series or film, then a dim episode or year where there's room. */
    private fun drawCellText(canvas: Canvas, airing: Airing, box: RectF, focused: Boolean) {
        val room = box.width() - pad * 1.6f
        if (room < Space.M * dp) return
        titlePaint.color = if (focused) ground else text
        smallPaint.color = if (focused) ground else dim
        val (first, second) = when {
            airing.isOff -> "Off air" to ""
            airing.kind == "live" && airing.series.isNotEmpty() -> airing.series to "S${airing.season} E${airing.episode}"
            airing.kind == "episode" -> airing.series to (if (airing.through.endsWith("shows")) "" else "S${airing.season} E${airing.episode}")
            else -> airing.name to (if (airing.year > 0) airing.year.toString() else "")
        }
        val baseline = box.centerY() + titlePaint.textSize * 0.35f
        val title = fit(first, room, titlePaint)
        canvas.drawText(title, box.left + pad, baseline, titlePaint)
        if (second.isNotEmpty() && title == first) {
            val used = titlePaint.measureText(title) + pad * 0.8f
            if (room - used > smallPaint.measureText(second)) {
                canvas.drawText(second, box.left + pad + used, baseline, smallPaint)
            }
        }
    }

    private fun fit(text: String, width: Float, paint: TextPaint): String =
        shortened.getOrPut("${width.toInt()}|${paint.textSize}|$text") {
            TextUtils.ellipsize(text, paint, width, TextUtils.TruncateAt.END).toString()
        }

    /** A channel's tile says what it is: the same muted colour for each kind. */
    private fun kindColor(kind: String): Int = KINDS.firstOrNull { it.first == kind }?.third
        ?: KINDS.first().third

    /** The key, at the right of the tabs: only the kinds in the view on screen. */
    private fun drawKey(canvas: Canvas, top: Float, bottom: Float) {
        var x = drawMenuHint(canvas, innerWidth.toFloat(), top, bottom) - Space.L * dp
        val baseline = (top + bottom) / 2 + keyText.textSize * 0.35f
        val dot = Space.XS * dp
        keyText.color = dim
        for ((_, label, color) in kindsShown().asReversed()) {
            x -= keyText.measureText(label)
            canvas.drawText(label, x, baseline, keyText)
            x -= dot + Space.XS * dp
            tilePaint.color = color
            canvas.drawCircle(x, (top + bottom) / 2, dot, tilePaint)
            x -= dot + Space.M * dp
        }
    }

    /** The Menu key's three lines, then what it does, ending at [right]; returns where it starts. */
    private fun drawMenuHint(canvas: Canvas, right: Float, top: Float, bottom: Float): Float {
        val baseline = (top + bottom) / 2 + keyText.textSize * 0.35f
        keyText.color = dim
        var x = right - keyText.measureText(MENU_HINT)
        canvas.drawText(MENU_HINT, x, baseline, keyText)
        x -= Space.S * dp + MENU_ICON_DP * dp
        val mid = (top + bottom) / 2
        val bar = Stroke.LINE * dp
        for (k in -1..1) {
            val y = mid + k * Space.XS * dp
            canvas.drawRect(x, y - bar / 2, x + MENU_ICON_DP * dp, y + bar / 2, dimPaint)
        }
        return x
    }

    /** ⏪ ([dir] -1) or ⏩ (+1): two small triangles, centred on [cx], [cy]. */
    private fun drawSkipArrows(canvas: Canvas, cx: Float, cy: Float, dir: Int) {
        val h = 5 * dp
        val w = 6 * dp
        val gap = dp // apart, each its own shape: touching, the TV's renderer shades them
        for (k in 0..1) {
            val base = cx + dir * (w * k - w + gap * (k - 0.5f))
            arrowPath.reset()
            arrowPath.moveTo(base + dir * w, cy)
            arrowPath.lineTo(base, cy - h)
            arrowPath.lineTo(base, cy + h)
            arrowPath.close()
            canvas.drawPath(arrowPath, dimPaint)
        }
    }

    /** What an empty view says instead of rows. */
    var emptyText: String? = null
        set(value) { field = value; invalidate() }

    companion object {
        const val LOOK_BACK_MS = 3 * 60 * 60_000L
        const val HELD_MS = 150L
        const val GLIDE_MS = 80L
        const val SLIDE_MS = 100L
        const val FILL_MS = 100L
        const val MENU_HINT = "close  ·  hold for views"
        const val MENU_ICON_DP = 12
        const val DOOR_STEP = 0.07f // each cover behind a door, along by this much of its width
        // kind, its name in the key, its colour: muted, so the highlight stands out
        val KINDS = listOf(
            Triple(ON_DEMAND, "On demand", Color.HSVToColor(floatArrayOf(330f, 0.45f, 0.42f))),
            Triple("own", "Our channels", Color.HSVToColor(floatArrayOf(30f, 0.50f, 0.40f))),
            Triple("network", "TV networks", Color.HSVToColor(floatArrayOf(140f, 0.42f, 0.32f))),
            Triple("series", "TV genres", Color.HSVToColor(floatArrayOf(210f, 0.45f, 0.38f))),
            Triple("movies", "Movie genres", Color.HSVToColor(floatArrayOf(280f, 0.38f, 0.38f))),
            Triple("show", "Shows", Color.HSVToColor(floatArrayOf(345f, 0.45f, 0.40f))),
            Triple("mixed", "TV and movies", Color.HSVToColor(floatArrayOf(175f, 0.42f, 0.32f))),
            Triple("favourite", "Favourites", Color.HSVToColor(floatArrayOf(50f, 0.50f, 0.42f))),
            Triple("live", "Live TV", Color.HSVToColor(floatArrayOf(95f, 0.45f, 0.36f))),
            Triple("pluto", "Pluto TV", Color.HSVToColor(floatArrayOf(245f, 0.42f, 0.42f))),
        )
        const val HALF_HOUR = 30 * 60_000L
        const val SHORT = 15 * 60_000L
        const val BLOCK = 60 * 60_000L
        const val HOUR = 60 * 60_000L
    }
}
