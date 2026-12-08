package house.homehub.telly

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.Executor

/** What the guide needs from the player: tuning, and where the picture goes. */
interface GuideHost {
    fun tune(at: Long? = null, quiet: Boolean = false)
    fun returnTo(was: Before)
    fun watchingNumber(): Int
    fun onDemandRow(): GuideRow?
    fun resumeParked()
    fun layoutVideo()
    fun showIdent()
}

/**
 * The guide (spec, "The guide"): its tabs and views, the grid and its details and
 * preview, Continue, the Library, Search and Settings. Its data is kept here, fetched
 * ahead, so it opens at once.
 */
class GuideController(
    private val activity: Activity,
    private val s: Session,
    private val v: PlayerViews,
    private val telly: Telly,
    private val player: () -> ExoPlayer,
    private val images: () -> Images?,
    private val background: Executor,
    private val progress: Progress,
    private val onDemand: OnDemand,
    private val banner: Banner,
    private val channelCard: ChannelCard,
    private val corner: SkipCorner,
    private val dressing: Dressing,
    private val reminders: Reminders,
    private val host: GuideHost,
) {
    private val main = Handler(Looper.getMainLooper())
    private var guide: Guide? = null
    private var guideFetched = 0L
    private var guideFrom: Long? = null // the guide was opened earlier than now: from then
    private var guideTab = 0 // the guide's tab, which becomes the view when something is chosen in it
    private var closePressed = false // Back or Menu went down inside the guide
    private var previewing = false // the preview follows the highlight, not what was watched
    private var resumeList: List<Watchable> = emptyList() // Continue watching, as last fetched
    private val library: LibraryPanel
    private val searchPage: SearchPage
    private val doors: LibraryDoors

    init {
        v.grid.reminded = { channel, start -> reminders.has(channel, start) }
        doors = LibraryDoors(activity, v.grid, telly, images, background, { continuing() }, { doorsShowing() }) {
            clearDetails(LIBRARY)
        }
        v.settings.onDescribe = { title, line ->
            v.previewArt.visibility = View.GONE
            v.gSubtitle.text = ""
            v.gAbout.text = ""
            v.gTitle.text = title
            v.gWhen.text = line
        }
        v.settings.onBackdrop = { v.grid.invalidate(); v.gBackdrop.invalidate() }
        v.settings.onTheme = { theme ->
            Themes.choose(activity, theme)
            // Made again in the new colours; it comes back to Settings to compare.
            activity.getPreferences(Context.MODE_PRIVATE).edit().putBoolean(REOPEN_THEMES, true).apply()
            activity.recreate()
        }
        v.grid.setClock(telly::serverNow)
        v.grid.onFocus = { airing -> easeDetails(); guideFocus(airing) }
        v.grid.onView = { i ->
            showGuideTab(i, focusBox = false) // passing through: OK types
            val dir = v.grid.slideIn
            if (dir != 0 && v.settings.visibility == View.VISIBLE) slideIn(v.settings, dir)
        }
        v.grid.onListFocus = { i -> easeDetails(); listFocus(i) }
        v.grid.onListTop = {
            (guideTab == searchTab).also { if (it) searchPage.focusBox() }
        }
        library = LibraryPanel(activity, v.libraryHost, telly, images)
        library.onDescribe = { id, name, facts, about -> describeTitle(id, name, facts, about) }
        library.onPlay = { item, at, heading -> playFromLibrary(item, at, heading) }
        library.onWatchLive = { number -> watchLive(number) }
        searchPage = SearchPage(activity, v.gSearch, v.grid, { guide?.rows ?: emptyList() }, telly::serverNow) {
            s.guideOpen && guideTab == searchTab
        }
    }

    fun useFonts(regular: Typeface, bold: Typeface) {
        library.useFonts(regular, bold)
        v.settings.setFonts(regular, bold)
        fonts = regular to bold
    }

    fun shutdown() = library.shutdown()

    /** Every so often, the guide's data again. */
    fun refreshIfStale() {
        if (telly.serverNow() - guideFetched > GUIDE_REFRESH_MS) fetch()
    }

    /** A key while the guide is open; null: Android's own handling. */
    fun key(event: KeyEvent): Boolean? {
        if (s.guideOpen && searchPage.typing) {
            // Typing: the box has the keys, but for leaving it and ⏪ ⏩ (the next view).
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        searchPage.leaveBox()
                        v.grid.switchView(if (event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -1 else +1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_UP) searchPage.leaveBox()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.action == KeyEvent.ACTION_UP) searchPage.toGrid()
                    return true
                }
            }
            return null
        }
        return guideKey(event)
    }

    var backToLibrary = false // the guide key reopens the Library, where play started
    private var lastGuideView: String? = null // by name: views come and go with Settings

    /** Opens the guide; with [inLibrary], on the Library, opened as that says. */
    fun open(inLibrary: (LibraryPanel.() -> Unit)? = null) {
        if (s.guideOpen || s.lineup == null) return
        val libraryAt = inLibrary ?: if (backToLibrary) ({ open() }) else null
        backToLibrary = false
        channelCard.hideSlate()
        s.guideOpen = true
        closePressed = false
        banner.close()
        s.before = Before(s.index, s.live, progress.position(), player().isPlaying, s.demand?.let { it.item to progress.inDemand(it) })
        previewing = false
        showLegend()
        v.guide.visibility = View.VISIBLE
        v.grid.requestFocus()
        corner.show(SkipCorner.Kind.NONE)
        searchPage.hide()
        v.settings.visibility = View.GONE
        // A channel view reopens as left; Continue, Search and Settings don't: the guide comes back to
        // the view CH+ CH− go through.
        val reopen = if (libraryAt != null) libraryTab
            else s.lineup!!.tabs.indexOfFirst { it.name == lastGuideView }.takeIf { it >= 0 }
                ?: s.tab.takeIf { it in s.lineup!!.tabs.indices } ?: 0
        guideTab = reopen
        showTabs(reopen)
        if (reopen < s.lineup!!.tabs.size) {
            v.grid.setList(null)
            guide?.let { v.grid.setRows(rowsOf(reopen), it.to, host.watchingNumber(), keep = false) }
            val at = if (!s.live && s.demand == null && s.now != null) progress.position() else telly.serverNow()
            v.grid.openAt(host.watchingNumber(), at)
            if (at < (guide?.from ?: 0L) + HALF_HOUR_MS) {
                guideFrom = at
                fetch()
            }
        } else {
            showGuideTab(reopen, focusBox = false)
        }
        libraryAt?.let { showLibrary(it) }
        fetchResume()
        v.preview.post { host.layoutVideo() } // the picture into the preview, once laid out
    }

    /** Back: to what was playing before, as it was. OK on something on now: watch it. */
    fun closeGuide(restore: Boolean) {
        if (!s.guideOpen) return
        s.guideOpen = false
        lastGuideView = s.lineup?.tabs?.getOrNull(guideTab)?.name
        guideFrom = null
        library.close()
        searchPage.hide()
        main.removeCallbacks(previewFocused)
        main.removeCallbacks(describeFocused)
        main.removeCallbacks(tintFocused)
        v.guide.visibility = View.GONE
        v.previewArt.visibility = View.GONE
        host.layoutVideo()
        val was = s.before
        s.before = null
        if (!restore && was != null && was.index != s.index) s.previousIndex = was.index
        if (restore && was != null) host.returnTo(was) else banner.show(actions = false)
    }

    private fun guideFocus(airing: Airing) {
        val ch = v.grid.focusedChannel() ?: return
        v.gChannel.text = "${ch.number}   ${ch.name}"
        v.gTitle.text = when {
            airing.isOff -> "Off air"
            airing.kind == "episode" -> airing.series
            else -> airing.name
        }
        v.gSubtitle.text = when {
            airing.through.endsWith("shows") -> "Short episodes  ·  ${airing.through}"
            airing.through.isNotEmpty() -> "S${airing.season} E${airing.episode} – ${airing.through}"
            airing.kind == "episode" -> "S${airing.season} E${airing.episode}  ${airing.name}"
            airing.isOff -> ""
            else -> listOfNotNull(airing.year.takeIf { it > 0 }?.toString(), airing.rating.ifEmpty { null })
                .joinToString("  ·  ")
        }
        val t = telly.serverNow()
        val length = span(airing.end - airing.start)
        v.gWhen.text = if (airing.end <= t) {
            "${clock(airing.start)} – ${clock(airing.end)}   ·   $length   ·   ended ${span(t - airing.end)} ago"
        } else if (airing.start <= t) {
            "${clock(airing.start)} – ${clock(airing.end)}   ·   on now, ${span(airing.end - t)} left"
        } else {
            "${clock(airing.start)} – ${clock(airing.end)}   ·   $length   ·   in ${span(airing.start - t)}"
        }
        v.gAbout.text = ""
        main.removeCallbacks(previewFocused)
        main.removeCallbacks(describeFocused)
        main.postDelayed(describeFocused, 300)
        main.removeCallbacks(tintFocused)
        main.postDelayed(tintFocused, 300)
        main.postDelayed(previewFocused, PREVIEW_REST_MS) // resting, not scrolling past
    }

    private val tintFocused = Runnable {
        val airing = v.grid.focused()
        dressing.guide(if (airing == null || airing.isOff) "" else airing.title)
    }

    private val describeFocused = Runnable {
        val airing = v.grid.focused() ?: return@Runnable
        if (airing.item.isEmpty()) return@Runnable
        background.execute {
            val about = runCatching { telly.about(airing.item) }.getOrNull() ?: return@execute
            main.post { if (v.grid.focused() == airing) v.gAbout.text = about }
        }
    }

    /** The preview follows the highlight: live for what's on now, art for what's later. */
    private val previewFocused = Runnable {
        if (!previewing) return@Runnable
        val airing = v.grid.focused() ?: return@Runnable
        val ch = v.grid.focusedChannel() ?: return@Runnable
        val lineup = s.lineup ?: return@Runnable
        val t = telly.serverNow()
        if (airing.start <= t && t < airing.end) {
            v.previewArt.visibility = View.GONE
            val was = s.before
            val target = lineup.channels.indexOfFirst { it.number == ch.number }
            when {
                ch.number == 0 -> if (was?.onDemand != null) host.returnTo(was)
                was != null && was.onDemand == null && target == was.index -> host.returnTo(was)
                target >= 0 && (target != s.index || s.demand != null) -> {
                    s.index = target
                    s.live = true
                    host.tune(quiet = true)
                }
            }
        } else {
            val width = v.preview.width
            images()?.backdrop(airing.title, width) { art ->
                if (v.grid.focused() != airing || !s.guideOpen) return@backdrop
                if (art != null) {
                    v.previewArt.setImageBitmap(art)
                    v.previewArt.visibility = View.VISIBLE
                } else {
                    v.previewArt.visibility = View.GONE
                }
            }
        }
    }

    /** A view's rows of the guide, in the view's order. */
    private fun rowsOf(i: Int): List<GuideRow> {
        val byNumber = guide?.rows?.associateBy { it.channel.number } ?: return emptyList()
        val rows = s.lineup?.tabs?.getOrNull(i)?.numbers?.mapNotNull { byNumber[it] } ?: emptyList()
        val favourites = s.lineup?.tabs?.getOrNull(i)?.favourites == true
        return listOfNotNull(host.onDemandRow().takeIf { rows.isNotEmpty() && !favourites }) + rows
    }

    /** The guide's tabs: the views, then Continue watching and Search. */
    private fun tabNames(): List<String> = s.lineup!!.tabs.mapIndexed { i, t ->
        if (i == channelView && viewChoices().size > 1) "${t.name}  ▾" else t.name
    } + listOf(CONTINUE, LIBRARY, SEARCH, SettingsView.NAME)

    /** The channel views (not Favourites): one shows on the row, the rest in the views menu. */
    private fun viewChoices(): List<Int> = s.lineup!!.tabs.indices.filter { !s.lineup!!.tabs[it].favourites }
    private var channelView = 0
    private val viewsMenu by lazy { ChoiceMenu(activity, v.guide.parent as ViewGroup).also { m -> fonts?.let { m.useFonts(it.first, it.second) } } }
    private var fonts: Pair<Typeface, Typeface>? = null
    private var viewsHeld = false // Guide is held in the guide: the views menu, not closing

    private fun openViewsMenu() {
        val choices = viewChoices()
        viewsMenu.show("Views", choices.map { i ->
            s.lineup!!.tabs[i].name to {
                channelView = i
                showTabs(i)
                v.grid.leaveTabs()
                showGuideTab(i)
            }
        }, focus = choices.indexOf(channelView).coerceAtLeast(0))
    }

    /** Library first (a key feature, in the accent), then the views, then the rest, divided. */
    private fun showTabs(chosen: Int) {
        if (chosen in viewChoices()) channelView = chosen
        v.grid.setViews(tabNames(), chosen, order = tabOrder(), dividers = tabDividers(), featured = libraryTab)
    }

    private fun tabOrder(): List<Int> = listOf(libraryTab) + channelTabs() + listOf(continueTab, searchTab, settingsTab)

    /** On the row: the chosen channel view, then Favourites. */
    private fun channelTabs(): List<Int> =
        listOf(channelView) + s.lineup!!.tabs.indices.filter { s.lineup!!.tabs[it].favourites }

    private fun tabDividers(): Set<Int> = setOf(libraryTab, channelTabs().last())

    private var viewCount = -1 // the lineup's views when the tabs were last placed

    /** Continue, Library, Search and Settings come after the views: when views come or go
     *  (Live TV or Pluto TV turned on or off), the tab that's open stays open. */
    private fun keepTabsAfter(views: Int) {
        val was = viewCount
        viewCount = views
        if (was < 0 || was == views) return
        if (guideTab >= was) guideTab += views - was
        else if (guideTab >= views) guideTab = 0
        if (channelView >= views) channelView = 0
    }

    private val continueTab get() = s.lineup!!.tabs.size
    private val libraryTab get() = s.lineup!!.tabs.size + 1
    private val searchTab get() = s.lineup!!.tabs.size + 2
    private val settingsTab get() = s.lineup!!.tabs.size + 3

    private var detailsAt = 0L

    /** The details ease in when the focus moves, unless a key is held. */
    private fun easeDetails() {
        val now = SystemClock.uptimeMillis()
        val held = now - detailsAt < HELD_MS
        detailsAt = now
        v.gDetails.animate().cancel()
        if (held) {
            v.gDetails.alpha = 1f
            return
        }
        v.gDetails.alpha = 0.4f
        v.gDetails.animate().alpha(1f).setDuration(EASE_MS).start()
    }

    /** [view] comes in from the side a view change went: -1 left, 1 right. */
    private fun slideIn(view: View, dir: Int) {
        view.alpha = 0f
        view.translationX = dir * Space.XL * view.resources.displayMetrics.density
        view.animate().alpha(1f).translationX(0f).setDuration(EASE_MS)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun showGuideTab(i: Int, focusBox: Boolean = true) {
        guideTab = i
        library.close()
        searchPage.hide()
        v.settings.visibility = View.GONE
        when (i) {
            continueTab -> showContinue()
            libraryTab -> showDoors()
            searchTab -> {
                clearDetails("")
                searchPage.show(focusBox)
            }
            settingsTab -> showSettings()
            else -> {
                v.grid.setList(null)
                v.grid.emptyText = if (s.lineup?.tabs?.getOrNull(i)?.favourites == true)
                    "No favourites yet. Press OK while watching, then ♡ Like." else null
                guide?.let { v.grid.setRows(rowsOf(i), it.to, host.watchingNumber(), keep = false) }
            }
        }
    }

    // Library: two doors, Movies and Shows, each a few random posters


    /** The Library in place of the grid, below the tabs. */
    private fun showLibrary(how: LibraryPanel.() -> Unit) {
        clearDetails(LIBRARY)
        v.grid.setList(emptyList())
        library.how()
    }

    private fun leaveLibrary() {
        library.close()
        showDoors()
        v.grid.requestFocus()
    }

    private var describedId = "" // the Library's title in the details, for its art

    private fun describeTitle(id: String, name: String, facts: String, about: String) {
        easeDetails()
        if (id != describedId) {
            describedId = id
            dressing.guide(id) { it == describedId && s.guideOpen && library.isOpen }
        }
        v.gChannel.text = LIBRARY
        v.gTitle.text = name
        v.gSubtitle.text = facts
        v.gWhen.text = ""
        v.gAbout.text = about
    }

    /** From a Library page: that channel, live; what was on demand is kept for Back. */
    private fun watchLive(number: Int) {
        val target = s.lineup?.channels?.indexOfFirst { it.number == number } ?: return
        if (target < 0) return
        parkWatched()
        closeGuide(restore = false)
        s.index = target
        s.demand = null
        s.live = true
        host.tune()
        host.showIdent()
    }

    private fun playFromLibrary(item: String, atMs: Long, heading: String) {
        closeGuide(restore = false)
        backToLibrary = true
        onDemand.start(Watchable(item, "", "movie", heading, "", 0, 0, 0, "", 0, 0, 0), atMs)
    }

    /** Jellyfin's Continue Watching and Next Up: Continue less what was left on a channel. */
    private fun continuing() = resumeList.filter { it.source != "channel" }.sortedByDescending { it.at }

    private fun doorsShowing() = s.guideOpen && guideTab == libraryTab && !library.isOpen

    private fun showDoors(keepPlace: Boolean = false) = doors.show(keepPlace)

    /** After a theme change: the guide again, on the theme page. */
    private fun reopenThemes() {
        val prefs = activity.getPreferences(Context.MODE_PRIVATE)
        if (guide == null || s.lineup == null || !prefs.getBoolean(REOPEN_THEMES, false)) return
        prefs.edit().putBoolean(REOPEN_THEMES, false).apply()
        open()
        showTabs(settingsTab)
        showGuideTab(settingsTab)
        v.grid.focusTabs(false)
        v.settings.reset(focusTheme = true)
    }

    private fun showSettings() {
        clearDetails(SettingsView.NAME)
        v.grid.setList(emptyList())
        v.settings.about = "telly ${BuildConfig.VERSION_NAME}   ·   " +
            (s.lineup?.let { "server ${it.server.ifEmpty { "?" }}   ·   room ${it.room}" } ?: "")
        v.settings.reset()
        v.settings.visibility = View.VISIBLE
        enterSettings()
    }

    private fun enterSettings() {
        v.grid.focusTabs(false)
        v.settings.enter()
    }

    // Continue watching

    private fun fetchResume() {
        background.execute {
            val got = runCatching { telly.resume() }.getOrNull() ?: return@execute
            main.post {
                resumeList = got
                if (s.guideOpen && guideTab == continueTab) v.grid.setList(resumeRows(), NOTHING_LEFT, keepPlace = true)
                if (doorsShowing()) showDoors(keepPlace = true)
            }
        }
    }

    /** Continue: what's paused on demand first, whatever its time, then what was left part-way. */
    private fun continueItems(): List<Watchable> {
        val paused = s.parked?.let { (w, at) -> w.copy(positionMs = at) }
        return listOfNotNull(paused) + resumeList.filter { it.item != paused?.item }
    }

    private fun resumeRows(): List<ListRow> = continueItems().mapIndexed { i, w ->
        val end = (if (w.creditsMs > 0) w.creditsMs else w.runtimeMs).coerceAtLeast(1)
        val tile = when {
            i == 0 && s.parked != null -> "Paused"
            w.source == "next" -> "Next episode"
            else -> "${span((end - w.positionMs).coerceAtLeast(0))} left"
        }
        ListRow(tile, "own", w.heading, w.detail,
            if (w.source == "next" || w.positionMs <= 0) -1f else w.positionMs.toFloat() / end)
    }

    private fun showContinue() {
        clearDetails(CONTINUE)
        v.grid.setList(resumeRows(), NOTHING_LEFT)
        fetchResume()
    }

    // Search: the next day of this room's channels, from the guide in memory

    private fun clearDetails(heading: String) {
        v.gChannel.text = heading
        v.gTitle.text = ""
        v.gSubtitle.text = ""
        v.gWhen.text = ""
        v.gAbout.text = ""
        v.previewArt.visibility = View.GONE
        main.removeCallbacks(describeFocused)
        dressing.guide("") // a list tab has no programme behind its details
        describedId = ""
    }

    /** The details and the art follow the list's highlight. */
    private fun listFocus(i: Int) {
        main.removeCallbacks(previewFocused)
        main.removeCallbacks(describeFocused)
        if (guideTab == libraryTab) {
            val shelf = LibraryDoors.SHELVES.getOrNull(i) ?: return
            v.gTitle.text = shelf
            v.gSubtitle.text = if (shelf == LibraryPanel.CONTINUE) "${continuing().size} to carry on with"
            else doors.count(shelf)
            v.gWhen.text = ""
            v.gAbout.text = ""
            return
        }
        val (title, heading, detail, whenText, item) = when (guideTab) {
            continueTab -> continueItems().getOrNull(i)?.let { w ->
                val end = if (w.creditsMs > 0) w.creditsMs else w.runtimeMs
                Details(w.title, w.heading, w.detail,
                    "${span(w.positionMs)} in   ·   ${span((end - w.positionMs).coerceAtLeast(0))} left",
                    w.item)
            }
            searchTab -> searchPage.hits.getOrNull(i)?.let { (ch, a) ->
                val t = telly.serverNow()
                Details(a.title, if (a.kind == "episode") a.series else a.name,
                    if (a.kind == "episode") "S${a.season} E${a.episode}  ${a.name}" else "",
                    "${ch.number} ${ch.name}   ·   ${day(a.start)}${clock(a.start)} – ${clock(a.end)}" +
                        (if (a.start <= t) "   ·   on now" else ""),
                    a.item)
            }
            else -> null
        } ?: return
        if (guideTab == continueTab) v.gChannel.text = CONTINUE else v.gChannel.text = ""
        v.gTitle.text = heading
        v.gSubtitle.text = detail
        v.gWhen.text = whenText
        v.gAbout.text = ""
        if (guideTab == continueTab && item.isNotEmpty()) {
            background.execute {
                val about = runCatching { telly.about(item) }.getOrNull() ?: return@execute
                main.post { if (v.grid.focusedListRow() == i && guideTab == continueTab) v.gAbout.text = about }
            }
        }
        if (!previewing) return // the window keeps to what's being watched
        images()?.backdrop(title, v.preview.width) { art ->
            if (!s.guideOpen || !previewing || v.grid.focusedListRow() != i) return@backdrop
            if (art != null) v.previewArt.setImageBitmap(art)
            v.previewArt.visibility = if (art != null) View.VISIBLE else View.GONE
        }
    }

    private data class Details(val title: String, val heading: String, val detail: String,
                               val whenText: String, val item: String)

    private fun chooseInList(i: Int) {
        when (guideTab) {
            libraryTab -> {
                val shelf = LibraryDoors.SHELVES.getOrNull(i) ?: return
                showLibrary { open(shelfName = shelf) }
            }
            continueTab -> {
                val w = continueItems().getOrNull(i) ?: return
                closeGuide(restore = false)
                onDemand.start(w)
            }
            searchTab -> {
                val (ch, a) = searchPage.hits.getOrNull(i) ?: return
                val t = telly.serverNow()
                val view = viewWith(ch.number)
                if (a.start <= t) {
                    val target = s.lineup!!.channels.indexOfFirst { it.number == ch.number }
                    if (target < 0) return
                    s.tab = view
                    activity.getPreferences(Context.MODE_PRIVATE).edit().putString("view", s.lineup!!.tabs[s.tab].name).apply()
                    s.index = target
                    s.live = true
                    host.tune(quiet = true)
                    closeGuide(restore = false)
                } else {
                    guideTab = view
                    searchPage.hide()
                    showTabs(view)
                    v.grid.setList(null)
                    guide?.let { v.grid.setRows(rowsOf(view), it.to, host.watchingNumber(), keep = false) }
                    v.grid.focusAiring(ch.number, a.start)
                }
            }
        }
    }

    /** The view to show a channel in: the one ▲ ▼ are going through if it has it. */
    private fun viewWith(number: Int): Int {
        val tabs = s.lineup!!.tabs
        if (number in tabs[s.tab].numbers) return s.tab
        return tabs.indexOfFirst { number in it.numbers }.coerceAtLeast(0)
    }

    private fun chooseInGuide() {
        if (guideTab == searchTab && (v.grid.onTabRow() || searchPage.hits.isEmpty())) return searchPage.focusBox()
        if (guideTab == settingsTab) return enterSettings()
        if (v.grid.onTabRow()) return v.grid.leaveTabs()
        v.grid.focusedListRow()?.let { return chooseInList(it) }
        if (v.grid.inList()) return
        val airing = v.grid.focused() ?: return
        val ch = v.grid.focusedChannel() ?: return
        if (ch.number == 0) return chooseOnDemand()
        val t = telly.serverNow()
        if (airing.start > t && !airing.isOff) return offerReminder(ch, airing)
        watchInGuide(ch, airing, t)
    }

    /** OK on a later programme: a reminder (or its cancelling) first, or watching it now. */
    private fun offerReminder(ch: Channel, airing: Airing) {
        val set = reminders.has(ch.number, airing.start)
        val name = if (airing.kind == "episode") airing.series else airing.name
        val remind = if (set) "Cancel reminder" to { reminders.remove(ch.number, airing.start) }
        else "Remind me at ${clock(airing.start)}" to { reminders.add(Reminder(ch.number, airing.start, name)) }
        viewsMenu.show(name, listOf(
            remind.first to { remind.second(); v.grid.invalidate() },
            "Watch from the start now" to { watchInGuide(ch, airing, telly.serverNow()) },
        ))
    }

    private fun watchInGuide(ch: Channel, airing: Airing, t: Long) {
        s.tab = guideTab // CH+ CH− now go through the view it was chosen in
        activity.getPreferences(Context.MODE_PRIVATE).edit().putString("view", s.lineup!!.tabs[s.tab].name).apply()
        main.removeCallbacks(previewFocused)
        parkWatched()
        if (airing.start <= t && t < airing.end) {
            previewing = true
            previewFocused.run() // tuned, if it wasn't yet
        } else {
            // Earlier or later: that programme, from its start, behind or ahead of live.
            val target = s.lineup!!.channels.indexOfFirst { it.number == ch.number }
            if (target < 0) return
            s.index = target
            s.live = false
            host.tune(airing.start, quiet = true)
        }
        closeGuide(restore = false)
    }

    private fun chooseOnDemand() {
        val was = s.before
        if (was?.onDemand != null) return closeGuide(restore = true) // back to it, where it was
        closeGuide(restore = false)
        host.resumeParked()
    }

    /** Leaving what was watched for a channel: on demand is kept, so Back returns to it. */
    private fun parkWatched() {
        val od = s.demand?.let { it.item to progress.inDemand(it) } ?: s.before?.onDemand ?: return
        progress.flush()
        s.parked = od
        s.parkedLast = true
    }

    /** ⏯ in the guide: the preview shows what was being watched, or follows the highlight. */
    private fun togglePreview() {
        val was = s.before ?: return
        main.removeCallbacks(previewFocused)
        previewing = !previewing
        if (previewing) {
            val d = s.demand
            s.before = was.copy(
                position = if (d == null) progress.position() else was.position,
                playing = player().isPlaying,
                onDemand = d?.let { it.item to progress.inDemand(it) } ?: was.onDemand,
            )
            if (d != null) player().pause() // kept at its place for Watching
            previewFocused.run()
            v.grid.focusedListRow()?.let { listFocus(it) }
        } else {
            v.previewArt.visibility = View.GONE
            host.returnTo(s.before!!)
        }
        showLegend()
    }

    private fun showLegend() {
        v.previewLegend.text = if (previewing) "Preview  ·  ⏯ back to watching" else "Watching  ·  ⏯ preview"
    }


    /** The guide's keys: ▲ ▼ ◀ ▶ move, OK watches, Back or Menu goes back. */
    private fun guideKey(event: KeyEvent): Boolean? {
        val down = event.action == KeyEvent.ACTION_DOWN
        val guideButton = event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_GUIDE
        if (guideButton && (viewsHeld || (down && event.repeatCount > 0))) {
            // Held: the views menu, and its release doesn't close the guide.
            if (down && !viewsHeld && (event.isLongPress || event.repeatCount >= HELD_REPEATS)) {
                viewsHeld = true
                closePressed = false
                openViewsMenu()
            }
            if (!down) viewsHeld = false
            return true
        }
        if (viewsMenu.isOpen) return viewsMenu.key(event)
        val closing = event.keyCode == KeyEvent.KEYCODE_BACK || guideButton
        if (closing) {
            // Close on the release of a press made in the guide: the release of the press
            // that opened it comes here too, and mustn't shut it again.
            if (down && event.repeatCount == 0) closePressed = true
            if (!down && closePressed && !event.isCanceled) {
                closePressed = false
                when {
                    library.isOpen && event.keyCode == KeyEvent.KEYCODE_BACK -> if (!library.back()) leaveLibrary()
                    event.keyCode == KeyEvent.KEYCODE_BACK && v.grid.awayFromNow -> v.grid.toNow()
                    else -> closeGuide(restore = true)
                }
            }
            return true
        }
        if (guideTab == settingsTab && v.settings.focused) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (down && event.repeatCount == 0) {
                        v.settings.leave()
                        v.grid.switchView(if (event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -1 else 1)
                    }
                    return true
                }
                in PREVIEW_KEYS -> {
                    if (down && event.repeatCount == 0) togglePreview()
                    return true
                }
            }
            return v.settings.key(event)
        }
        if (library.isOpen) {
            val step = when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND -> -1
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 1
                else -> 0
            }
            if (step != 0) {
                if (down && event.repeatCount == 0) {
                    leaveLibrary()
                    v.grid.switchView(step)
                }
                return true
            }
            if (event.keyCode in PREVIEW_KEYS) {
                if (down && event.repeatCount == 0) togglePreview()
                return true
            }
            return library.key(event)
        }
        if (!down) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> v.grid.moveRow(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> v.grid.moveRow(+1)
            KeyEvent.KEYCODE_CHANNEL_UP -> v.grid.pageRows(-1)
            KeyEvent.KEYCODE_CHANNEL_DOWN -> v.grid.pageRows(+1)
            KeyEvent.KEYCODE_DPAD_LEFT -> v.grid.moveTime(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> v.grid.moveTime(+1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (event.repeatCount == 0) v.grid.switchView(-1)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (event.repeatCount == 0) v.grid.switchView(+1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                if (event.repeatCount == 0) chooseInGuide()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (event.repeatCount == 0) togglePreview()
        }
        return true
    }


    /** The next day of every channel, into memory, ready for the guide. */
    fun fetch() {
        val lineup = s.lineup ?: return
        keepTabsAfter(lineup.tabs.size)
        guideFetched = telly.serverNow()
        val from = guideFrom ?: (telly.serverNow() - GuideView.LOOK_BACK_MS)
        background.execute {
            val got = runCatching { telly.guide(lineup, GUIDE_HOURS, from) }.getOrNull() ?: return@execute
            main.post {
                guide = got
                showTabs(guideTab)
                main.post { reopenThemes() }
                if (guideTab < lineup.tabs.size) {
                    v.grid.setRows(rowsOf(guideTab), got.to, host.watchingNumber(), keep = s.guideOpen)
                } else {
                    v.grid.setRows(rowsOf(s.tab), got.to, host.watchingNumber(), keep = false)
                }
            }
        }
    }


    /** What's on [ch] now, from the guide in memory. */
    fun airingNow(ch: Channel): Airing? {
        val t = telly.serverNow()
        return guide?.rows?.firstOrNull { it.channel.number == ch.number }?.airings?.firstOrNull { it.start <= t && t < it.end }
    }

    private companion object {
        const val GUIDE_HOURS = 24
        const val HALF_HOUR_MS = 30 * 60_000L
        const val GUIDE_REFRESH_MS = 15 * 60_000L
        const val PREVIEW_REST_MS = 700L
        const val HELD_MS = 150L // presses closer than this: a key held, so no easing
        const val EASE_MS = 100L
        const val CONTINUE = "Continue"
        const val REOPEN_THEMES = "reopen_themes"
        const val SEARCH = "Search"
        const val LIBRARY = "Library"
        const val HELD_REPEATS = 8 // a key's repeats before a hold counts as a long press
        val PREVIEW_KEYS = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)
        const val NOTHING_LEFT = "Nothing left part-way. What you stop part-way shows here."
    }
}
