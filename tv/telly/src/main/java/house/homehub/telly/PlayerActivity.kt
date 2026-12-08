package house.homehub.telly

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Rect
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * telly on the TV: it opens playing, live, on the last channel watched (spec, "The app").
 *
 * The TV keeps its own place in the shared schedule: [live] is the broadcast point,
 * homehub's now. Pausing, seeking, Start over or Skip move this TV off it; it then
 * carries on through the schedule from where it is, and Live (or a channel change)
 * brings it back. Positions are schedule times: epoch ms on homehub's clock.
 */
class PlayerActivity : Activity() {
    private val telly by lazy {
        Telly(BuildConfig.TELLY_URL, BuildConfig.TELLY_KEY, java.io.File(filesDir, "kept").apply { mkdirs() })
            .also { it.hidden = { Sources.hidden(this) } }
    }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor() // tuning, in order
    private val background = Executors.newCachedThreadPool() // the long poll, fonts
    private val session = Session()
    private lateinit var player: ExoPlayer
    private val progress by lazy { Progress(session, { player }, telly, background) }
    private lateinit var corner: SkipCorner
    private lateinit var onDemand: OnDemand
    private var parked: Pair<Watchable, Long>? by session::parked
    private var parkedLast: Boolean by session::parkedLast
    private lateinit var v: PlayerViews
    private lateinit var channelCard: ChannelCard
    private lateinit var calm: Calm
    private lateinit var blank: View
    private var refreshingStream = false
    private var breakTune: Runnable? = null // in the schedule's break: tunes the next programme
    private lateinit var dressing: Dressing
    private lateinit var banner: Banner
    private lateinit var guideUi: GuideController

    private var lineup: Lineup? by session::lineup
    private var index: Int by session::index
    private var tab: Int by session::tab
    private var now: Now? by session::now
    private var live: Boolean by session::live
    private var tuning: Int by session::tuning
    private var started: Boolean by session::started
    private var lastDriftCheck: Long by session::lastDriftCheck
    private var pauseOnLoad = false // back from the guide to a paused programme
    private var demand: Demand? by session::demand
    private var previousIndex: Int? by session::previousIndex
    private var backTaken = false // the Back press went down here, so its release is ours too

    private var images: Images? = null
    private var guideOpen: Boolean by session::guideOpen
    private var before: Before? by session::before
    private var videoSize: VideoSize? = null
    private lateinit var menu: ChoiceMenu
    private lateinit var tracks: Tracks
    private val reminders by lazy { Reminders(this) }
    private var reminding: Reminder? = null // the corner is offering it
    private lateinit var sleep: SleepTimer
    private lateinit var updater: Updater
    private var asleep = false // the sleep timer stopped telly; any key brings it back

    /** The TV sleeping with telly in front: live stops, and comes back live on waking. */
    private val screen = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            if (!started) return
            when (intent.action) {
                android.content.Intent.ACTION_SCREEN_OFF -> {
                    progress.flush()
                    if (demand != null) player.pause() else player.stop()
                }
                android.content.Intent.ACTION_SCREEN_ON -> when {
                    asleep -> wakeUp()
                    demand == null -> { live = true; tune() }
                }
            }
        }
    }

    private val tabNumbers get() = lineup!!.let { l -> l.tabs[tab].numbers.ifEmpty { l.channels.map { it.number } } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsFrom(intent)
        Themes.apply(this)
        Backdrop.fetch = { telly.bytes(it) }
        Backdrop.warm(this)
        Wake.follow(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.player)
        registerReceiver(screen, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_SCREEN_ON)
        })
        v = PlayerViews(this)
        menu = ChoiceMenu(this, v.root)
        v.subtitles.setStyle(androidx.media3.ui.CaptionStyleCompat(android.graphics.Color.WHITE,
            android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT,
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, null))
        telly.onOffline = { main.post { showHealth() } }
        channelCard = ChannelCard(this, { images }) { ch -> guideUi.airingNow(ch) }
        calm = Calm(this, background, { player }) { images }
        blank = View(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            alpha = 0f
            visibility = View.GONE
            elevation = 10 * resources.displayMetrics.density
        }
        findViewById<android.view.ViewGroup>(R.id.root).addView(blank,
            android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        corner = SkipCorner(v)
        onDemand = OnDemand(session, { player }, telly, io, background, window, progress, corner, channelCard, v,
            object : DemandHost {
                override fun card(text: String) = this@PlayerActivity.card(text)
                override fun unreachable(error: Throwable, retry: () -> Unit) = this@PlayerActivity.unreachable(error, retry)
                override fun showBanner(actions: Boolean) = banner.show(actions = actions)
                override fun endDemand() = this@PlayerActivity.endDemand()
            })
        dressing = Dressing(this, v, { images }) { title -> guideOpen && v.grid.focused()?.title == title }
        banner = Banner(this, session, v, { player }, telly, progress, dressing, { images }, background) { channel.name }
        guideUi = GuideController(this, session, v, telly, { player }, { images }, background, progress, onDemand,
            banner, channelCard, corner, dressing, reminders, object : GuideHost {
                override fun tune(at: Long?, quiet: Boolean) = this@PlayerActivity.tune(at, quiet)
                override fun returnTo(was: Before) = this@PlayerActivity.returnTo(was)
                override fun watchingNumber() = this@PlayerActivity.watchingNumber()
                override fun onDemandRow() = this@PlayerActivity.onDemandRow()
                override fun resumeParked() = this@PlayerActivity.resumeParked()
                override fun layoutVideo() = this@PlayerActivity.layoutVideo()
                override fun showIdent() = this@PlayerActivity.showIdent()
            })
        // Start on 1.5 s of buffer (enough for high-bitrate files not to stall at once),
        // landing on the keyframe nearest the live point.
        val loading = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .build()
        player = ExoPlayer.Builder(this).setLoadControl(loading).build().apply {
            setSeekParameters(SeekParameters.CLOSEST_SYNC)
            setVideoSurfaceView(v.video)
            addListener(Events())
        }
        v.settings.onSources = { refetchLineup() }
        tracks = Tracks(this) { player }
        tracks.applySaved()
        sleep = SleepTimer(this, main) { goToSleep() }
        updater = Updater(this, telly, background, main) { name, install ->
            if (!guideOpen && !menu.isOpen) menu.show("telly $name is ready", listOf("Install now" to install, "Later" to {}))
        }
        v.tracks.setOnClickListener {
            val (choices, focus) = tracks.choices()
            if (choices.isNotEmpty()) menu.show(tracks.label() ?: "Subtitles", choices, focus)
        }
        v.sleep.setOnClickListener { chooseSleep() }
        v.startOver.setOnClickListener { startOver() }
        v.goLive.setOnClickListener { goLive() }
        v.skip.setOnClickListener { skip() }
        v.like.setOnClickListener { banner.toggleLike() }
        v.about.setOnClickListener { openAbout() }
        v.openGuide.setOnClickListener { guideUi.open() }
        for (art in listOf(v.up0Art, v.up1Art, v.up2Art)) {
            art.clipToOutline = true // the art takes art_frame's rounded corners, as its ring does
        }
        v.up0.setOnClickListener { if (demand == null) now?.previous?.let { tuneAt(it.start) } }
        v.up1.setOnClickListener { if (demand == null) now?.next?.let { tuneAt(it.start) } }
        v.up2.setOnClickListener { if (demand == null) now?.after?.let { tuneAt(it.start) } }
        loadFonts()
    }

    /** Ember from homehub; while homehub can't be reached, the system font, trying again every 30 s. */
    private fun loadFonts() {
        background.execute {
            val faces = Fonts.load(this, telly)
            main.post {
                if (isDestroyed) return@post
                if (faces == null) {
                    main.postDelayed({ loadFonts() }, FONT_RETRY_MS)
                    return@post
                }
                val (regular, bold) = faces
                v.useFonts(regular, bold)
                v.grid.setFonts(regular, bold)
                channelCard.useFonts(regular, bold)
                menu.useFonts(regular, bold)
                guideUi.useFonts(regular, bold)
            }
        }
    }

    private val keeping = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The programme just ended, until the next one loads: the tick leaves it alone. */
    private var leftBehind: Now? = null

    override fun onStart() {
        super.onStart()
        started = true
        live = true // opening the app always lands live
        asleep = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (keeping.compareAndSet(false, true)) {
            Thread { Backdrop.keepCalm(this); keeping.set(false) }.start() // its own thread: clips are large
        }
        sleep.restore()
        sleep.resume()
        updater.check()
        val left = demand
        when {
            lineup == null -> loadLineup()
            left != null -> onDemand.start(left.item, demandStoppedAt) // back from the Library: carry on
            else -> tune()
        }
        main.post(tick)
        background.execute(::followChanges)
    }

    // Sleep

    private fun chooseSleep() {
        val nowMs = System.currentTimeMillis()
        val end = demand?.let { nowMs + (player.duration - player.currentPosition).coerceAtLeast(0) }
            ?: now?.airing?.end?.let { nowMs + (it - telly.serverNow()) }
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        if (end != null && end > nowMs) choices += "At the end of this programme (${clock(end)})" to { setSleep(end) }
        for (minutes in listOf(30, 60, 90)) {
            choices += "In ${if (minutes < 60) "$minutes minutes" else if (minutes == 60) "1 hour" else "1 h 30"}" to
                { setSleep(nowMs + minutes * 60_000L) }
        }
        if (sleep.at != 0L) choices += "Cancel sleep" to { sleep.cancel(); v.sleep.text = sleep.label() }
        menu.show("Sleep", choices, focus = if (sleep.at != 0L) choices.size - 1 else 0)
    }

    private fun setSleep(at: Long) {
        sleep.set(at)
        v.sleep.text = sleep.label()
    }

    private fun goToSleep() {
        if (guideOpen) guideUi.closeGuide(restore = false)
        progress.flush()
        player.stop()
        asleep = true
        v.sleep.text = sleep.label()
        card("Goodnight · OK carries on watching")
    }

    private fun wakeUp() {
        asleep = false
        sleep.restore()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        v.card.visibility = View.GONE
        live = true
        tune()
    }

    override fun onResume() {
        super.onResume()
        Wake.inFront = true
    }

    override fun onPause() {
        Wake.inFront = false
        super.onPause()
    }

    override fun onStop() {
        demandStoppedAt = demand?.let { progress.inDemand(it) } ?: 0
        progress.flush()
        started = false
        tuning++
        main.removeCallbacksAndMessages(null)
        breakTune = null
        calm.hide()
        player.stop()
        Screen.sixty(window)
        super.onStop()
    }

    override fun onDestroy() {
        unregisterReceiver(screen)
        calm.release()
        images?.close()
        player.release()
        io.shutdownNow()
        background.shutdownNow()
        guideUi.shutdown()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    // The lineup and the push

    private fun loadLineup() {
        card("Tuning in…")
        background.execute {
            val result = runCatching { telly.lineup() }
            main.post {
                result.onSuccess { got ->
                    if (got.channels.isEmpty()) {
                        card("No channels for this room yet")
                        return@post
                    }
                    lineup = got
                    if (images == null) images = Images(got.jellyfin) { path -> runCatching { telly.bytes(path) }.getOrNull() }
                    guideUi.fetch()
                    val prefs = getPreferences(MODE_PRIVATE)
                    val last = prefs.getInt("channel", -1)
                    tab = got.tabs.indexOfFirst { it.name == prefs.getString("view", null) }.coerceAtLeast(0)
                    index = got.channels.indexOfFirst { it.number == last }
                    if (index < 0) index = got.channels.indexOfFirst { it.number == got.tabs[tab].numbers.firstOrNull() }
                    if (index < 0) index = 0
                    if (started) tune()
                }.onFailure { unreachable(it) { loadLineup() } }
            }
        }
    }

    /** The long poll: when homehub's schedules change, fetch the lineup again. */
    private fun followChanges() {
        while (started && !Thread.currentThread().isInterrupted) {
            if (telly.offline) { // back as soon as homehub answers, not at the long poll's end
                runCatching { telly.lineup() }.onSuccess { fresh -> if (!telly.offline) main.post { useLineup(fresh) } }
                if (telly.offline) Thread.sleep(10_000)
                continue
            }
            val version = lineup?.version
            if (version == null) {
                Thread.sleep(2_000)
                continue
            }
            val changed = runCatching { telly.changedSince(version) }
            if (changed.isFailure) {
                Thread.sleep(15_000)
                continue
            }
            changed.getOrNull() ?: continue
            val fresh = runCatching { telly.lineup() }.getOrNull() ?: continue
            main.post { useLineup(fresh) }
        }
    }

    /** The lineup again, as Settings now has it (Live TV or Pluto TV turned on or off). */
    private fun refetchLineup() = background.execute {
        runCatching { telly.lineup() }.onSuccess { fresh -> main.post { useLineup(fresh) } }
    }

    private fun useLineup(fresh: Lineup) {
        val watching = lineup?.channels?.getOrNull(index)
        val tabName = lineup?.tabs?.getOrNull(tab)?.name
        lineup = fresh
        tab = fresh.tabs.indexOfFirst { it.name == tabName }.coerceAtLeast(0)
        guideUi.fetch()
        val kept = fresh.channels.indexOfFirst { it.number == watching?.number }
        if (kept >= 0) {
            index = kept
            return
        }
        // The channel left this room: on to the next one along.
        index = fresh.channels.indexOfFirst { it.number > (watching?.number ?: 0) }
            .let { if (it < 0) 0 else it }
        live = true
        tune()
    }

    // Tuning

    private val channel get() = lineup!!.channels[index]

    /** Load what's on at [at] (null: live). [quiet] skips the banner, for an airing's end. */
    private fun tune(at: Long? = null, quiet: Boolean = false) {
        breakTune?.let { main.removeCallbacks(it) }
        breakTune = null
        val lineup = lineup ?: return
        if (lineup.channels.isEmpty()) return
        val ch = channel
        progress.flush()
        demand = null
        val ticket = ++tuning
        getPreferences(MODE_PRIVATE).edit().putInt("channel", ch.number).apply()
        if (!quiet) {
            v.showChannel(ch)
            banner.show(actions = false)
        }
        io.execute {
            val result = runCatching { telly.now(ch, at) }
            main.post {
                if (ticket != tuning) return@post
                result.onSuccess { load(it) }.onFailure { unreachable(it) { tune(at, quiet) } }
            }
        }
    }

    /** A live channel past its guide block: the next block, with the stream left playing. */
    private fun refreshStream(was: Now) {
        if (refreshingStream) return
        refreshingStream = true
        io.execute {
            val got = runCatching { telly.now(was.channel, null) }.getOrNull()
            main.post {
                refreshingStream = false
                if (got != null && now === was) {
                    now = got
                    banner.refresh()
                }
            }
        }
    }

    private fun load(got: Now) {
        now = got
        channelCard.loaded(got)
        v.card.visibility = View.GONE
        if (guideOpen) v.grid.markWatching(got.channel.number)
        val play = got.play
        if (got.airing.isOff || play == null) {
            player.stop()
            player.clearMediaItems()
            card(if (got.airing.isOff) "Off air until ${clock(got.airing.end)}" else "Can't play this")
        } else {
            val item = MediaItem.Builder().setUri(play.url)
                .apply { if (play.method == "transcode" || play.isStream) setMimeType(MimeTypes.APPLICATION_M3U8) }
                .build()
            if (play.isStream) player.setMediaItem(item)
            else player.setMediaItem(item, (got.offsetMs - play.startsAtMs).coerceAtLeast(0))
            player.prepare()
            player.playWhenReady = !pauseOnLoad
            pauseOnLoad = false
            val switched = Screen.match(window, play.fps)
            if (switched) channelCard.modeSwitching(got.channel.number)
        }
        lastDriftCheck = telly.serverNow()
        banner.refresh()
        channelCard.reveal()
    }

    // The controls

    /** Done with the item on demand: back to the channel, live. */
    private fun endDemand() {
        guideUi.backToLibrary = false
        onDemand.park()
        demand = null
        goLive()
        showIdent()
    }


    /** ▲ ▼: on through the view's channels; from a channel not in it, to its first. */
    private fun changeChannel(step: Int) {
        val lineup = lineup ?: return
        val numbers = tabNumbers
        val fromDemand = demand != null
        val at = numbers.indexOf(channel.number)
        val stepped = at + step
        // On demand is the spot before the first channel: CH− from the first reaches it.
        val inFavourites = lineup.tabs.getOrNull(tab)?.favourites == true
        if (!fromDemand && !inFavourites && parked != null && at >= 0 && (stepped < 0 || stepped >= numbers.size)) {
            return resumeParked()
        }
        val next = when {
            fromDemand -> if (step > 0) numbers.first() else numbers.last()
            at < 0 -> numbers[0]
            else -> numbers[(stepped + numbers.size) % numbers.size]
        }
        if (fromDemand) onDemand.park()
        previousIndex = index
        parkedLast = fromDemand
        index = lineup.channels.indexOfFirst { it.number == next }.coerceAtLeast(0)
        live = true
        tune(quiet = true)
        showIdent()
        val here = numbers.indexOf(next)
        channelCard.warm((1..3).flatMap { listOf(here + it, here - it) }.mapNotNull { i ->
            val number = numbers[(i % numbers.size + numbers.size) % numbers.size]
            lineup.channels.firstOrNull { it.number == number }
        })
    }

    /** OK on a reminder's corner: its channel, live. */
    private fun watchReminder() {
        val r = reminding ?: return
        reminders.remove(r.channel, r.start)
        reminding = null
        val lineup = lineup ?: return
        val target = lineup.channels.indexOfFirst { it.number == r.channel }
        if (target < 0) return
        if (demand != null) onDemand.park()
        parkedLast = demand != null
        previousIndex = index
        index = target
        live = true
        tune(quiet = true)
        showIdent()
    }

    private fun resumeParked() {
        val (w, at) = parked ?: return
        previousIndex = index
        onDemand.start(w, at)
    }

    /** The guide row marked as watching: On demand's while an item plays. */
    private fun watchingNumber() = if (demand != null || before?.onDemand != null) 0 else channel.number

    /** What's on demand: playing, behind the open guide, or kept for Back. */
    private fun onDemandNow(): Pair<Watchable, Long>? =
        demand?.let { it.item to progress.inDemand(it) } ?: before?.onDemand ?: parked

    /** The guide's On demand row: the item, placed so the now line is where it was left. */
    private fun onDemandRow(): GuideRow? {
        val (w, at) = onDemandNow() ?: return null
        val start = telly.serverNow() - at
        val airing = Airing(start, start + w.runtimeMs.coerceAtLeast(at + 60_000), w.kind, w.title,
            w.item, w.heading, w.name, w.series, w.season, w.episode, w.year, w.rating)
        return GuideRow(Channel(0, "On demand", ON_DEMAND), listOf(airing))
    }

    /** Back while watching: to the channel before, live, as a cable remote's Recall. */
    private fun lastChannel(): Boolean {
        val back = previousIndex ?: return false
        if (back !in lineup!!.channels.indices) return false
        previousIndex = index
        parkedLast = false
        index = back
        live = true
        tune(quiet = true)
        showIdent()
        return true
    }

    private fun togglePause() {
        if (player.isPlaying) {
            player.pause()
            live = false
            banner.show(actions = true, stay = true)
        } else {
            player.play()
            banner.show(actions = false)
        }
    }

    /**
     * Back or on by [deltaMs] within the programme (past the live point too). A [held] key
     * stops short of the end: going on to the next programme takes a fresh press.
     */
    private fun seek(deltaMs: Long, held: Boolean = false) {
        demand?.let { d ->
            var target = (progress.inDemand(d) + deltaMs).coerceAtLeast(0)
            if (d.item.runtimeMs in 1..target) {
                if (!held) return skip() // past the end: as Skip, so a series goes on
                target = (d.item.runtimeMs - HELD_STOP_MS).coerceAtLeast(0)
            }
            if (d.play?.seekable == true) player.seekTo(target - d.play.startsAtMs) else onDemand.start(d.item, target)
            return banner.show(actions = false)
        }
        val got = now ?: return
        val play = got.play ?: return
        if (play.isStream) return banner.show(actions = false)
        val from = progress.position()
        var target = from + deltaMs
        if (held && target >= got.airing.end) target = got.airing.end - HELD_STOP_MS
        val atStart = from - got.airing.start < AT_START_MS
        if (target < got.airing.start) {
            // Back to this programme's start; a fresh press already there, to the start of
            // the one before (its last seconds would only run on into this one again).
            val before = got.previous
            if (held || !atStart || before == null || before.isOff) target = got.airing.start
            else return tuneAt(before.start)
        }
        when {
            target >= got.airing.end -> skip()
            !play.seekable -> tuneAt(target.coerceAtLeast(got.airing.start))
            else -> {
                player.seekTo((target - got.airing.start - play.startsAtMs).coerceAtLeast(0))
                live = abs(telly.serverNow() - target) < LIVE_WITHIN_MS && player.isPlaying
            }
        }
        banner.show(actions = false)
    }

    private fun startOver() {
        demand?.let { d ->
            if (d.play?.seekable == true && d.play.startsAtMs == 0L) player.seekTo(0) else onDemand.start(d.item, 0)
            return banner.show(actions = false)
        }
        val got = now ?: return
        val play = got.play
        if (play?.isStream == true) return
        if (play != null && play.seekable) player.seekTo(0) else tuneAt(got.airing.start)
        live = false
        banner.show(actions = false)
    }

    private fun skip() {
        if (demand != null) return if (onDemand.nextReady) onDemand.playNext() else endDemand()
        val got = now ?: return
        if (got.play?.isStream == true) return
        tuneAt(got.airing.end)
    }

    private fun goLive() {
        onDemand.park()
        demand = null
        live = true
        tune()
    }

    private fun intro(): Pair<Long, Long> {
        demand?.let { return it.item.introStartMs to it.item.introEndMs }
        val got = now ?: return 0L to 0L
        return got.introStartMs to got.introEndMs
    }

    /** Whether the opening titles are on: then OK skips to their end. */
    private fun inIntro(): Boolean {
        val (start, end) = intro()
        val at = progress.inProgramme() ?: return false
        return end > 0 && at >= start && at < end - INTRO_TAIL_MS
    }

    private fun skipIntro() {
        val at = progress.inProgramme() ?: return
        corner.show(SkipCorner.Kind.NONE)
        seek(intro().second - at)
    }

    /** Whether the end credits are on: then OK skips them. */
    private fun inCredits(): Boolean {
        demand?.let { return onDemand.inCredits(it) }
        val got = now ?: return false
        if (got.creditsMs <= 0 || got.play == null) return false
        val at = progress.position()
        return at - got.airing.start >= got.creditsMs && at < got.airing.end
    }

    private fun tuneAt(at: Long) {
        live = false
        tune(at, quiet = true)
        banner.show(actions = false)
    }

    // Each second: the banner, the end of an airing, staying in step when live

    /** Top right, only when something's wrong: homehub unreachable, or its guide going stale. */
    private fun showHealth() {
        val l = lineup
        val note = when {
            telly.offline -> "Offline · homehub unreachable"
            l == null -> null
            l.problem.isNotEmpty() -> "homehub: ${l.problem}"
            l.synced > 0 && telly.serverNow() - l.synced > STALE_MS -> "Guide not updated since ${clock(l.synced)}"
            else -> null
        }
        if (note != null) v.offline.text = note
        v.offline.visibility = if (note != null) View.VISIBLE else View.GONE
    }

    private val tick = object : Runnable {
        override fun run() {
            showHealth()
            progress.tick()
            val clear = started && !guideOpen && !banner.up
            if (started && !guideOpen && sleep.warning) {
                corner.show(SkipCorner.Kind.SLEEP, "Sleep at ${clock(sleep.at)}  ·  OK keeps watching")
                main.postDelayed(this, 1_000)
                return
            }
            val due = if (started && !asleep) reminders.due(telly.serverNow()) else null
            if (due != null && demand == null && live && channel.number == due.channel) {
                reminders.remove(due.channel, due.start) // already watching it
            }
            reminding = due?.takeIf { clear && reminders.has(it.channel, it.start) }
            val r = reminding
            corner.show(when {
                r != null -> SkipCorner.Kind.REMIND
                clear && inIntro() -> SkipCorner.Kind.INTRO
                clear && inCredits() -> SkipCorner.Kind.CREDITS
                else -> SkipCorner.Kind.NONE
            }, when {
                r != null -> "${r.name} has started on ${r.channel}  ·  OK watches"
                inIntro() -> SKIP_INTRO
                else -> SKIP_CREDITS
            })
            val d = demand
            if (d != null && started) {
                onDemand.tick(d)
                if (banner.up) banner.refresh()
                main.postDelayed(this, 1_000)
                return
            }
            val got = now
            if (got != null && started) {
                val at = progress.position()
                val ended = player.playbackState == Player.STATE_ENDED
                if (got.play?.isStream == true) {
                    if (at >= got.airing.end) refreshStream(got)
                } else if (breakTune != null || leftBehind === got) {
                    // In the break, or the next programme is on its way.
                } else if (ended || (at >= got.airing.end && (player.isPlaying || got.play == null))) {
                    // On to the next airing, from its start (behind or ahead, it's where we are),
                    // after the schedule's break between them.
                    val next = got.next
                    val wait = next?.let { it.start - at }?.takeIf { it in 1..BREAK_MAX_MS } ?: 0L
                    if (wait > 0) player.stop() // frees the decoder for a calm clip
                    if (next != null && !guideOpen && !next.isOff) {
                        between("${channel.number}   ${channel.name}",
                            if (next.kind == "episode") next.series else next.name, next.title,
                            if (next.kind == "episode") "S${next.season} E${next.episode}"
                            else next.year.takeIf { it > 0 }?.toString() ?: "",
                            channel.name.takeIf { channel.kind == "network" })
                    }
                    val on = Runnable {
                        breakTune = null
                        leftBehind = got
                        calm.tuned()
                        tune(next?.start ?: got.airing.end, quiet = true)
                    }
                    if (wait > 0) {
                        breakTune = on
                        main.postDelayed(on, wait)
                    } else on.run()
                } else if (live && player.isPlaying &&
                    telly.serverNow() - lastDriftCheck > DRIFT_EVERY_MS
                ) {
                    lastDriftCheck = telly.serverNow()
                    val drift = telly.serverNow() - at
                    if (abs(drift) > DRIFT_MAX_MS) seek(drift)
                }
                if (banner.up) banner.refresh()
                guideUi.refreshIfStale()
                if (guideOpen) v.grid.invalidate() // the now line moves on
            }
            main.postDelayed(this, 1_000)
        }
    }

    // The banner

    /** What's on, in the Library: its page, at the season and episode playing. */
    private fun openAbout() {
        val d = demand
        val a = now?.airing
        val (title, season, item) = when {
            d != null -> Triple(d.item.title, d.item.season, d.item.item)
            a != null -> Triple(a.title, a.season, a.item)
            else -> return
        }
        banner.close()
        guideUi.open { open(title = title, season = season, episode = item) }
    }

    // The channel card: on a channel change, the channel, briefly, in the corner

    /** The slate and the channel card for the channel now chosen. */
    private fun showIdent() {
        banner.close()
        channelCard.show(channel, now?.takeIf { it.channel.number == channel.number })
    }

    /** The next two programmes, with their art. */
    // Back from the guide; the picture's size

    private var demandStoppedAt = 0L

    private fun returnTo(was: Before) {
        was.onDemand?.let { (w, at) ->
            if (demand?.item?.item == w.item) {
                player.playWhenReady = was.playing // never left it: on, where it is
                return
            }
            return onDemand.start(w, at)
        }
        if (was.index == index && now?.channel?.number == channel.number) return // never left
        index = was.index
        live = was.live
        if (was.live) {
            tune(quiet = true)
        } else {
            pauseOnLoad = !was.playing
            tune(was.position, quiet = true)
        }
    }

    /** Fit the picture to the screen, or to the guide's preview while it's open. */
    private fun layoutVideo() {
        val box = Rect(0, 0, v.root.width, v.root.height)
        if (guideOpen && v.preview.width > 0) {
            v.preview.getDrawingRect(box)
            v.root.offsetDescendantRectToMyCoords(v.preview, box)
        }
        val size = videoSize
        var w = box.width()
        var h = box.height()
        if (size != null && size.width > 0 && size.height > 0 && w > 0 && h > 0) {
            val ratio = size.width * size.pixelWidthHeightRatio / size.height
            if (w.toFloat() / h > ratio) w = (h * ratio).roundToInt() else h = (w / ratio).roundToInt()
        }
        val params = v.video.layoutParams as FrameLayout.LayoutParams
        params.width = w
        params.height = h
        params.gravity = Gravity.TOP or Gravity.START
        params.leftMargin = box.left + (box.width() - w) / 2
        params.topMargin = box.top + (box.height() - h) / 2
        v.video.layoutParams = params
        // The test card fills the same box: the screen, or the guide's preview.
        val card = v.card.layoutParams as FrameLayout.LayoutParams
        card.width = box.width()
        card.height = box.height()
        card.gravity = Gravity.TOP or Gravity.START
        card.leftMargin = box.left
        card.topMargin = box.top
        v.card.layoutParams = card
    }

    // Off air and out of reach

    private fun card(text: String) {
        channelCard.hideSlate()
        v.card.text = text
        val lineup = lineup
        v.card.detail = if (lineup != null && index in lineup.channels.indices) {
            "${channel.number}   ${channel.name}   ·   ${clock(telly.serverNow())}"
        } else {
            "telly"
        }
        v.card.visibility = View.VISIBLE
    }

    private fun unreachable(error: Throwable, retry: () -> Unit) {
        card(
            if (error is TellyError) "telly: ${error.message}"
            else "telly can't reach homehub. Trying again shortly."
        )
        main.postDelayed({ if (started) retry() }, 10_000)
    }

    // The remote

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        settingsFrom(intent)
    }

    /** Settings from adb on the launch, as [SettingsFromAdb] takes them. */
    private fun settingsFrom(intent: Intent?) = SettingsFromAdb.apply(this, intent?.extras)

    /** Between programmes, as this TV has it: [name] next, its art from [artTitle], [about] it. */
    private fun between(label: String, name: String, artTitle: String, about: String, network: String?) {
        when (Between.style(this)) {
            Between.Style.CALM, Between.Style.VIDEO -> if (!calm.up && !calm.show(name, artTitle, about, network)) blank()
            Between.Style.CARD -> channelCard.between(label, "$name  $about".trim(), artTitle, network)
            Between.Style.OFF -> blank()
        }
    }

    /** Black for a break with nothing in it, rather than the last frame held. */
    private fun blank() {
        blank.visibility = View.VISIBLE
        blank.animate().cancel()
        blank.animate().alpha(1f).setDuration(BLANK_FADE_MS).start()
    }

    private fun unblank() {
        if (blank.visibility != View.VISIBLE) return
        blank.animate().cancel()
        blank.animate().alpha(0f).setDuration(BLANK_FADE_MS).withEndAction { blank.visibility = View.GONE }.start()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (menu.isOpen) return menu.key(event) ?: super.dispatchKeyEvent(event)
        if (asleep) {
            if (event.action == KeyEvent.ACTION_UP) wakeUp()
            return true
        }
        if (guideOpen) return guideUi.key(event) ?: super.dispatchKeyEvent(event)
        if (calm.up) {
            if (event.action == KeyEvent.ACTION_UP) calm.hide()
            return true
        }
        if (channelCard.betweenShowing) {
            if (event.action == KeyEvent.ACTION_UP) channelCard.hideSlate(now = true)
            return true
        }
        val down = event.action == KeyEvent.ACTION_DOWN
        val actionsOpen = v.actions.visibility == View.VISIBLE && banner.up
        when (event.keyCode) {
            // Only the channel keys change channel.
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (down) changeChannel(+1)
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (down) changeChannel(-1)
                return true
            }
            // The arrows bring up the banner and move through its actions and Up next.
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (actionsOpen) {
                    // ▲ past the top row (Up next, or the actions when there's none) closes it.
                    val top = if (v.upNext.visibility == View.VISIBLE) v.upNext else v.actions
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && top.hasFocus()) {
                        if (down && event.repeatCount == 0) banner.close()
                        return true
                    }
                    banner.show(actions = true, stay = !player.isPlaying) // keeps it up while choosing
                    // Unhandled here, so Android moves the focus after: keep super's answer.
                    return super.dispatchKeyEvent(event)
                }
                if (down && event.repeatCount == 0) banner.show(actions = true)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) seek(-10_000, held = event.repeatCount > 0)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (down) seek(30_000, held = event.repeatCount > 0)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (down && event.repeatCount == 0) togglePause()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (actionsOpen) return super.dispatchKeyEvent(event) // clicks the focused action
                if (down && event.repeatCount == 0) {
                    when (corner.kind) {
                        SkipCorner.Kind.INTRO -> skipIntro()
                        SkipCorner.Kind.CREDITS, SkipCorner.Kind.NEXT -> skip()
                        SkipCorner.Kind.SLEEP -> { sleep.cancel(); v.sleep.text = sleep.label() }
                        SkipCorner.Kind.REMIND -> watchReminder()
                        SkipCorner.Kind.NONE -> banner.show(actions = true)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE -> {
                if (down && event.repeatCount == 0) guideUi.open()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (corner.kind == SkipCorner.Kind.NEXT) { // Back says no to the next episode
                    if (down) onDemand.cancelNext()
                    return true
                }
                if (corner.kind == SkipCorner.Kind.REMIND) { // Back lets the reminder go
                    if (down) reminding?.let { reminders.remove(it.channel, it.start) }
                    return true
                }
                if (banner.up) {
                    if (!down) banner.close()
                    return true
                }
                // Back while watching: the channel before (or, on demand, the channel).
                if (down && event.repeatCount == 0) {
                    val resume = parked.takeIf { parkedLast }
                    backTaken = demand != null || resume != null || previousIndex != null
                    when {
                        demand != null -> endDemand()
                        resume != null -> onDemand.start(resume.first, resume.second)
                        backTaken -> backTaken = lastChannel()
                    }
                }
                if (!down) backTaken = false
                return true // never leaves the app while watching: Home does
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // Video size: fit the picture to the screen, letterboxed

    private inner class Events : Player.Listener {
        override fun onTracksChanged(t: androidx.media3.common.Tracks) {
            val label = tracks.label()
            v.tracks.visibility = if (label == null) View.GONE else View.VISIBLE
            label?.let { v.tracks.text = it }
        }

        override fun onCues(cues: androidx.media3.common.text.CueGroup) {
            v.subtitles.setCues(if (guideOpen) emptyList() else cues.cues)
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            if (size.width == 0 || size.height == 0) return
            videoSize = size
            layoutVideo()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            channelCard.playing(isPlaying)
            calm.playing(isPlaying)
            if (isPlaying) unblank()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_BUFFERING) channelCard.stalled()
            if (state == Player.STATE_READY && !player.playWhenReady) channelCard.hideSlate() // tuned in paused
            v.buffering.visibility =
                if (state == Player.STATE_BUFFERING && !guideOpen && !channelCard.slateShowing) View.VISIBLE
                else View.GONE
        }

        override fun onPlayerError(error: PlaybackException) {
            card("Can't play this: ${error.errorCodeName}. Trying again…")
            val at = progress.position()
            main.postDelayed({ if (started) tune(if (live) null else at, quiet = true) }, 5_000)
        }
    }

    private companion object {
        const val FONT_RETRY_MS = 30_000L
        const val STALE_MS = 2 * 3600_000L + 10 * 60_000L // homehub syncs hourly
        const val LIVE_WITHIN_MS = 5_000L
        const val DRIFT_EVERY_MS = 5 * 60_000L
        const val DRIFT_MAX_MS = 3_000L
        const val BLANK_FADE_MS = 100L
        const val BREAK_MAX_MS = 10_000L // a longer wait to the next is off-schedule: tune at once
        const val HELD_STOP_MS = 5_000L // where a held ⏩ stops: short of the end
        const val AT_START_MS = 5_000L // ⏪ this close to the start goes to the programme before
        const val SKIP_CREDITS = "Skip credits  ▸"
        const val SKIP_INTRO = "Skip intro  ▸"
        const val INTRO_TAIL_MS = 3_000L // too near its end to be worth a skip
    }
}
