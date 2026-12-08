package house.homehub.telly

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** An airing's one-line title: the series and episode, or the film. */
/** What shows in the break between programmes on this TV: nothing, the card, or a calm photo or clip. */
object Between {
    enum class Style(val label: String) { OFF("Off"), CARD("Card"), CALM("Calm photo"), VIDEO("Calm video") }

    private const val KEY = "between_style"
    private val DEFAULT = Style.CALM

    fun style(context: Context): Style = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        .getString(KEY, null)?.let { n -> Style.values().firstOrNull { it.name == n } } ?: DEFAULT

    fun set(context: Context, style: Style) =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(KEY, style.name).apply()
}

fun airingTitle(a: Airing) = when {
    a.isOff -> "Off air"
    a.kind == "episode" || a.series.isNotEmpty() -> "${a.series}  S${a.season} E${a.episode}"
    else -> a.name
}

/**
 * What a channel change shows. The slate fills the screen at once (number, name, what's
 * on, its art, from the guide in memory) until the new picture plays steadily; then the
 * small card at the top right names the channel for a moment, once its title, logo and
 * picture are all in, so it never grows or jumps while showing.
 */
class ChannelCard(
    private val activity: Activity,
    private val images: () -> Images?,
    private val airingOn: (Channel) -> Airing?,
) {
    private val main = Handler(Looper.getMainLooper())
    private val dp = activity.resources.displayMetrics.density
    private val accent = Themes.color(activity, R.attr.tellyAccent)

    private val card: LinearLayout = activity.findViewById(R.id.ident)
    private val cardLogo: ImageView = activity.findViewById(R.id.ident_logo)
    private val cardName: TextView = activity.findViewById(R.id.ident_name)
    private val cardTitle: TextView = activity.findViewById(R.id.ident_title)
    private val slate: FrameLayout = activity.findViewById(R.id.slate)
    private val slateArt: ImageView = activity.findViewById(R.id.slate_art)
    private val slateLogo: ImageView = activity.findViewById(R.id.slate_logo)
    private val slateChannel: TextView = activity.findViewById(R.id.slate_channel)
    private val slateTitle: TextView = activity.findViewById(R.id.slate_title)

    init {
        for (art in listOf(cardLogo, slateLogo)) art.clipToOutline = true // art_frame's rounded corners
    }

    fun useFonts(regular: android.graphics.Typeface, bold: android.graphics.Typeface) {
        for (t in listOf(cardTitle, slateTitle)) t.typeface = regular
        for (t in listOf(cardName, slateChannel)) t.typeface = bold
    }

    private var cardFor = -1 // the channel the card is being made for; -1: none
    private var titleDone = false
    private var logoDone = false
    private var pictureDone = false // the new channel's first frame is on screen
    private var settleAt = 0L // a refresh-rate switch blanks the TV until about then
    private var slateFor = -1

    val slateShowing get() = slate.visibility == View.VISIBLE
    val betweenShowing get() = slateShowing && slateFor == BETWEEN

    private var holdUntil = 0L // the card between programmes stays at least until then
    private var pictureSteady = false

    private val hide = Runnable {
        card.animate().alpha(0f).setDuration(100)
            .withEndAction { card.visibility = View.GONE; cardFor = -1 }.start()
    }
    private val revealLater = Runnable { reveal() }

    /** Too slow to be worth showing: the channel's already on by then. */
    private val giveUp = Runnable { if (card.visibility != View.VISIBLE) cardFor = -1 }
    private val slateTimeout = Runnable { hideSlate(now = true) }

    /** The new channel counts as on once it has played a moment without stalling. */
    private val steady = Runnable {
        pictureSteady = true
        hideSlate()
        pictureDone = true
        reveal()
    }

    /** A change to [ch]: the slate at once, and the card on its way. [known]: its airing, if loaded. */
    fun show(ch: Channel, known: Now?) {
        showSlate(ch)
        main.removeCallbacks(hide)
        card.animate().cancel()
        card.visibility = View.GONE
        cardFor = ch.number
        cardName.text = numbered(ch)
        cardLogo.visibility = View.GONE
        cardTitle.text = known?.let { airingTitle(it.airing) } ?: ""
        titleDone = known != null
        pictureDone = false
        settleAt = 0L
        val images = images()
        logoDone = ch.kind !in LOGO_KINDS || images == null
        if (!logoDone) {
            images?.channel(ch, (44 * dp).toInt()) { logo ->
                if (cardFor != ch.number) return@channel
                if (logo != null) {
                    cardLogo.setImageBitmap(logo)
                    cardLogo.visibility = View.VISIBLE
                }
                logoDone = true
                reveal()
            }
        }
        main.removeCallbacks(giveUp)
        main.postDelayed(giveUp, WAIT_MS)
        reveal()
    }

    /** What's on arrived from homehub. */
    fun loaded(got: Now) {
        if (cardFor == got.channel.number && !titleDone) {
            cardTitle.text = airingTitle(got.airing)
            titleDone = true
            if (got.airing.isOff || got.play == null) pictureDone = true // the test card is up
        }
    }

    /** The TV is switching its refresh rate for [number]'s picture: dark for a moment. */
    fun modeSwitching(number: Int) {
        if (number == cardFor) settleAt = SystemClock.uptimeMillis() + MODE_SWITCH_MS
    }

    /** On its way or showing, it goes at once: what's playing has changed. */
    fun drop() {
        main.removeCallbacks(hide)
        main.removeCallbacks(giveUp)
        card.animate().cancel()
        card.visibility = View.GONE
        cardFor = -1
    }

    fun playing(isPlaying: Boolean) {
        main.removeCallbacks(steady)
        if (isPlaying) main.postDelayed(steady, STEADY_MS)
    }

    fun stalled() = main.removeCallbacks(steady)

    /** Shows the card once its art, its title and the new picture are all in. */
    fun reveal() {
        if (cardFor < 0 || !titleDone || !logoDone || !pictureDone) return
        if (card.visibility == View.VISIBLE) return
        val wait = settleAt - SystemClock.uptimeMillis()
        if (wait > 0) {
            main.removeCallbacks(revealLater)
            main.postDelayed(revealLater, wait)
            return
        }
        main.removeCallbacks(giveUp)
        card.alpha = 0f
        card.visibility = View.VISIBLE
        card.post { // after its layout pass: it appears at its own size, in place
            card.animate().alpha(1f).setDuration(100).start()
            main.postDelayed(hide, SHOWN_MS)
        }
    }

    private fun showSlate(ch: Channel) {
        slateFor = ch.number
        val airing = airingOn(ch)
        slateChannel.text = numbered(ch)
        slateTitle.text = airing?.let { airingTitle(it) } ?: ""
        slateArt.setImageDrawable(null)
        slateLogo.animate().cancel()
        slateLogo.setImageDrawable(null)
        // A channel with a logo keeps the logo's line while it loads, so nothing moves.
        slateLogo.visibility = if (ch.kind in LOGO_KINDS) View.INVISIBLE else View.GONE
        slate.animate().cancel()
        slate.alpha = 1f
        slate.visibility = View.VISIBLE
        main.removeCallbacks(slateTimeout)
        main.postDelayed(slateTimeout, SLATE_MAX_MS)
        val images = images() ?: return
        if (airing != null && !airing.isOff && airing.title.isNotEmpty()) {
            images.backdrop(airing.title, SLATE_ART_PX) { art ->
                if (slateFor == ch.number) slateArt.setImageBitmap(art)
            }
        }
        if (ch.kind in LOGO_KINDS) {
            var waited = false
            images.channel(ch, (72 * dp).toInt()) { logo ->
                if (slateFor != ch.number || logo == null) return@channel
                slateLogo.setImageBitmap(logo)
                slateLogo.visibility = View.VISIBLE
                if (!waited) { // kept from before: shown at once
                    slateLogo.alpha = 1f
                    return@channel
                }
                slateLogo.alpha = 0f
                slateLogo.animate().alpha(1f).setDuration(LOGO_MS).start()
            }
            waited = true
        }
    }

    /** Fetches [channels]' logos ahead, so stepping onto them shows each at once. */
    fun warm(channels: List<Channel>) {
        val images = images() ?: return
        for (ch in channels) if (ch.kind in LOGO_KINDS) {
            images.channel(ch, (72 * dp).toInt()) {}
            images.channel(ch, (44 * dp).toInt()) {}
        }
    }

    /** Between programmes: the slate, with what starts, for a moment while it loads. */
    fun between(label: CharSequence, title: String, artTitle: String?, network: String?) {
        slateFor = BETWEEN
        pictureSteady = false
        slateChannel.text = label
        slateTitle.text = title
        slateArt.setImageDrawable(null)
        slateLogo.visibility = View.GONE
        slate.animate().cancel()
        slate.alpha = 0f
        slate.visibility = View.VISIBLE
        slate.animate().alpha(1f).setDuration(100).start()
        holdUntil = SystemClock.uptimeMillis() + BETWEEN_MS
        main.removeCallbacks(slateTimeout)
        main.postDelayed(slateTimeout, BETWEEN_MAX_MS)
        val images = images() ?: return
        if (artTitle != null) images.backdrop(artTitle, SLATE_ART_PX) { art ->
            if (slateFor == BETWEEN) slateArt.setImageBitmap(art)
        }
        if (network != null) images.network(network, (72 * dp).toInt()) { logo ->
            if (slateFor != BETWEEN || logo == null) return@network
            slateLogo.setImageBitmap(logo)
            slateLogo.visibility = View.VISIBLE
            slateLogo.alpha = 0f
            slateLogo.animate().alpha(1f).setDuration(LOGO_MS).start()
        }
    }

    /** Hides the slate; the card between programmes waits for its moment and the picture. */
    fun hideSlate(now: Boolean = false) {
        if (slate.visibility != View.VISIBLE) return
        if (!now && slateFor == BETWEEN) {
            val wait = holdUntil - SystemClock.uptimeMillis()
            if (wait > 0 || !pictureSteady) {
                if (wait > 0) main.postDelayed({ if (slateFor == BETWEEN && pictureSteady) hideSlate() }, wait)
                return
            }
        }
        main.removeCallbacks(slateTimeout)
        slateFor = -1
        slate.animate().alpha(0f).setDuration(100).withEndAction { slate.visibility = View.GONE }.start()
    }

    /** The number in the accent, on the name's line: it never widens the card past it. */
    private fun numbered(ch: Channel) = SpannableString("${ch.number}   ${ch.name}").apply {
        setSpan(ForegroundColorSpan(accent), 0, ch.number.toString().length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private companion object {
        const val WAIT_MS = 6_000L // the card's art, title and picture, at most
        const val LOGO_MS = 100L
        val LOGO_KINDS = setOf("network", "live", "pluto")
        const val SHOWN_MS = 2_500L
        const val MODE_SWITCH_MS = 1_800L // how long a TV stays dark switching refresh rate
        const val SLATE_ART_PX = 960
        const val SLATE_MAX_MS = 10_000L
        const val BETWEEN = -2 // slateFor: the card between programmes
        const val BETWEEN_MS = 1_500L
        const val BETWEEN_MAX_MS = 4_000L
        const val STEADY_MS = 600L
    }
}
