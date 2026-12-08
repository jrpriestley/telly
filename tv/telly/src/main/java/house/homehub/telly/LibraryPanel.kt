package house.homehub.telly

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Every film and series, browsed on demand, in the guide below its details and tabs: a
 * shelf (grid, list or cover flow) and each title's page. The guide's details show the
 * title in focus; Play hands the item to the player.
 */
class LibraryPanel(
    private val context: Context,
    private val host: FrameLayout,
    private val telly: Telly,
    private val images: () -> Images?,
) {
    /** The title in focus, for the guide's details: its id, name, facts and overview. */
    var onDescribe: ((id: String, name: String, facts: String, about: String) -> Unit)? = null
    var onPlay: ((item: String, atMs: Long, heading: String) -> Unit)? = null
    var onWatchLive: ((channel: Int) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val dp = context.resources.displayMetrics.density
    private val text = Themes.color(context, R.attr.tellyText)
    private val dim = Themes.color(context, R.attr.tellyTextDim)
    private val accent = Themes.color(context, R.attr.tellyAccent)
    private var regular: Typeface? = null
    private var bold: Typeface? = null

    private val bar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val shelf = ShelfView(context, null).apply { isFocusable = true; layout = savedLayout(context) }
    private val page = BarScrollView(context).apply { visibility = View.GONE; isFillViewport = true; isSmoothScrollingEnabled = false }
    private val browse = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val spinner = Spinner(context, null)
    private val filters = FILTERS.map { f -> chip(f) { choose(f) } }
    private val sortChip = chip("") {
        if (filter == CONTINUE) continueSort = CONTINUE_SORTS[(CONTINUE_SORTS.indexOf(continueSort) + 1) % CONTINUE_SORTS.size]
        else sort = SORTS[(SORTS.indexOf(sort) + 1) % SORTS.size]
        show()
    }
    private val layoutChip = chip("") { cycleLayout() }
    private val menu = ChoiceMenu(context, host)
    private var held = false // OK is held on the shelf: its long press is the menu, not a click
    private var pressed = false // OK went down on the shelf: its release is a click

    private var all: List<Shelved> = emptyList()
    private var continuing: List<Watchable> = emptyList() // the Continue shelf, in its order
    private var resume: List<Watchable> = emptyList()
    private var filter = FILTERS[0]
    private var sort = SORTS[0]
    private var continueSort = CONTINUE_SORTS[0]
    private var stayOn: String? = null // after a mark: the title beside the marked one, to stay on
    private val opened = ArrayDeque<String>() // titles' pages, newest last: Back goes down it
    private var wantSeason = -1 // on a page opened for what's playing: its season and episode
    private var wantEpisode: String? = null
    private var episodesFor = ""
    private val pageRows = mutableListOf<LinearLayout>() // a page's rows, top to bottom, for ▲ ▼
    private val lastInRow = HashMap<LinearLayout, View>() // the card each row last had in focus

    val isOpen get() = host.visibility == View.VISIBLE

    init {
        filters.forEach { bar.addView(it) }
        bar.addView(sortChip)
        bar.addView(layoutChip)
        browse.addView(bar)
        browse.addView(shelf, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = (Space.M * dp).toInt()
        })
        host.addView(browse)
        host.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        host.addView(spinner, FrameLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt(), Gravity.CENTER))

        shelf.loader = { id, w, done -> images()?.primary(id, w, done) }
        shelf.onFocus = { describeShelf() }
        shelf.onReady = { spinner.visibility = View.GONE }
        markChoices()
        host.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            val row = now?.parent as? LinearLayout ?: return@addOnGlobalFocusChangeListener
            if (row in pageRows) lastInRow[row] = now
        }
    }

    fun useFonts(r: Typeface, b: Typeface) {
        regular = r
        bold = b
        shelf.setFonts(r, b)
        menu.useFonts(r, b)
        (filters + sortChip + layoutChip).forEach { it.typeface = r }
    }

    /** Opens on [shelfName] (Movies or Shows), or on a title's page, at a season and episode. */
    fun open(shelfName: String? = null, title: String? = null, season: Int = -1, episode: String? = null) {
        host.visibility = View.VISIBLE
        shelf.layout = savedLayout(context)
        if (shelfName in FILTERS) { // a section chosen: that section, not the page left open
            filter = shelfName!!
            opened.clear()
            page.removeAllViews()
            page.visibility = View.GONE
            browse.visibility = View.VISIBLE
        }
        markChoices()
        if (title != null) {
            opened.clear()
            wantSeason = season
            wantEpisode = episode
        }
        load {
            if (title != null) openPage(title)
            else if (page.visibility == View.VISIBLE) opened.lastOrNull()?.let { openPage(it, back = true) }
            else { shelf.requestFocus(); describeShelf() }
        }
    }

    fun close() {
        host.visibility = View.GONE
    }

    private fun load(then: () -> Unit) {
        if (all.isNotEmpty()) {
            show()
            refreshResume()
            return then()
        }
        spinner.visibility = View.VISIBLE
        io.execute {
            val got = runCatching { telly.library() }
            val left = runCatching { telly.resume() }.getOrDefault(emptyList())
            main.post {
                got.onSuccess {
                    all = it
                    resume = left
                    show(hold = true)
                    then()
                }.onFailure { spinner.visibility = View.GONE }
            }
        }
    }

    private fun refreshResume() {
        io.execute {
            val left = runCatching { telly.resume() }.getOrNull() ?: return@execute
            main.post {
                resume = left
                if (filter == CONTINUE) show()
            }
        }
    }

    private fun show(hold: Boolean = false) {
        val keep = shelf.focused()?.id
        if (filter == CONTINUE) {
            val left = resume.filter { it.source != "channel" }
            val grouped = continueSort == "Movies first"
            continuing = when (continueSort) {
                "A–Z" -> left.sortedBy { sortName(it.heading) }
                "Movies first" -> left.sortedWith(compareBy<Watchable> { it.kind == "episode" }.thenByDescending { it.at })
                else -> left.sortedByDescending { it.at }
            }
            val near = stayOn
            stayOn = null
            shelf.setTitles(continuing.map { w ->
                Shelved(w.title, if (w.kind == "movie") "movie" else "series", w.heading, w.year, w.rating,
                    "", w.runtimeMs, 0, w.item, continueWhere(w), emptyList(), continueNote(w),
                    progress = if (w.positionMs > 0 && w.runtimeMs > 0) w.positionMs.toFloat() / w.runtimeMs else -1f,
                    group = if (!grouped) "" else if (w.kind == "episode") "Shows" else "Movies")
            }, near ?: keep, hold)
            markChoices()
            return
        }
        val chosen = all.filter { if (filter == "Shows") it.kind == "series" else it.kind == "movie" }
        shelf.setTitles(when (sort) {
            "Recent" -> chosen.sortedByDescending { it.added }
            "Year" -> chosen.sortedByDescending { it.year }
            else -> chosen
        }, keep, hold)
        markChoices()
    }

    private fun describeShelf() {
        val t = shelf.focused() ?: return
        onDescribe?.invoke(t.id, t.name, t.detail, t.overview)
    }

    private fun choose(f: String) {
        filter = f
        show()
        describeShelf()
    }

    private fun cycleLayout() {
        val layouts = ShelfView.Layout.values()
        val next = layouts[(shelf.layout.ordinal + 1) % layouts.size]
        shelf.layout = next
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(LAYOUT, next.name).apply()
        markChoices()
    }

    private fun markChoices() {
        filters.forEach { it.alpha = if (it.text == filter) 1f else 0.5f }
        sortChip.text = "Sort: ${if (filter == CONTINUE) continueSort else sort}"
        layoutChip.text = shelf.layout.label
    }

    /** A key while open; null: Android's own focus handling (chips, a page's rows). */
    fun key(event: KeyEvent): Boolean? {
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (ok && held) { // the long press's own repeats and release: not the menu's
            if (event.action == KeyEvent.ACTION_UP) held = false
            return true
        }
        if (menu.isOpen) return menu.key(event)
        if (ok && page.visibility != View.VISIBLE && shelf.hasFocus()) return shelfOk(event)
        if (ok && page.visibility == View.VISIBLE) return pageOk(event)
        if (event.action != KeyEvent.ACTION_DOWN) return null
        if (page.visibility == View.VISIBLE) return pageKey(event)
        if (!shelf.hasFocus()) return null
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> shelf.moveAcross(-1) || true
            KeyEvent.KEYCODE_DPAD_RIGHT -> shelf.moveAcross(1) || true
            KeyEvent.KEYCODE_DPAD_DOWN -> shelf.moveDown(1) || true
            KeyEvent.KEYCODE_DPAD_UP -> if (shelf.moveDown(-1)) true else { filters[0].requestFocus(); true }
            KeyEvent.KEYCODE_CHANNEL_UP -> { shelf.page(-1); true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { shelf.page(1); true }
            else -> null
        }
    }

    /** OK on a page: a card is clicked on release; held, a card with a menu opens it. */
    private fun pageOk(event: KeyEvent): Boolean {
        val card = host.findFocus() ?: return false
        when {
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> pressed = true
            event.action == KeyEvent.ACTION_DOWN && pressed && !held &&
                (event.isLongPress || event.repeatCount >= HELD_REPEATS) -> {
                held = true
                pressed = false
                if (card.isLongClickable) card.performLongClick() else card.performClick()
            }
            event.action == KeyEvent.ACTION_UP && pressed -> {
                pressed = false
                card.performClick()
            }
        }
        return true
    }

    /** OK on the shelf: a press opens or plays on its release; held, the menu. */
    private fun shelfOk(event: KeyEvent): Boolean {
        val t = shelf.focused() ?: return true
        val w = continuing.firstOrNull { it.item == t.first }.takeIf { filter == CONTINUE }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) { held = false; pressed = true }
            else if (!held && (event.isLongPress || event.repeatCount >= HELD_REPEATS)) {
                held = true
                if (w != null) openMenu(Target(w.item, w.item, w.title, w.heading, w.season, w.kind == "episode"))
                else openMenu(Target(t.id, t.first, t.id, t.name, -1, false, series = t.kind == "series"))
            }
            return true
        }
        if (pressed && !event.isCanceled) {
            if (w != null) onPlay?.invoke(w.item, w.positionMs, w.heading) else openPage(t.id)
        }
        pressed = false
        return true
    }

    /** What a long press is on: [item] gets the played mark; [likeItem] says which title to like. */
    private data class Target(
        val item: String, val likeItem: String, val title: String, val name: String,
        val season: Int, val episode: Boolean, val series: Boolean = episode,
    )

    private fun openMenu(t: Target) {
        io.execute {
            val (played, liked) = runCatching { telly.state(t.item) }.getOrDefault(false to false)
            main.post { showMenu(t, played, liked) }
        }
    }

    private fun showMenu(t: Target, played: Boolean, liked: Boolean) {
        val what = when { t.episode -> " episode"; t.series -> " series"; else -> "" }
        val choices = mutableListOf<Pair<String, () -> Unit>>(
            (if (played) "Mark$what unwatched" else "Mark$what watched") to {
                io.execute {
                    runCatching { telly.watched(t.item, !played) }
                    main.post { afterMark() }
                }
            },
            (if (liked) "♥ Remove from liked" else "♡ Like") to {
                io.execute { runCatching { telly.like(t.likeItem, !liked) } }
            },
        )
        val onPage = page.visibility == View.VISIBLE
        if (t.series && !onPage) choices += "Go to series" to { openPage(t.title) }
        if (t.episode && t.season >= 0 && !onPage) choices += "Go to season ${t.season}" to {
            wantSeason = t.season
            wantEpisode = t.item
            openPage(t.title)
        }
        menu.show(t.name, choices)
    }

    /** Held OK on a season's cover: the whole season watched or not, in Jellyfin. */
    private fun seasonMenu(series: String, season: Int) {
        val name = if (season == 0) "Specials" else "Season $season"
        io.execute {
            val got = runCatching { telly.episodes(series, season) }.getOrNull() ?: return@execute
            val all = (0 until got.length()).all { got.getJSONObject(it).optBoolean("seen") }
            main.post {
                menu.show(name, listOf((if (all) "Mark season unwatched" else "Mark season watched") to {
                    io.execute {
                        runCatching { telly.watchedSeason(series, season, !all) }
                        main.post {
                            refreshResume()
                            if (opened.lastOrNull() == series) { wantSeason = season; openPage(series, back = true) }
                        }
                    }
                }))
            }
        }
    }

    /** A played mark changed: Continue and a page's episodes show it. */
    private fun afterMark() {
        if (page.visibility != View.VISIBLE && filter == CONTINUE) stayOn = shelf.neighbour()?.id
        refreshResume()
        val showing = episodesFor
        if (showing.isNotEmpty() && episodesTarget != null) {
            episodesFor = ""
            val (series, season) = showing.split("/").let { it[0] to it[1].toInt() }
            loadEpisodes(series, season, episodesTarget!!)
        }
    }

    /** ◀ ▶ on a page stay on their row: actions, seasons, episodes, cast, More like this. */
    private fun pageKey(event: KeyEvent): Boolean? {
        val step = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            KeyEvent.KEYCODE_DPAD_UP -> return pageRow(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> return pageRow(1)
            else -> return null
        }
        val focused = host.findFocus() ?: return null
        val row = focused.parent as? ViewGroup ?: return null
        var i = row.indexOfChild(focused) + step
        while (i in 0 until row.childCount && !row.getChildAt(i).isFocusable) i += step
        if (i in 0 until row.childCount) row.getChildAt(i).requestFocus()
        return true
    }

    /** ▲ ▼ on a page: to the card last in focus in the next row up or down, else its first. */
    private fun pageRow(step: Int): Boolean? {
        val rows = pageRows.filter { r -> r.isShown && (0 until r.childCount).any { r.getChildAt(it).isFocusable } }
        val at = rows.indexOfFirst { it.hasFocus() }
        if (at < 0) return null
        val to = rows.getOrNull(at + step) ?: return if (step < 0) null else true // above the top: the bar
        focusRow(to)
        return true
    }

    private fun focusRow(row: LinearLayout) {
        val kept = lastInRow[row]?.takeIf { it.parent === row && it.isFocusable }
        (kept ?: (0 until row.childCount).map { row.getChildAt(it) }.firstOrNull { it.isFocusable })?.requestFocus()
    }

    private fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }.also { pageRows += it }

    /** Back: down a page, or from the bar to the shelf; false at the shelf (leave the Library). */
    fun back(): Boolean {
        if (menu.isOpen) {
            menu.close()
            return true
        }
        if (page.visibility == View.VISIBLE) {
            opened.removeLastOrNull()
            val previous = opened.lastOrNull()
            if (previous != null) openPage(previous, back = true)
            else {
                page.removeAllViews()
                page.visibility = View.GONE
                browse.visibility = View.VISIBLE
                shelf.requestFocus()
                describeShelf()
            }
            return true
        }
        if (!shelf.hasFocus()) {
            shelf.requestFocus()
            return true
        }
        return false
    }

    // A title's page: its details are in the guide's band above; here, what to do with it.

    private fun openPage(id: String, back: Boolean = false) {
        if (!back) opened.addLast(id)
        page.removeAllViews()
        page.visibility = View.VISIBLE
        browse.visibility = View.INVISIBLE
        spinner.visibility = View.VISIBLE
        page.requestFocus()
        val left = resume.firstOrNull { it.title == id }
        val want = wantSeason
        io.execute {
            val got = runCatching { telly.title(id) }
            // A series' Next up and first season come with it, so the page appears whole.
            val ready = got.getOrNull()?.takeIf { it.getString("kind") == "series" }?.let { t ->
                val seasons = ints(t.optJSONArray("seasons"))
                val start = startSeason(seasons, want, left)
                Ready(nextUp(id, seasons, left), start,
                    start?.let { runCatching { telly.episodes(id, it) }.getOrNull() })
            }
            main.post {
                if (opened.lastOrNull() != id) return@post
                spinner.visibility = View.GONE
                got.onSuccess { buildPage(it, ready) }.onFailure {
                    page.addView(label("homehub isn't answering", Type.BODY, dim))
                }
            }
        }
    }

    /** What a series' page shows first, fetched with it. */
    private class Ready(val nextUp: List<JSONObject>, val season: Int?, val episodes: org.json.JSONArray?)

    private fun startSeason(seasons: List<Int>, want: Int, left: Watchable?): Int? =
        want.takeIf { it in seasons }
            ?: left?.takeIf { it.kind == "episode" }?.season?.takeIf { it in seasons }
            ?: seasons.firstOrNull { it > 0 } ?: seasons.firstOrNull()

    private fun buildPage(t: JSONObject, ready: Ready?) {
        val id = t.getString("id")
        val name = t.getString("name")
        val series = t.getString("kind") == "series"
        val seasons = ints(t.optJSONArray("seasons"))
        val facts = listOfNotNull(
            t.optInt("year").takeIf { it > 0 }?.toString(),
            t.optString("rating").ifEmpty { null },
            if (series) seasons.size.let { n -> "$n season${if (n == 1) "" else "s"}" }
            else t.optLong("runtime_ms").takeIf { it > 0 }?.let { "${it / 60_000} min" },
            strings(t.optJSONArray("genres")).take(3).joinToString(", ").ifEmpty { null },
            strings(t.optJSONArray("studios")).firstOrNull(),
            t.optDouble("community_rating", 0.0).takeIf { it > 0 }?.let { "★ %.1f".format(it) },
            t.optDouble("critic_rating", 0.0).takeIf { it > 0 }?.let { "${it.toInt()}% critics" },
        ).joinToString("  ·  ")
        val crew = listOfNotNull(
            strings(t.optJSONArray("directors")).takeIf { it.isNotEmpty() }?.let { "Directed by ${it.joinToString(", ")}" },
            strings(t.optJSONArray("writers")).takeIf { it.isNotEmpty() }?.let { "Written by ${it.take(3).joinToString(", ")}" },
        ).joinToString("   ·   ")
        val about = listOfNotNull(t.optString("tagline").ifEmpty { null }, t.optString("overview").ifEmpty { null })
            .joinToString("  ")
        onDescribe?.invoke(id, name, facts, if (crew.isEmpty()) about else "$about\n$crew")

        pageRows.clear()
        lastInRow.clear()
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, (Space.XL * dp).toInt()) }
        val actions = row()
        val left = resume.firstOrNull { it.title == id }
        val first = all.firstOrNull { it.id == id }?.first ?: id
        val where = if (left?.kind == "episode") " S${left.season} E${left.episode}" else ""
        val playLabel = when {
            left == null -> "▶ Play"
            left.source == "next" -> "▶ Play$where"
            else -> "▶ Resume$where"
        }
        val play = chip(playLabel) {
            if (left != null) onPlay?.invoke(left.item, left.positionMs, left.heading) else onPlay?.invoke(first, 0, name)
        }
        actions.addView(play)
        if (left != null && left.source != "next") actions.addView(chip("From the start") { onPlay?.invoke(first, 0, name) })
        var liked = t.optBoolean("liked")
        val like = chip(if (liked) "♥ Liked" else "♡ Like") {}
        like.setOnClickListener {
            liked = !liked
            like.text = if (liked) "♥ Liked" else "♡ Like"
            val on = liked
            io.execute { runCatching { telly.like(first, on) } }
        }
        actions.addView(like)
        body.addView(actions)
        t.optJSONArray("on_now")?.optJSONObject(0)?.let { on ->
            val episode = if (series) "S${on.optInt("season")} E${on.optInt("episode")} " else ""
            val number = on.getInt("channel")
            actions.addView(chip("● ${episode}on $number now · Watch live") { onWatchLive?.invoke(number) })
        }

        if (series) {
            val nextRow = row().apply { tag = NEXT_UP }
            val nextHeading = heading("Next up")
            val nextScroll = scroller(nextRow)
            val picked = ready?.nextUp.orEmpty()
            for (e in picked) nextRow.addView(episodeCard(id, e, e.getInt("season")))
            if (picked.isNotEmpty()) {
                body.addView(nextHeading)
                body.addView(nextScroll)
            }

            val covers = row()
            val episodes = row()
            episodesFor = ""
            val coverList = t.optJSONArray("season_covers")
            for (k in seasons.indices) {
                val s = seasons[k]
                val cover = coverList?.optJSONObject(k)
                val image = cover?.optString("id")?.takeIf { cover.optBoolean("poster") && it.isNotEmpty() } ?: id
                covers.addView(card(image, 100, 100, 150, false, if (s == 0) "Specials" else "Season $s",
                    cover?.optString("years") ?: "") {
                    loadEpisodes(id, s, episodes, focusFirst = true)
                }.apply {
                    onFocusChangeListener = chain(onFocusChangeListener) { has -> if (has) loadEpisodes(id, s, episodes) }
                    setOnLongClickListener { seasonMenu(id, s); true }
                })
            }
            body.addView(heading("Seasons"))
            body.addView(scroller(covers))
            body.addView(scroller(episodes).apply { setPadding(0, (Space.M * dp).toInt(), 0, 0) })
            wantSeason = -1
            val start = ready?.season
            if (start != null && ready.episodes != null) {
                episodesFor = "$id/$start"
                episodesTarget = episodes
                askedFor = fillEpisodes(id, start, episodes, ready.episodes)
                askedFor?.let { (covers.getChildAt(seasons.indexOf(start)))?.let { c -> lastInRow[covers] = c } }
            } else start?.let { loadEpisodes(id, it, episodes) }
        }

        val cast = t.optJSONArray("cast")
        if (cast != null && cast.length() > 0) {
            val row = row()
            for (i in 0 until cast.length()) {
                val p = cast.getJSONObject(i)
                row.addView(card(p.getString("id"), if (p.optBoolean("photo")) 84 else 0, 84, 84, true,
                    p.getString("name"), p.optString("role")) {})
            }
            body.addView(heading("Cast"))
            body.addView(scroller(row))
        }

        val similar = t.optJSONArray("similar")
        if (similar != null && similar.length() > 0) {
            val row = row()
            for (i in 0 until similar.length()) {
                val s = similar.getJSONObject(i)
                row.addView(card(s.getString("id"), 120, 120, 180, false, s.getString("name"),
                    s.optInt("year").takeIf { it > 0 }?.toString() ?: "") { openPage(s.getString("id")) })
            }
            body.addView(heading("More like this"))
            body.addView(scroller(row))
        }

        page.removeAllViews()
        page.addView(body)
        page.scrollTo(0, 0)
        // Opened for what's playing: on its episode. Otherwise on Next up, or Play.
        val upNext = body.findViewWithTag<LinearLayout>(NEXT_UP)
        val asked = askedFor
        askedFor = null
        val nextUpOk = wantEpisode == null
        wantEpisode = null
        when {
            asked != null -> asked.post { asked.requestFocus() }
            upNext != null && upNext.childCount > 0 && nextUpOk -> focusRow(upNext)
            else -> play.requestFocus()
        }
    }

    /**
     * A series' Next up: the episode to carry on with, then the rest of its season not yet
     * watched; for a series not started, the first season with any unwatched. On the worker.
     */
    private fun nextUp(series: String, seasons: List<Int>, left: Watchable?): List<JSONObject> {
        val from = left?.takeIf { it.kind == "episode" }
        val order = if (from != null) listOf(from.season) else seasons.filter { it > 0 }
        for (season in order) {
            val got = runCatching { telly.episodes(series, season) }.getOrNull() ?: return emptyList()
            val all = (0 until got.length()).map { got.getJSONObject(it) }
            val start = from?.let { f -> all.indexOfFirst { it.getString("item") == f.item }.coerceAtLeast(0) } ?: 0
            val picked = all.drop(start).filterIndexed { n, e -> (n == 0 && from != null) || !e.optBoolean("seen") }
            if (picked.isNotEmpty()) return picked
        }
        return emptyList()
    }

    private var episodesTarget: LinearLayout? = null
    private var askedFor: View? = null // the card of the episode a page was opened for

    /** A season's episodes into [into]; the card of the episode asked for, if it's here. */
    private fun fillEpisodes(series: String, season: Int, into: LinearLayout, got: org.json.JSONArray,
                             focusFirst: Boolean = false): View? {
        into.removeAllViews()
        var asked: View? = null
        for (i in 0 until got.length()) {
            val e = got.getJSONObject(i)
            val playing = e.getString("item") == wantEpisode
            val c = episodeCard(series, e, season, playing)
            into.addView(c)
            if (playing) asked = c
        }
        if (asked != null) wantEpisode = null else if (focusFirst) focusRow(into)
        return asked
    }

    private fun loadEpisodes(series: String, season: Int, into: LinearLayout, focusFirst: Boolean = false) {
        val key = "$series/$season"
        if (key == episodesFor) {
            if (focusFirst) focusRow(into)
            return
        }
        episodesFor = key
        episodesTarget = into
        io.execute {
            val got = runCatching { telly.episodes(series, season) }.getOrNull() ?: return@execute
            main.post {
                if (episodesFor != key) return@post
                fillEpisodes(series, season, into, got, focusFirst)?.requestFocus()
            }
        }
    }

    private fun episodeCard(series: String, e: JSONObject, season: Int, playing: Boolean = false): View {
        val item = e.getString("item")
        val at = e.optLong("position_ms")
        val sub = listOfNotNull(
            "S$season E${e.getInt("episode")}",
            aired(e.optString("aired")),
            "${e.getLong("runtime_ms") / 60_000} min",
            at.takeIf { it > 0 }?.let { "${it / 60_000} min in" },
        ).joinToString("  ·  ")
        val c = card(item, 200, 200, 112, false, (if (playing) "▶ " else "") + e.getString("name"), sub,
            e.optString("overview"), seen = e.optBoolean("seen"),
            progress = if (at > 0 && !e.optBoolean("seen")) at.toFloat() / e.getLong("runtime_ms").coerceAtLeast(1) else -1f,
        ) { onPlay?.invoke(item, at, e.getString("name")) }
        c.setOnLongClickListener {
            openMenu(Target(item, item, series, e.getString("name"), season, episode = true))
            true
        }
        return c
    }

    /** "20 Jan 2008" from Jellyfin's "2008-01-20"; null when unknown. */
    private fun aired(date: String): String? = runCatching {
        val d = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.UK).parse(date)!!
        java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.UK).format(d)
    }.getOrNull()

    private fun chain(first: View.OnFocusChangeListener?, then: (Boolean) -> Unit) =
        View.OnFocusChangeListener { v, has -> first?.onFocusChange(v, has); then(has) }

    // Small builders

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = s
        textSize = size
        setTextColor(color)
        typeface = (if (bold) this@LibraryPanel.bold else regular) ?: typeface
    }

    private fun heading(s: String) = label(s, Type.BODY, text, bold = true).apply { setPadding(0, (Space.L * dp).toInt(), 0, (Space.S * dp).toInt()) }

    private fun chip(s: String, onClick: () -> Unit) = TextView(context).apply {
        text = s
        textSize = Type.SMALL
        setTextColor(context.resources.getColorStateList(R.color.action_text, context.theme))
        setBackgroundResource(R.drawable.action)
        isFocusable = true
        gravity = Gravity.CENTER
        setPadding((Space.L * dp).toInt(), 0, (Space.L * dp).toInt(), 0)
        typeface = regular ?: typeface
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * dp).toInt()).apply {
            marginEnd = (Space.M * dp).toInt()
        }
        setOnClickListener { onClick() }
    }

    private fun scroller(row: LinearLayout) = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isSmoothScrollingEnabled = false
        addView(row)
    }

    /** A picture with a name under it, focusable; [round]: a person's photo, in a circle. */
    private fun card(image: String, px: Int, w: Int, h: Int, round: Boolean, title: String, sub: String,
                     about: String = "", seen: Boolean = false, progress: Float = -1f,
                     onClick: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = true
        val ring = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke((Stroke.RING * dp).toInt(), 0) }
        val art = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                setColor(Themes.color(context, R.attr.tellyCell))
                if (round) shape = GradientDrawable.OVAL else cornerRadius = Corner.SMALL * dp
            }
            clipToOutline = true
            foreground = if (round) ring else context.getDrawable(R.drawable.up_card)
            isDuplicateParentStateEnabled = true
        }
        val frame = FrameLayout(context).apply { isDuplicateParentStateEnabled = true }
        frame.addView(art, FrameLayout.LayoutParams((w * dp).toInt(), (h * dp).toInt()))
        if (seen) frame.addView(TextView(context).apply {
            text = "✓"
            textSize = Type.CAPTION
            gravity = Gravity.CENTER
            setTextColor(Themes.color(context, R.attr.tellyGround))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
            elevation = 2 * dp
        }, FrameLayout.LayoutParams((22 * dp).toInt(), (22 * dp).toInt(), Gravity.TOP or Gravity.END).apply {
            setMargins(0, (Space.S * dp).toInt(), (Space.S * dp).toInt(), 0)
        })
        if (progress in 0f..1f) { // how far in: a thin bar along the art's foot
            val bar = (Space.XS * dp).toInt()
            frame.addView(View(context).apply { setBackgroundColor(0x99000000.toInt()) },
                FrameLayout.LayoutParams((w * dp).toInt(), bar, Gravity.BOTTOM))
            frame.addView(View(context).apply { setBackgroundColor(accent) },
                FrameLayout.LayoutParams((w * dp * progress).toInt().coerceAtLeast(bar), bar, Gravity.BOTTOM or Gravity.START))
        }
        addView(frame)
        if (px > 0) images()?.primary(image, (px * dp).toInt()) { bmp: Bitmap? -> art.setImageBitmap(bmp) }
        val words = (w * dp).toInt()
        addView(label(title, Type.SMALL, text).apply {
            maxLines = 1; maxWidth = words; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, (Space.XS * dp).toInt(), 0, 0)
        })
        if (sub.isNotEmpty()) addView(label(sub, Type.CAPTION, dim).apply { maxLines = 1; maxWidth = words })
        if (about.isNotEmpty()) {
            val short = if (about.length > 100) about.take(about.lastIndexOf(' ', 98).coerceAtLeast(70)) + "…" else about
            addView(label(short, Type.CAPTION, dim).apply {
                maxLines = 3
                layoutParams = LinearLayout.LayoutParams(words, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (Space.L * dp).toInt()
        }
        alpha = 0.8f
        onFocusChangeListener = View.OnFocusChangeListener { _, has ->
            alpha = if (has) 1f else 0.8f
            if (round) ring.setStroke((Stroke.RING * dp).toInt(), if (has) accent else 0)
        }
        setOnClickListener { onClick() }
    }

    private fun strings(a: JSONArray?): List<String> = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }
    private fun ints(a: JSONArray?): List<Int> = (0 until (a?.length() ?: 0)).map { a!!.getInt(it) }

    fun shutdown() = io.shutdownNow()

    companion object {
        const val LAYOUT = "library_layout"
        private const val NEXT_UP = "next_up"
        const val HELD_REPEATS = 8 // OK's key repeats before a hold counts as a long press
        const val CONTINUE = "Continue"
        val FILTERS = listOf(CONTINUE, "Movies", "Shows")

        /** Under a Continue title: an episode's S·E and name; a film's time left. */
        fun continueNote(w: Watchable): String = when {
            w.kind == "episode" -> "S${w.season} E${w.episode}  ·  ${w.name}"
            w.runtimeMs > w.positionMs && w.positionMs > 0 -> "${(w.runtimeMs - w.positionMs) / 60_000} min left"
            else -> ""
        }
        /** For the details above: how far in, or that it's the next one. */
        fun continueWhere(w: Watchable): String = when {
            w.source == "next" -> "Next episode, from the start"
            w.positionMs > 0 && w.runtimeMs > 0 ->
                "${w.positionMs / 60_000} min in  ·  ${((w.runtimeMs - w.positionMs) / 60_000).coerceAtLeast(0)} min left"
            else -> ""
        }
        val SORTS = listOf("A–Z", "Recent", "Year")
        val CONTINUE_SORTS = listOf("Recent", "A–Z", "Movies first") // Recent: last watched first

        /** As Jellyfin sorts names: past a leading The, A or An. */
        fun sortName(name: String) = name.lowercase().removePrefix("the ").removePrefix("a ").removePrefix("an ")

        fun savedLayout(context: Context): ShelfView.Layout =
            runCatching {
                ShelfView.Layout.valueOf(
                    context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(LAYOUT, null)!!)
            }.getOrDefault(ShelfView.Layout.GRID)
    }
}
