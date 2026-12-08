package house.homehub.telly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View

/**
 * Settings on one screen: a row per setting, ◀ ▶ change it in place. The theme row is a
 * strip of swatches; the panel takes the colours of the swatch in focus, and OK keeps it.
 */
class SettingsView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** OK on a theme other than the one in use. */
    var onTheme: ((Themes.Theme) -> Unit)? = null
    /** The setting in focus, for the details above. */
    var onDescribe: ((title: String, line: String) -> Unit)? = null
    /** After Background is turned on or off: the guide drawn again. */
    var onBackdrop: (() -> Unit)? = null
    var onSources: (() -> Unit)? = null // Live TV or Pluto TV turned on or off
    var about: String = ""
        set(value) { field = value; invalidate() }

    private val dp = resources.displayMetrics.density
    private val sp = spUnit(resources)
    private var row = 0
    private var swatch = Themes.all.indexOf(Themes.current(context)).coerceAtLeast(0)
    var focused = false
        private set

    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.BODY * sp }
    private val value = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.TITLE * sp }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Type.CAPTION * sp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Stroke.RING * dp }
    private val rect = RectF()

    private data class Colours(val accent: Int, val ground: Int, val cell: Int, val cellNow: Int, val text: Int, val dim: Int)

    private val colours = Themes.all.associateWith { colours(it) }

    private fun colours(t: Themes.Theme): Colours {
        val a = context.obtainStyledAttributes(t.style, intArrayOf(
            R.attr.tellyAccent, R.attr.tellyGround, R.attr.tellyCell, R.attr.tellyCellNow,
            R.attr.tellyText, R.attr.tellyTextDim))
        try {
            return Colours(a.getColor(0, 0), a.getColor(1, 0), a.getColor(2, 0), a.getColor(3, 0),
                a.getColor(4, 0), a.getColor(5, 0))
        } finally {
            a.recycle()
        }
    }

    /** Who made the clips, from Wikimedia Commons, and under which licences. */
    private fun clipCredits(): String {
        val credits = Backdrop.clips(context).map { it.credit.substringBefore(", Wikimedia Commons") }
        if (credits.isEmpty()) return "A moving landscape, what's next and a soft sound, in the break between programmes"
        val people = credits.map { it.substringBefore(", ") }.distinct().joinToString(", ")
        val licences = credits.map { it.substringAfter(", ") }.distinct().sorted().joinToString(", ")
        return "Clips by $people · $licences · Wikimedia Commons"
    }

    fun setFonts(regular: Typeface, bold: Typeface) {
        label.typeface = regular
        small.typeface = regular
        value.typeface = bold
        invalidate()
    }

    /** Shown again: focus on the tabs above, the swatch on the theme in use. */
    fun reset(focusTheme: Boolean = false) {
        swatch = Themes.all.indexOf(Themes.current(context)).coerceAtLeast(0)
        row = 0
        focused = focusTheme
        invalidate()
        if (focused) describe()
    }

    /** Off to another tab: an unchosen theme goes back to the one in use. */
    fun leave() {
        leaveRow()
        focused = false
        invalidate()
    }

    fun enter() {
        focused = true
        invalidate()
        describe()
    }

    private val layouts get() = ShelfView.Layout.values()
    private val choiceH get() = CHOICE_DP * dp
    private var scroll = 0f

    private fun describe() {
        when (row) {
            THEME_ROW -> onDescribe?.invoke("Theme: ${Themes.all[swatch].name}",
                if (Themes.all[swatch] == Themes.current(context)) "In use on this TV" else "")
            LAYOUT_ROW -> onDescribe?.invoke("Library layout: ${LibraryPanel.savedLayout(context).label}", "")
            LIVE_ROW -> onDescribe?.invoke("Live TV: ${onOff(Sources.live(context))}",
                "Broadcasters' own free channels, in the Live view and All")
            WAKE_ROW -> onDescribe?.invoke("Start with TV: ${onOff(Wake.on(context))}",
                "telly comes up when this TV starts or is turned on")
            BETWEEN_ROW -> onDescribe?.invoke("Interstitial: ${Between.style(context).label}",
                when (Between.style(context)) {
                    Between.Style.CALM -> "A landscape, what's next and a soft sound, in the 4-second break between programmes"
                    Between.Style.VIDEO -> clipCredits()
                    Between.Style.CARD -> "What's next on a card, in the 4-second break between programmes"
                    Between.Style.OFF -> ""
                })
            BACKDROP_ROW -> onDescribe?.invoke("Background: ${Backdrop.style(context).label}",
                if (photoShown()) Backdrop.photoCaption else "")
            PHOTO_ROW -> onDescribe?.invoke("Photo: ${photoLabel()}", Backdrop.photoCaption)
        }
    }

    /** The keys while Settings has focus; false: not used here. */
    fun key(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> move(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> move(1)
            KeyEvent.KEYCODE_DPAD_LEFT -> change(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> change(1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.repeatCount == 0 && row == THEME_ROW) {
                    val t = Themes.all[swatch]
                    if (t != Themes.current(context)) onTheme?.invoke(t)
                }
            }
            else -> return false
        }
        return true
    }

    private fun photoSet() = Backdrop.setOf(Backdrop.style(context))
    private fun photoShown() = photoSet().isNotEmpty()

    /** The photo row's choices: "" matches the theme, then each photo of the style's set. */
    private fun photoChoices() = listOf("") + Backdrop.photos(context, photoSet()).map { it.file }

    private fun photoLabel(file: String = Backdrop.chosenPhoto(context)): String =
        Backdrop.photos(context, photoSet()).firstOrNull { it.file == file }?.title ?: MATCH_THEME

    private fun onOff(on: Boolean) = if (on) "On" else "Off"

    private fun move(step: Int) {
        val last = if (photoShown()) ROWS - 1 else PHOTO_ROW - 1
        val next = Math.floorMod(row + step, last + 1) // rolls round
        if (next == row) return
        leaveRow()
        row = next
        invalidate()
        describe()
    }

    /** Leaving the theme row without OK: back to the colours in use. */
    private fun leaveRow() {
        if (row == THEME_ROW) swatch = Themes.all.indexOf(Themes.current(context)).coerceAtLeast(0)
    }

    private fun change(step: Int) {
        when (row) {
            THEME_ROW -> swatch = (swatch + step + Themes.all.size) % Themes.all.size
            BACKDROP_ROW -> {
                val styles = Backdrop.Style.values()
                val next = styles[Math.floorMod(Backdrop.style(context).ordinal + step, styles.size)]
                Backdrop.setStyle(context, next)
                Backdrop.warm(context) {
                    if (Backdrop.style(context) == next) {
                        onBackdrop?.invoke()
                        if (focused && row == BACKDROP_ROW) describe()
                    }
                }
            }
            PHOTO_ROW -> {
                val choices = photoChoices()
                val now = choices.indexOf(Backdrop.chosenPhoto(context)).coerceAtLeast(0)
                val next = choices[Math.floorMod(now + step, choices.size)]
                Backdrop.choosePhoto(context, next)
                Backdrop.warm(context) {
                    if (Backdrop.chosenPhoto(context) == next) {
                        onBackdrop?.invoke()
                        if (focused && row == PHOTO_ROW) describe()
                    }
                }
            }
            WAKE_ROW -> Wake.set(context, !Wake.on(context))
            LIVE_ROW -> {
                Sources.setLive(context, !Sources.live(context))
                onSources?.invoke()
            }
            BETWEEN_ROW -> {
                val styles = Between.Style.values()
                val next = styles[Math.floorMod(Between.style(context).ordinal + step, styles.size)]
                Between.set(context, next)
            }
            LAYOUT_ROW -> {
                val now = LibraryPanel.savedLayout(context)
                val next = layouts[(now.ordinal + step + layouts.size) % layouts.size]
                context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                    .putString(LibraryPanel.LAYOUT, next.name).apply()
            }
        }
        invalidate()
        describe()
    }

    override fun onDraw(canvas: Canvas) {
        val c = colours.getValue(if (focused && row == THEME_ROW) Themes.all[swatch] else Themes.current(context))
        val w = width.toFloat()
        val pad = Space.XL * dp
        rect.set(0f, 0f, w, height - Space.EDGE * dp)
        fill.color = (c.ground and 0x00FFFFFF) or (0xB0 shl 24)
        canvas.drawRoundRect(rect, Corner.LARGE * dp, Corner.LARGE * dp, fill)

        // One setting a row: its name on the left, its value on the right; the row in focus is lit.
        val x0 = pad + LABEL_DP * dp
        val contentW = w - x0 - pad
        val top = pad * 0.6f
        val bottom = height - Space.EDGE * dp - pad * 0.6f

        // Theme: the swatches, as many to a line as fit.
        val gap = Space.M * dp
        val columns = ((contentW + gap) / (SWATCH_MIN_DP * dp + gap)).toInt().coerceIn(1, Themes.all.size)
        val sw = ((contentW - gap * (columns - 1)) / columns).coerceAtMost(96 * dp)
        val sh = sw * 0.6f
        val lineH = sh + Space.EDGE * dp
        val themeH = ((Themes.all.size + columns - 1) / columns) * lineH + Space.M * dp

        // Rows keep their height; the panel scrolls to keep the one in focus in view.
        val step = choiceH + ROW_GAP_DP * dp
        val rowTop = if (row == THEME_ROW) top else top + themeH + ROW_GAP_DP * dp + (row - LAYOUT_ROW) * step
        val rowBottom = if (row == THEME_ROW) top + themeH else rowTop + choiceH
        if (rowTop - scroll < top) scroll = rowTop - top
        if (rowBottom - scroll > bottom) scroll = rowBottom - bottom
        scroll = scroll.coerceAtLeast(0f)
        canvas.save()
        canvas.clipRect(0f, 0f, w, height - Space.EDGE * dp)
        canvas.translate(0f, -scroll)
        var y = top
        drawRow(canvas, "Theme", y, themeH, row == THEME_ROW, c)
        for ((i, t) in Themes.all.withIndex()) {
            val tc = colours.getValue(t)
            val x = x0 + (i % columns) * (sw + gap)
            val sy = y + Space.S * dp + (i / columns) * lineH
            rect.set(x, sy, x + sw, sy + sh)
            fill.color = tc.ground
            canvas.drawRoundRect(rect, Corner.SMALL * dp, Corner.SMALL * dp, fill)
            fill.color = tc.cell
            rect.set(x + sw * 0.1f, sy + sh * 0.2f, x + sw * 0.9f, sy + sh * 0.42f)
            canvas.drawRoundRect(rect, Space.HAIR * dp, Space.HAIR * dp, fill)
            fill.color = tc.cellNow
            rect.set(x + sw * 0.1f, sy + sh * 0.52f, x + sw * 0.62f, sy + sh * 0.74f)
            canvas.drawRoundRect(rect, Space.HAIR * dp, Space.HAIR * dp, fill)
            fill.color = tc.accent
            canvas.drawCircle(x + sw * 0.78f, sy + sh * 0.63f, sh * 0.11f, fill)
            if (t == Themes.current(context)) {
                ring.color = c.dim
                rect.set(x - Space.XS * dp, sy - Space.XS * dp, x + sw + Space.XS * dp, sy + sh + Space.XS * dp)
                canvas.drawRoundRect(rect, Corner.LARGE * dp, Corner.LARGE * dp, ring)
            }
            if (focused && row == THEME_ROW && i == swatch) {
                ring.color = c.accent
                rect.set(x - Space.S * dp, sy - Space.S * dp, x + sw + Space.S * dp, sy + sh + Space.S * dp)
                canvas.drawRoundRect(rect, Space.M * dp, Space.M * dp, ring)
            }
            small.color = if (focused && row == THEME_ROW && i == swatch) c.text else c.dim
            val name = TextUtils.ellipsize(t.name, small, sw + gap, TextUtils.TruncateAt.END).toString()
            canvas.drawText(name, x + (sw - small.measureText(name)) / 2, sy + sh + Space.XL * dp, small)
        }
        y += themeH + ROW_GAP_DP * dp

        drawChoice(canvas, "Library layout", LibraryPanel.savedLayout(context).label,
            layouts.maxOf { value.measureText(it.label) }, x0, y, row == LAYOUT_ROW, c)
        y += choiceH + ROW_GAP_DP * dp
        drawChoice(canvas, "Start with TV", onOff(Wake.on(context)),
            value.measureText("Off"), x0, y, row == WAKE_ROW, c)
        y += choiceH + ROW_GAP_DP * dp
        drawChoice(canvas, "Interstitial", Between.style(context).label,
            Between.Style.values().maxOf { value.measureText(it.label) }, x0, y, row == BETWEEN_ROW, c)
        y += choiceH + ROW_GAP_DP * dp
        drawChoice(canvas, "Live TV", onOff(Sources.live(context)),
            value.measureText("Off"), x0, y, row == LIVE_ROW, c)
        y += choiceH + ROW_GAP_DP * dp
        drawChoice(canvas, "Background", Backdrop.style(context).label,
            Backdrop.Style.values().maxOf { value.measureText(it.label) }, x0, y, row == BACKDROP_ROW, c)
        y += choiceH + ROW_GAP_DP * dp
        if (photoShown()) {
            val room = contentW - 90 * dp
            val shown = TextUtils.ellipsize(photoLabel(), value, room, TextUtils.TruncateAt.END).toString()
            drawChoice(canvas, "Photo", shown, value.measureText(shown), x0, y, row == PHOTO_ROW, c)
            y += choiceH
        } else {
            y -= ROW_GAP_DP * dp
        }
        canvas.restore()
        drawScroll(canvas, w - pad / 2, top, bottom, y - top, c)

        // About: one quiet line under the panel.
        small.color = Themes.color(context, R.attr.tellyTextDim)
        canvas.drawText(about, pad, height - Space.S * dp, small)
    }

    /** A row's name, and a lit band behind the row while it has focus. */
    private fun drawRow(canvas: Canvas, name: String, y: Float, h: Float, inRow: Boolean, c: Colours) {
        val on = focused && inRow
        if (on) {
            rect.set(Space.S * dp, y, width - Space.S * dp, y + h)
            fill.color = (c.cellNow and 0x00FFFFFF) or (0x70 shl 24)
            canvas.drawRoundRect(rect, Corner.LARGE * dp, Corner.LARGE * dp, fill)
            fill.color = c.accent
            rect.set(Space.S * dp, y + Space.S * dp, Space.M * dp, y + h - Space.S * dp)
            canvas.drawRoundRect(rect, Space.HAIR * dp, Space.HAIR * dp, fill)
        }
        label.color = if (on) c.accent else c.dim
        label.isFakeBoldText = on
        canvas.drawText(name, Space.XL * dp, y + h / 2 + label.textSize * 0.35f, label)
        label.isFakeBoldText = false
    }

    /** A setting's row with its value in a box, ◀ ▶ shown while in focus. */
    private fun drawChoice(canvas: Canvas, name: String, text: String, widest: Float, x: Float, y: Float,
                           inRow: Boolean, c: Colours) {
        val h = choiceH
        drawRow(canvas, name, y, h, inRow, c)
        val on = focused && inRow
        val tw = value.measureText(text)
        val boxW = maxOf(tw, widest) + 90 * dp
        val boxH = h - Space.XS * dp
        val by = y + (h - boxH) / 2
        rect.set(x, by, x + boxW, by + boxH)
        fill.color = if (on) c.cellNow else c.cell
        canvas.drawRoundRect(rect, Corner.SMALL * dp, Corner.SMALL * dp, fill)
        if (on) {
            ring.color = c.accent
            canvas.drawRoundRect(rect, Corner.SMALL * dp, Corner.SMALL * dp, ring)
        }
        value.color = if (on) c.text else c.dim
        val base = by + boxH / 2 + value.textSize * 0.35f
        canvas.drawText(text, x + (boxW - tw) / 2, base, value)
        if (on) {
            value.color = c.accent
            canvas.drawText("◀", x + Space.L * dp, base, value)
            canvas.drawText("▶", x + boxW - Space.L * dp - value.measureText("▶"), base, value)
        }
    }

    /** When the rows don't all fit: a thin bar at [x], the part of it on screen lit. */
    private fun drawScroll(canvas: Canvas, x: Float, top: Float, bottom: Float, content: Float, c: Colours) {
        val view = bottom - top
        if (content <= view + 1) return
        val w = Stroke.LINE * dp * 2
        fill.color = (c.dim and 0x00FFFFFF) or (60 shl 24)
        rect.set(x - w / 2, top, x + w / 2, bottom)
        canvas.drawRoundRect(rect, w, w, fill)
        val length = (view * view / content).coerceAtLeast(Space.XL * dp)
        val y = top + (view - length) * (scroll / (content - view)).coerceIn(0f, 1f)
        fill.color = (c.text and 0x00FFFFFF) or (200 shl 24)
        rect.set(x - w / 2, y, x + w / 2, y + length)
        canvas.drawRoundRect(rect, w, w, fill)
    }

    companion object {
        const val NAME = "Settings"
        const val THEME_ROW = 0
        const val LAYOUT_ROW = 1
        const val WAKE_ROW = 2
        const val BETWEEN_ROW = 3
        const val LIVE_ROW = 4
        const val BACKDROP_ROW = 5
        const val PHOTO_ROW = 6
        const val ROWS = 7
        const val MATCH_THEME = "Match theme"
        const val LABEL_DP = 200
        const val SWATCH_MIN_DP = 40
        const val CHOICE_DP = 40
        const val ROW_GAP_DP = Space.XS
    }
}
