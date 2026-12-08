package house.homehub.telly

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.TransitionDrawable
import android.view.View
import android.widget.ImageView

/**
 * Colour from the art: the banner takes the title's colour and logo, and the guide's
 * detail band eases to the focused programme's colour with its art faint behind.
 */
class Dressing(
    private val context: Context,
    private val v: PlayerViews,
    private val images: () -> Images?,
    private val guideShows: (title: String) -> Boolean, // the guide is open on [title]
) {
    private var dressedFor: String? = null
    private val tints = HashMap<String, Int>() // title -> colour from its art
    private val ground get() = Themes.color(context, R.attr.tellyGround)

    /** The banner in [title]'s colours, with its logo for a title when Jellyfin has one. */
    fun banner(title: String) {
        if (title == dressedFor) return
        dressedFor = title
        v.titleLogo.visibility = View.GONE
        v.title.visibility = View.VISIBLE
        v.banner.background = scrim(tints[title])
        val images = images() ?: return
        if (title.isEmpty()) return
        tintOf(title) { tint -> if (dressedFor == title) v.banner.background = scrim(tint) }
        if (!Images.isJellyfin(title)) return
        val dp = context.resources.displayMetrics.density
        images.logo(title, (48 * dp).toInt()) { logo ->
            if (dressedFor != title || logo == null) return@logo
            v.titleLogo.setImageBitmap(logo)
            v.titleLogo.visibility = View.VISIBLE
            v.title.visibility = View.GONE
        }
    }

    /** The guide's detail band eases to [title]'s colour; "" for none. [current]: still wanted when the art comes. */
    fun guide(title: String, current: (String) -> Boolean = guideShows) {
        val from = v.gBackdrop.tint
        val ease = { to: Int ->
            ValueAnimator.ofArgb(from, to).apply {
                duration = 100
                addUpdateListener { v.gBackdrop.tint = it.animatedValue as Int }
            }.start()
        }
        if (title.isEmpty()) {
            v.gArt.setImageDrawable(null)
            return ease(Color.TRANSPARENT)
        }
        images()?.backdrop(title, GUIDE_ART_PX) { art -> if (current(title)) crossfade(v.gArt, art) }
        tintOf(title) { tint -> if (current(title)) ease(tint ?: Color.TRANSPARENT) }
    }

    /** [art] fades in over what [view] shows. */
    private fun crossfade(view: ImageView, art: Bitmap?) {
        val old = view.drawable.let { (it as? TransitionDrawable)?.getDrawable(1) ?: it }
        if (art == null || old == null) return view.setImageBitmap(art)
        val next = TransitionDrawable(arrayOf(old, BitmapDrawable(view.resources, art))).apply { isCrossFadeEnabled = true }
        view.setImageDrawable(next)
        next.startTransition(CROSSFADE_MS)
    }

    /** [title]'s colour, from a small copy of its backdrop (worked out once). */
    private fun tintOf(title: String, done: (Int?) -> Unit) {
        tints[title]?.let { return done(it) }
        val images = images() ?: return done(null)
        images.backdrop(title, TINT_ART_PX) { art ->
            if (art != null) tints[title] = Images.tint(art)
            done(tints[title])
        }
    }

    /** The banner's fade from clear to dark, in [tint] (null: the plain ground). */
    private fun scrim(tint: Int?): GradientDrawable {
        val base = tint ?: ground
        fun a(alpha: Int) = (base and 0x00FFFFFF) or (alpha shl 24)
        return GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(a(0xF0), a(0xB0), a(0)))
    }

    private companion object {
        const val TINT_ART_PX = 160 // the art a colour is taken from: small is enough
        const val GUIDE_ART_PX = 640 // faint behind the guide's details: soft is fine
        const val CROSSFADE_MS = 100
    }
}
