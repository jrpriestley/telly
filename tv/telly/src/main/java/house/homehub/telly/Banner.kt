package house.homehub.telly

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.roundToInt

/** The banner over the picture: what's on, how far in, Up next, and the actions. */
class Banner(
    private val context: Context,
    private val s: Session,
    private val v: PlayerViews,
    private val player: () -> ExoPlayer,
    private val telly: Telly,
    private val progress: Progress,
    private val dressing: Dressing,
    private val images: () -> Images?,
    private val background: Executor,
    private val channelName: () -> String,
) {
    private val main = Handler(Looper.getMainLooper())


    private val hide = Runnable {
        if (player().isPlaying || s.now?.play == null) close()
    }

    /** Whether the focus is on the banner's controls: the actions or an Up next card. */
    fun controlsFocused() = v.actions.hasFocus() || v.upNext.hasFocus()

    /** Up and staying: false from the moment it starts to leave. */
    val up get() = v.banner.visibility == View.VISIBLE && !leaving
    private var leaving = false

    fun show(actions: Boolean, stay: Boolean = false) {
        if (s.guideOpen) return
        if (!up) {
            // Rises and fades in, from where it is if it was leaving.
            if (v.banner.visibility != View.VISIBLE) {
                v.banner.alpha = 0f
                v.banner.translationY = BANNER_RISE_DP * context.resources.displayMetrics.density
            }
            leaving = false
            v.banner.animate().cancel()
            v.banner.animate().alpha(1f).translationY(0f).setDuration(BANNER_FADE_MS).start()
        }
        v.banner.visibility = View.VISIBLE
        if (actions && (v.actions.visibility != View.VISIBLE || !controlsFocused())) {
            v.actions.visibility = View.VISIBLE
            val stream = isStream(s.now, s.demand)
            for (b in listOf(v.startOver, v.goLive, v.skip, v.about)) {
                b.visibility = if (stream) View.GONE else View.VISIBLE
            }
            v.like.visibility = if (stream && s.now?.channel?.key.isNullOrEmpty()) View.GONE else View.VISIBLE
            (if (stream) (if (v.like.visibility == View.VISIBLE) v.like else v.sleep)
                else if (s.live) v.startOver else v.goLive).requestFocus()
            showLiked()
        } else if (!actions && v.actions.visibility == View.VISIBLE && !controlsFocused()) {
            v.actions.visibility = View.GONE
        }
        refresh()
        main.removeCallbacks(hide)
        if (!stay) main.postDelayed(hide, if (actions) 8_000 else 4_000)
    }

    private var likedItem = "" // what the Like action's state is for
    private var isLiked = false

    /** What Like is for: the film or series playing, or a live or Pluto channel itself. */
    private fun playingItem(): String? {
        s.demand?.let { return it.item.item }
        val got = s.now ?: return null
        if (got.play?.isStream == true) return got.channel.key.takeIf { it.isNotEmpty() }?.let { "channel:$it" }
        return got.airing.item
    }

    private fun showLiked() {
        val item = playingItem() ?: return
        if (item != likedItem) {
            likedItem = item
            isLiked = false
            background.execute {
                val got = runCatching { telly.liked(item) }.getOrNull() ?: return@execute
                main.post { if (likedItem == item) { isLiked = got; labelLike() } }
            }
        }
        labelLike()
    }

    private fun labelLike() {
        v.like.text = if (isLiked) "♥ Liked" else "♡ Like"
    }

    fun toggleLike() {
        val item = playingItem() ?: return
        val on = !isLiked
        likedItem = item
        isLiked = on
        labelLike()
        background.execute {
            if (runCatching { telly.like(item, on) }.isFailure) {
                main.post { if (likedItem == item) { isLiked = !on; labelLike() } }
            }
        }
    }

    /** Sinks and fades out, as it came in. */
    fun close() {
        main.removeCallbacks(hide)
        if (!up) return
        leaving = true
        if (controlsFocused()) v.root.findFocus()?.clearFocus()
        v.banner.animate().cancel()
        v.banner.animate().alpha(0f).translationY(BANNER_RISE_DP * context.resources.displayMetrics.density)
            .setDuration(BANNER_FADE_MS).withEndAction {
                if (!leaving) return@withEndAction
                leaving = false
                v.actions.visibility = View.GONE
                v.banner.visibility = View.GONE
                v.banner.alpha = 1f
                v.banner.translationY = 0f
            }.start()
    }

    private fun refreshDemand(d: Demand) {
        val w = d.item
        v.channel.text = "On demand"
        v.clock.text = clock(telly.serverNow())
        v.title.text = w.heading
        v.subtitle.text = w.detail
        val at = progress.inDemand(d)
        val length = w.runtimeMs.coerceAtLeast(1).toFloat()
        v.progress.set(at / length, -1f)
        v.times.text = "${span((w.runtimeMs - at).coerceAtLeast(0))} left"
        v.live.visibility = View.GONE
        v.behind.text = "on demand · Live goes back to ${channelName()}"
        v.upNext.visibility = View.GONE
        upNextKey = ""
        dressing.banner(w.title)
    }

    fun refresh() {
        s.demand?.let { return refreshDemand(it) }
        val got = s.now ?: return
        val a = got.airing
        v.showChannel(got.channel)
        v.clock.text = clock(telly.serverNow())
        if (got.play?.isStream == true) return refreshStream(got)
        v.title.text = when {
            a.isOff -> "Off air"
            a.kind == "episode" -> a.series
            else -> a.name
        }
        v.subtitle.text = when {
            a.kind == "episode" -> "S${a.season} E${a.episode}  ${a.name}"
            a.isOff -> ""
            else -> listOfNotNull(a.year.takeIf { it > 0 }?.toString(), a.rating.ifEmpty { null })
                .joinToString("  ·  ")
        }
        val length = (a.end - a.start).coerceAtLeast(1).toFloat()
        val at = progress.position()
        val liveAt = telly.serverNow()
        v.progress.set((at - a.start) / length, (liveAt - a.start) / length, isLive = s.live)
        val left = ((a.end - at) / 60_000.0).roundToInt().coerceAtLeast(0)
        v.times.text = "${clock(a.start)} – ${clock(a.end)}   ·   $left min left"
        val gap = liveAt - at
        v.live.visibility = if (s.live) View.VISIBLE else View.GONE
        v.behind.text = when {
            s.live -> ""
            abs(gap) < 60_000 -> if (gap >= 0) "a moment behind live" else "a moment ahead of live"
            gap > 0 -> "${span(gap)} behind live"
            else -> "${span(-gap)} ahead of live"
        }
        showUpNext(got)
        dressing.banner(if (a.isOff) "" else a.title)
    }

    /** A live channel's stream: nothing is known of what's on, so nothing is said. */
    private fun refreshStream(got: Now) {
        val a = got.airing
        v.title.text = a.series.ifEmpty { a.name }
        v.subtitle.text = if (a.series.isEmpty()) "" else "S${a.season} E${a.episode}  ${a.name}"
        v.progress.set(1f, 1f, isLive = true)
        v.times.text = ""
        v.live.visibility = View.VISIBLE
        v.behind.text = ""
        v.upNext.visibility = View.GONE
        upNextKey = ""
        dressing.banner(got.airing.title)
    }

    private var upNextKey = "" // the airings the Up next cards show

    private fun showUpNext(got: Now) {
        val key = "${got.previous?.start}:${got.next?.start}:${got.after?.start}:${got.channel.number}"
        if (key == upNextKey) return
        upNextKey = key
        val cards = listOf(Triple(v.up0, v.up0Art, Pair(v.up0When, v.up0Label)),
            Triple(v.up1, v.up1Art, Pair(v.up1When, v.up1Label)),
            Triple(v.up2, v.up2Art, Pair(v.up2When, v.up2Label)))
        val airings = listOf(got.previous, got.next, got.after)
        val heads = listOf("Earlier", "Next", "Then")
        v.upNext.visibility = if (airings.all { it == null }) View.GONE else View.VISIBLE
        for ((i, card) in cards.withIndex()) {
            val (box, art, texts) = card
            val a = airings[i]
            if (a == null || a.isOff) {
                box.visibility = if (a == null) View.GONE else View.VISIBLE
                texts.first.text = a?.let { "${heads[i]}  ${clock(it.start)}" } ?: ""
                texts.second.text = if (a != null) "Off air" else ""
                art.setImageDrawable(null)
                continue
            }
            box.visibility = View.VISIBLE
            texts.first.text = "${heads[i]}  ${clock(a.start)}"
            texts.second.text = if (a.kind == "episode") "${a.series}  S${a.season} E${a.episode}" else
                listOfNotNull(a.name, a.year.takeIf { it > 0 }?.toString()).joinToString("  ")
            art.setImageDrawable(null)
            images()?.backdrop(a.title, art.layoutParams.width) { bitmap ->
                if (upNextKey == key) art.setImageBitmap(bitmap)
            }
        }
    }

    private companion object {
        const val BANNER_FADE_MS = 100L
        const val BANNER_RISE_DP = 24
    }
}
