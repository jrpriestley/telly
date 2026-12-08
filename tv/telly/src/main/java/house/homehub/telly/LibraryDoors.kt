package house.homehub.telly

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

/**
 * The guide's Library tab: Continue, Movies and Shows as doors, each a cover with more
 * stacked behind it. Drawn once all their art is in (or after a moment), so no cover
 * changes in view; Movies' and Shows' covers are chosen once while the app runs.
 */
class LibraryDoors(
    private val context: Context,
    private val grid: GuideView,
    private val telly: Telly,
    private val images: () -> Images?,
    private val background: Executor,
    private val continuing: () -> List<Watchable>,
    private val showing: () -> Boolean, // the doors are on screen
    private val heading: () -> Unit, // the guide's details, for the doors
) {
    private val main = Handler(Looper.getMainLooper())

    /** Every film and series, once fetched. */
    var titles: List<Shelved>? = null
        private set

    private val picked = HashMap<String, List<String>>() // Movies' and Shows' covers
    private val art = HashMap<String, Bitmap>()
    private var shown: List<List<String>>? = null
    private var ticket = 0

    /** [keepPlace]: a refresh; the doors stay as they are if their covers haven't changed. */
    fun show(keepPlace: Boolean = false) {
        val titles = titles
        if (keepPlace && titles != null && !grid.doors.isNullOrEmpty() && shown == choices(titles)) return
        heading()
        grid.setList(SHELVES.map { ListRow(it, "own", it, "") }, keepPlace = keepPlace)
        grid.doors = emptyList()
        if (titles == null) {
            background.execute {
                val got = runCatching { telly.library() }.getOrNull() ?: return@execute
                main.post {
                    this.titles = got
                    if (showing()) show(keepPlace = true)
                }
            }
            return
        }
        val px = (context.resources.displayMetrics.heightPixels * 0.5f / 1.5f).toInt()
        val picks = choices(titles)
        val mine = ++ticket
        val left = intArrayOf(picks.sumOf { it.size })
        fun draw() {
            if (mine != ticket || !showing()) return
            shown = picks
            grid.doors = SHELVES.mapIndexed { i, s -> GuideView.Door(s, picks[i].map { art[it] }) }
        }
        main.postDelayed({ if (left[0] > 0) draw() }, WAIT_MS)
        if (left[0] == 0) return draw()
        for (id in picks.flatten()) {
            if (art[id] != null) { if (--left[0] == 0) draw(); continue }
            val images = images() ?: return draw()
            images.primary(id, px) { bmp ->
                if (bmp != null) art[id] = bmp
                if (--left[0] == 0) draw()
            }
        }
    }

    /** How many of [shelf]'s kind there are, for the details: "103 movies". */
    fun count(shelf: String): String =
        titles?.count { it.kind == kindOf(shelf) }?.let { "$it ${shelf.lowercase()}" } ?: ""

    /** Each door's covers: Continue's own titles; for Movies and Shows, chosen once. */
    private fun choices(titles: List<Shelved>) = SHELVES.map { shelf ->
        when (shelf) {
            LibraryPanel.CONTINUE -> continuing().map { it.title }.distinct().take(POSTERS)
            else -> picked.getOrPut(shelf) {
                titles.filter { it.kind == kindOf(shelf) }.shuffled().take(POSTERS).map { it.id }
            }
        }
    }

    private fun kindOf(shelf: String) = if (shelf == "Movies") "movie" else "series"

    companion object {
        val SHELVES = LibraryPanel.FILTERS
        private const val POSTERS = 5
        private const val WAIT_MS = 1_200L
    }
}
