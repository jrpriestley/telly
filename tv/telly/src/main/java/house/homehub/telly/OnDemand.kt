package house.homehub.telly

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.Window
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.Executor

/** The corner over the picture: skip the intro or the credits, or the next episode coming. */
class SkipCorner(private val v: PlayerViews) {
    enum class Kind { NONE, INTRO, CREDITS, NEXT, SLEEP, REMIND }

    var kind = Kind.NONE
        private set

    fun show(k: Kind, text: String = "") {
        kind = k
        v.skipCredits.visibility = if (k == Kind.NONE) View.GONE else View.VISIBLE
        if (k != Kind.NONE) v.skipCredits.text = text
    }
}

/** What the player needs from its screen while on demand. */
interface DemandHost {
    fun card(text: String)
    fun unreachable(error: Throwable, retry: () -> Unit)
    fun showBanner(actions: Boolean)
    fun endDemand()
}

/**
 * Playing a film or episode on demand (Continue watching, the Library). A series goes on:
 * once the credits start, the next episode counts down in the corner; where the credits
 * aren't known, it follows as soon as the episode ends.
 */
class OnDemand(
    private val s: Session,
    private val player: () -> ExoPlayer,
    private val telly: Telly,
    private val io: Executor,
    private val background: Executor,
    private val window: Window,
    private val progress: Progress,
    private val corner: SkipCorner,
    private val channelCard: ChannelCard,
    private val v: PlayerViews,
    private val host: DemandHost,
) {
    private val main = Handler(Looper.getMainLooper())
    private var next: Watchable? = null
    private var cancelled = false
    private var shownAt = 0L

    /** OK on the credits plays the next episode. */
    val nextReady get() = next != null && !cancelled

    fun start(w: Watchable, atMs: Long = w.positionMs) {
        s.parked = null
        s.parkedLast = false
        channelCard.drop()
        channelCard.hideSlate()
        progress.flush()
        val ticket = ++s.tuning
        host.card("Loading ${w.heading}…")
        io.execute {
            val result = runCatching { telly.demand(w.item, atMs) }
            main.post {
                if (ticket != s.tuning) return@post
                result.onSuccess { load(it) }.onFailure { host.unreachable(it) { start(w, atMs) } }
            }
        }
    }

    fun playNext() {
        val n = next ?: return
        next = null
        corner.show(SkipCorner.Kind.NONE)
        progress.flush() // at its end: Jellyfin marks it played
        start(n, 0)
    }

    /** Back on the countdown: no next episode. */
    fun cancelNext() {
        cancelled = true
        corner.show(SkipCorner.Kind.NONE)
    }

    /** Leaving on demand: kept, so Back goes back to it at its place. */
    fun park() {
        val d = s.demand ?: return
        progress.flush()
        s.parked = d.item to progress.inDemand(d)
        s.parkedLast = true
    }

    fun inCredits(d: Demand) = d.item.creditsMs > 0 && progress.inDemand(d) >= d.item.creditsMs

    /** Each second on demand: the next episode's countdown, or the end. */
    fun tick(d: Demand) {
        val ended = player().playbackState == Player.STATE_ENDED
        val n = next
        // Credits not known: nothing to count down over, so the next one follows at the end.
        if (n != null && !cancelled && ended && d.item.creditsMs <= 0) return playNext()
        if (n != null && !cancelled && !s.guideOpen && (ended || inCredits(d))) {
            val shown = SystemClock.uptimeMillis()
            if (shownAt == 0L) shownAt = shown
            val left = COUNTDOWN_S - ((shown - shownAt) / 1000).toInt()
            if (left <= 0) return playNext()
            corner.show(SkipCorner.Kind.NEXT, "Next: S${n.season} E${n.episode}  ▸  $left")
        } else if (ended) {
            host.endDemand()
        }
    }

    private fun load(got: Demand) {
        val play = got.play ?: return host.card("Can't play this")
        s.demand = got
        next = null
        cancelled = false
        shownAt = 0L
        if (got.item.kind == "episode") {
            val ticket = s.tuning
            background.execute {
                val following = runCatching { telly.next(got.item.item) }.getOrNull()
                main.post { if (ticket == s.tuning) next = following }
            }
        }
        s.live = false
        v.card.visibility = View.GONE
        val item = MediaItem.Builder().setUri(play.url)
            .apply { if (play.method == "transcode") setMimeType(MimeTypes.APPLICATION_M3U8) }
            .build()
        val p = player()
        p.setMediaItem(item, (got.offsetMs - play.startsAtMs).coerceAtLeast(0))
        p.prepare()
        p.playWhenReady = true
        Screen.match(window, play.fps)
        host.showBanner(actions = false)
    }

    private companion object {
        const val COUNTDOWN_S = 10
    }
}
