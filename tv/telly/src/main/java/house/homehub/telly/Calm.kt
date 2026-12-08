package house.homehub.telly

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.view.TextureView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import java.io.File
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.Executor

/**
 * The calm break between programmes: a landscape drifting slowly closer, or with Calm video a
 * landscape clip kept on the TV, still and unzoomed (opening on its first frame as a still,
 * moving once its decoder starts, the still staying if it can't); at the bottom left
 * "Next", the next programme's title art (or its name), and its season and episode or year; its
 * network's logo top right; a soft pad sound. It fills the schedule's break after a programme
 * ends, the programme's sound easing away, and goes once the next plays steadily, its sound
 * easing in.
 */
class Calm(
    private val activity: Activity,
    private val io: Executor,
    private val player: () -> ExoPlayer,
    private val images: () -> Images?,
) {
    private val main = Handler(Looper.getMainLooper())
    private val dp = activity.resources.displayMetrics.density
    private val root = FrameLayout(activity).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF000000.toInt())
        elevation = 20 * dp
    }
    private val photo = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val moving = TextureView(activity).apply { alpha = 0f }
    private var clipPlayer: ExoPlayer? = null
    private val shade = View(activity).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0, 0x33000000, 0xB3000000.toInt()))
    }
    private val next = TextView(activity).apply {
        text = "NEXT"
        setTextColor(0xB3FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.CAPTION)
        letterSpacing = 0.2f
    }
    private val titleArt = ImageView(activity).apply { adjustViewBounds = true; alpha = 0f }
    private val titleText = TextView(activity).apply {
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.LARGE)
    }
    private val line = TextView(activity).apply {
        setTextColor(0xD9FFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY)
        letterSpacing = 0.04f
    }
    private val logo = ImageView(activity).apply { alpha = 0f; adjustViewBounds = true }

    private var ready: Bitmap? = null
    private var readyClip: File? = null
    private var lastPhoto = ""
    private var shownAt = 0L
    private var steady = false
    private var showing = false
    private var volume: ValueAnimator? = null
    private val sounds = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).build()
    private val pad = sounds.load(activity, R.raw.calm_pad, 1)
    private var drift: ValueAnimator? = null

    val up get() = showing

    init {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val inset = (INSET * dp).toInt()
        root.addView(photo, FrameLayout.LayoutParams(match, match))
        root.addView(moving, FrameLayout.LayoutParams(match, match))
        root.addView(shade, FrameLayout.LayoutParams(match, match))
        val words = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        words.addView(next, LinearLayout.LayoutParams(wrap, wrap).apply { bottomMargin = (Space.S * dp).toInt() })
        words.addView(titleArt, LinearLayout.LayoutParams((TITLE_W * dp).toInt(), wrap).apply {
            bottomMargin = (Space.M * dp).toInt()
        })
        words.addView(titleText, LinearLayout.LayoutParams(wrap, wrap))
        words.addView(line, LinearLayout.LayoutParams(wrap, wrap))

        root.addView(words, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.START)
            .apply { setMargins(inset, 0, 0, inset) })
        root.addView(logo, FrameLayout.LayoutParams((96 * dp).toInt(), wrap, Gravity.TOP or Gravity.END)
            .apply { setMargins(0, inset, inset, 0) })
        activity.findViewById<ViewGroup>(R.id.root).addView(root, FrameLayout.LayoutParams(match, match))
        prepare()
    }

    /**
     * A landscape ready for next time, other than the last one shown: with Calm video a clip
     * already on the TV and its first frame, else a photo.
     */
    fun prepare() {
        val video = Between.style(activity) == Between.Style.VIDEO
        if (ready != null && (readyClip != null) == video) return
        io.execute {
            if (video) {
                val clips = Backdrop.clips(activity).filter { it.file != lastPhoto }.shuffled()
                for (pick in clips) {
                    val file = Backdrop.keptClip(activity, pick.file) ?: continue
                    val frame = firstFrame(file) ?: continue
                    main.post { ready = frame; readyClip = file; lastPhoto = pick.file }
                    return@execute
                }
            }
            val photos = Backdrop.allPhotos(activity, "landscape").filter { it.file != lastPhoto }
            val pick = photos.randomOrNull() ?: return@execute
            val file = Backdrop.photoFile(activity, pick.file) ?: return@execute
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= SCREEN_PX) sample *= 2
            val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return@execute
            main.post { ready = bitmap; readyClip = null; lastPhoto = pick.file }
        }
    }

    private fun firstFrame(file: File): Bitmap? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.path)
            r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SCREEN_PX, SCREEN_PX * 9 / 16)
        } finally {
            r.release()
        }
    }.getOrNull()

    private fun play(clip: File) {
        val p = ExoPlayer.Builder(activity).build()
        clipPlayer = p
        var tries = 0
        p.volume = 0f
        p.repeatMode = Player.REPEAT_MODE_ONE
        p.setVideoTextureView(moving)
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (clipPlayer === p) moving.animate().alpha(1f).setDuration(FADE_MS).start()
            }

            // The programme's decoder is let go asynchronously; until it is, the clip's can't start.
            override fun onPlayerError(error: PlaybackException) {
                if (clipPlayer !== p) return
                if (++tries > CLIP_TRIES) return stopClip()
                main.postDelayed({ if (clipPlayer === p) p.prepare() }, CLIP_RETRY_MS)
            }
        })
        p.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(clip)))
        p.playWhenReady = true
        p.prepare()
    }

    private fun stopClip() {
        clipPlayer?.release()
        clipPlayer = null
        moving.animate().cancel()
        moving.alpha = 0f
    }

    /** In, for [title] (whose art is looked up) with [about] under it and [network]'s logo. */
    fun show(title: String, artTitle: String?, about: String, network: String?): Boolean {
        val bitmap = ready ?: return false.also { prepare() }
        val clip = readyClip
        ready = null
        readyClip = null
        steady = false
        showing = true
        shownAt = SystemClock.uptimeMillis()
        photo.setImageBitmap(bitmap)
        stopClip()
        if (clip != null) play(clip)
        titleText.text = title
        titleText.visibility = View.VISIBLE
        titleArt.visibility = View.GONE
        titleArt.alpha = 0f
        line.text = about
        line.visibility = if (about.isEmpty()) View.GONE else View.VISIBLE

        logo.alpha = 0f
        val images = images()
        if (artTitle != null) images?.logo(artTitle, (TITLE_H * dp).toInt()) { art ->
            if (art == null || !showing) return@logo
            titleArt.setImageBitmap(art)
            titleArt.visibility = View.VISIBLE
            titleText.visibility = View.GONE
            titleArt.animate().alpha(1f).setDuration(FADE_MS).start()
        }
        if (network != null) images?.network(network, (96 * dp).toInt()) { got ->
            if (got == null || !showing) return@network
            logo.setImageBitmap(got)
            logo.animate().alpha(LOGO_ALPHA).setDuration(FADE_MS).start()
        }
        root.alpha = 0f
        root.visibility = View.VISIBLE
        root.animate().cancel()
        root.animate().alpha(1f).setDuration(FADE_MS).start()
        drift?.cancel()
        photo.scaleX = 1f; photo.scaleY = 1f
        if (clip == null) drift = ValueAnimator.ofFloat(1f, DRIFT_SCALE).apply {
            duration = MAX_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                val k = it.animatedValue as Float
                photo.scaleX = k; photo.scaleY = k
            }
            start()
        }
        fadeVolume(to = 0f, ms = SOUND_OUT_MS)
        sounds.play(pad, SOUND_VOLUME, SOUND_VOLUME, 1, 0, 1f)
        main.removeCallbacks(giveUp)
        main.postDelayed(giveUp, MAX_MS)
        prepare()
        return true
    }

    /**
     * The next programme is loading: the break waits for it to play steadily, a clip held on
     * its last frame and let go so the programme has the decoder (the TV can't run both).
     */
    fun tuned() {
        if (clipPlayer != null) {
            runCatching { moving.getBitmap(SCREEN_PX, SCREEN_PX * 9 / 16) }.getOrNull()?.let { photo.setImageBitmap(it) }
            stopClip()
        }
        main.removeCallbacks(onSteady)
        steady = false
    }

    fun playing(isPlaying: Boolean) {
        main.removeCallbacks(onSteady)
        if (isPlaying && showing) main.postDelayed(onSteady, STEADY_MS)
    }

    private val onSteady = Runnable { steady = true; hideWhenDue() }
    private val giveUp = Runnable { hide() }

    private fun hideWhenDue() {
        if (!showing || !steady) return
        val wait = shownAt + MIN_MS - SystemClock.uptimeMillis()
        if (wait > 0) main.postDelayed({ hideWhenDue() }, wait) else hide()
    }

    /** Out, the programme's sound easing back in. */
    fun hide() {
        main.removeCallbacks(giveUp)
        main.removeCallbacks(onSteady)
        fadeVolume(to = 1f, ms = SOUND_IN_MS)
        if (!showing) return
        showing = false
        root.animate().cancel()
        root.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
            root.visibility = View.GONE
            drift?.cancel()
            stopClip()
            photo.setImageDrawable(null)
        }.start()
    }

    fun release() {
        stopClip()
        sounds.release()
    }

    private fun fadeVolume(to: Float, ms: Long) {
        volume?.cancel()
        val p = player()
        volume = ValueAnimator.ofFloat(p.volume, to).apply {
            duration = ms
            addUpdateListener { p.volume = it.animatedValue as Float }
            start()
        }
    }

    companion object {
        const val MIN_MS = 4_000L // the schedule's break
        const val MAX_MS = 12_000L
        const val FADE_MS = 100L
        const val STEADY_MS = 1_000L // past the first frames and the clean-up after the break
        const val SOUND_OUT_MS = 400L
        const val SOUND_IN_MS = 800L
        const val SOUND_VOLUME = 0.5f
        const val DRIFT_SCALE = 1.06f
        const val LOGO_ALPHA = 0.6f
        const val INSET = 64
        const val TITLE_W = 360 // the title art's widest
        const val TITLE_H = 120
        const val SCREEN_PX = 1920
        const val CLIP_TRIES = 8
        const val CLIP_RETRY_MS = 150L
    }
}
