package house.homehub.telly

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager

/**
 * The guide's Search tab: a box that takes the Fire TV keyboard, and results as you
 * type from the next day of this room's channels in memory: series, film and episode
 * names.
 */
class SearchPage(
    context: Context,
    private val box: SearchBox,
    private val grid: GuideView,
    private val rows: () -> List<GuideRow>,
    private val serverNow: () -> Long,
    private val showing: () -> Boolean, // the Search tab is open
) {
    private val keyboard = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    /** The results, in the list's order: each programme and its channel. */
    var hits: List<Pair<Channel, Airing>> = emptyList()
        private set

    val typing get() = box.hasFocus()

    init {
        box.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = run(s.toString())
            override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
        })
        box.onBack = { leaveBox() }
        box.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE) leaveBox()
            true
        }
    }

    /** The top panel's text keeps clear of the box, at its right, while it shows. */
    private fun boxShown(shown: Boolean) {
        box.visibility = if (shown) View.VISIBLE else View.GONE
        val details = (box.parent as View).findViewById<View>(R.id.g_details)
        val r = box.resources
        val end = r.getDimensionPixelSize(R.dimen.edge) +
            if (shown) r.getDimensionPixelSize(R.dimen.search_box) + r.getDimensionPixelSize(R.dimen.space_l) else 0
        details.setPaddingRelative(details.paddingStart, details.paddingTop, end, details.paddingBottom)
    }

    fun show(focusBox: Boolean) {
        boxShown(true)
        run(box.text.toString())
        if (focusBox) focusBox()
    }

    fun focusBox() {
        boxShown(true)
        box.requestFocus()
        box.setSelection(box.text.length)
        keyboard.showSoftInput(box, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Out of the box, onto the results. */
    fun leaveBox() {
        toGrid()
        if (hits.isNotEmpty()) grid.leaveTabs()
    }

    /** Out of the box, keeping the place on the tabs. */
    fun toGrid() {
        keyboard.hideSoftInputFromWindow(box.windowToken, 0)
        grid.requestFocus()
    }

    fun hide() {
        if (box.hasFocus()) toGrid()
        boxShown(false)
    }

    /** Again, with what's in the box: the guide has changed. */
    fun refresh() = run(box.text.toString())

    private fun run(text: String) {
        if (!showing()) return
        val q = text.trim()
        if (q.length < 2) {
            hits = emptyList()
            grid.setList(emptyList(), "Type a show, a film or an episode")
            return
        }
        val t = serverNow()
        hits = rows().flatMap { row ->
            row.airings.filter { a ->
                !a.isOff && a.end > t && (a.series.contains(q, true) || a.name.contains(q, true))
            }.map { row.channel to it }
        }.sortedBy { it.second.start }.take(MAX_HITS)
        grid.setList(hits.map { (ch, a) ->
            val time = if (a.start <= t) "on now, ${span(a.end - t)} left" else "${day(a.start)}${clock(a.start)}"
            val what = if (a.kind == "episode") "S${a.season} E${a.episode}  ${a.name}" else
                (if (a.year > 0) "${a.year}" else "")
            ListRow("${ch.number}  ${ch.name}", ch.kind, if (a.kind == "episode") a.series else a.name,
                "$time    $what")
        }, "Nothing in the next day matches “$q”")
    }

    private companion object {
        const val MAX_HITS = 40
    }
}
