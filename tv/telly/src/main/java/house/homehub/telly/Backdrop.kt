package house.homehub.telly

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * The guide's background: one of a few drawn styles in the theme's colours, made on the TV at
 * the screen's own resolution, once per theme and style. The style is chosen apart from the theme.
 */
object Backdrop {
    enum class Style(val label: String) {
        OFF("Off"), GLOW("Glow"), NASA("NASA photo"), LANDSCAPE("Landscape photo"), STARS("Starfield"),
        CONTOURS("Contours"),
        BOKEH("Bokeh"), AURORA("Aurora"), MESH("Mesh"), DOTS("Dots"),
    }

    /** Fetches a path from homehub (the photos and their index), set once the app has its client. */
    @Volatile var fetch: ((String) -> ByteArray)? = null

    private const val PHOTO_KEY = "backdrop_photo"

    /** A photo homehub offers, from its index.json: in the "nasa" or "landscape" set. */
    class Photo(val file: String, val title: String, val credit: String, val set: String)

    /** The photo set a background style shows; "" for a drawn one. */
    fun setOf(style: Style) = when (style) {
        Style.NASA -> "nasa"
        Style.LANDSCAPE -> "landscape"
        else -> ""
    }

    /** The photos as last fetched (none until the first photo background is made), in [set]. */
    fun photos(context: Context, set: String? = null): List<Photo> = runCatching {
        val list = org.json.JSONObject(java.io.File(context.filesDir, INDEX).readText()).getJSONArray("photos")
        (0 until list.length()).map { list.getJSONObject(it) }
            .map { Photo(it.getString("file"), it.optString("title"), it.optString("credit"), it.optString("set", "nasa")) }
            .filter { set == null || it.set == set }
    }.getOrDefault(emptyList())

    /** The landscape clips homehub offers, from the index last fetched. */
    fun clips(context: Context): List<Photo> = runCatching {
        val list = org.json.JSONObject(java.io.File(context.filesDir, INDEX).readText()).getJSONArray("clips")
        (0 until list.length()).map { list.getJSONObject(it) }
            .map { Photo(it.getString("file"), it.optString("title"), it.optString("credit"), "clip") }
    }.getOrDefault(emptyList())

    /** Clip [name] if it's already on the TV. */
    fun keptClip(context: Context, name: String): java.io.File? =
        java.io.File(context.filesDir, "backdrop-$name").takeIf { it.length() > 0 }

    /**
     * Every landscape photo and clip, fetched now so the break never waits on the network;
     * clips homehub no longer offers are deleted (call off the main thread).
     */
    fun keepCalm(context: Context) {
        val photos = allPhotos(context, "landscape")
        val clips = clips(context)
        for (p in photos + clips) photoFile(context, p.file)
        val wanted = clips.map { "backdrop-${it.file}" }.toSet()
        context.filesDir.listFiles { f -> f.name.startsWith("backdrop-") && f.name.endsWith(".mp4") }
            ?.filter { it.name !in wanted }?.forEach { it.delete() }
    }

    /** Photo [name], kept on the TV once fetched from homehub; null if it can't be had. */
    fun photoFile(context: Context, name: String): java.io.File? = runCatching {
        val file = java.io.File(context.filesDir, "backdrop-$name")
        if (!file.exists() || file.length() == 0L) {
            val tmp = java.io.File(context.filesDir, "backdrop-$name.tmp")
            tmp.writeBytes(fetch!!("/backdrops/$name"))
            tmp.renameTo(file)
        }
        file
    }.getOrNull()

    /** Every photo homehub offers, the index fetched afresh when it can be. */
    fun allPhotos(context: Context, set: String? = null): List<Photo> {
        runCatching { java.io.File(context.filesDir, INDEX).writeText(String(fetch!!("/backdrops/index.json"))) }
        return photos(context, set)
    }

    /** The photo chosen in Settings; "" picks the one nearest the theme's colour. */
    fun chosenPhoto(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PHOTO_KEY, "") ?: ""

    fun choosePhoto(context: Context, file: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PHOTO_KEY, file).apply()
    }

    private const val INDEX = "backdrops-index.json"

    /** The NASA photo in use, as "title · credit", for Settings. */
    @Volatile var photoCaption: String = ""
        private set

    private const val PREFS = "settings"
    private const val KEY = "backdrop_style"
    private const val OLD_KEY = "backdrop"

    private var made: Pair<String, Bitmap>? = null
    private val lock = Any()

    fun style(context: Context): Style {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { name -> return Style.values().firstOrNull { it.name == name } ?: Style.GLOW }
        return if (prefs.getBoolean(OLD_KEY, true)) Style.GLOW else Style.OFF
    }

    fun setStyle(context: Context, style: Style) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, style.name).apply()
    }

    /** Made ahead, off the main thread, so no frame waits for it; [then] runs on the main thread. */
    fun warm(context: Context, then: (() -> Unit)? = null) {
        val dm = context.resources.displayMetrics
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            bitmap(context, dm.widthPixels, dm.heightPixels)
            then?.let { main.post(it) }
        }.start()
    }

    private fun bitmap(context: Context, w: Int, h: Int): Bitmap? {
        val style = style(context)
        if (style == Style.OFF) return null
        val theme = Themes.current(context)
        val key = "${theme.name}/${style.name}/${chosenPhoto(context)}/${w}x$h"
        synchronized(lock) {
            made?.let { (k, b) -> if (k == key) return b }
            made = null // the old one goes before the new is made: one screen's worth at a time
            val c = colours(context, theme)
            val seed = Themes.all.indexOf(theme)
            val set = setOf(style)
            val b = (if (set.isNotEmpty()) photo(context, c, seed, w, h, set) else null)
                ?: Painter(w, h, c, seed).draw(if (set.isNotEmpty()) Style.GLOW else style)
            made = key to b
            return b
        }
    }

    /** The photo whose main colour is nearest the theme's accent (any, for a grey theme), darkened
     *  under the theme's ground so the guide reads over it; null if homehub has none to give. */
    private fun photo(context: Context, c: Colours, seed: Int, w: Int, h: Int, set: String): Bitmap? = runCatching {
        val dir = context.filesDir
        val indexFile = java.io.File(dir, INDEX)
        val text = runCatching { String(fetch!!("/backdrops/index.json")) }
            .onSuccess { indexFile.writeText(it) }
            .getOrElse { indexFile.readText() }
        val all = org.json.JSONObject(text).getJSONArray("photos")
        val photos = org.json.JSONArray((0 until all.length()).map { all.getJSONObject(it) }
            .filter { it.optString("set", "nasa") == set })
        if (photos.length() == 0) return null
        val hsv = FloatArray(3)
        Color.colorToHSV(c.accent, hsv)
        val chosen = chosenPhoto(context)
        val pick = (0 until photos.length()).map { photos.getJSONObject(it) }
            .firstOrNull { chosen.isNotEmpty() && it.getString("file") == chosen }
            ?: if (hsv[1] < 0.25f) photos.getJSONObject(seed % photos.length())
            else (0 until photos.length()).map { photos.getJSONObject(it) }.minByOrNull { p ->
                val d = kotlin.math.abs(p.getDouble("hue") - hsv[0]).let { min(it, 360 - it) }
                d + (1 - p.optDouble("strength", 0.5)) * 60
            }!!
        val file = photoFile(context, pick.getString("file")) ?: return null
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
        val src = android.graphics.BitmapFactory.decodeFile(file.path,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        // Centre-cropped to the screen's shape.
        val scale = max(w / src.width.toFloat(), h / src.height.toFloat())
        val sw = w / scale
        val sh = h / scale
        val from = Rect(((src.width - sw) / 2).toInt(), ((src.height - sh) / 2).toInt(),
            ((src.width + sw) / 2).toInt(), ((src.height + sh) / 2).toInt())
        canvas.drawBitmap(src, from, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        src.recycle()
        canvas.drawColor((c.ground and 0x00FFFFFF) or (0x84 shl 24))
        val paint = Paint().apply {
            shader = LinearGradient(0f, h * 0.4f, 0f, h.toFloat(), 0, 0x50000000, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        photoCaption = "${pick.optString("title")} · ${pick.optString("credit")}"
        out
    }.getOrNull()

    private class Colours(val ground: Int, val accent: Int, val cell: Int, val cellNow: Int, val text: Int)

    private fun colours(context: Context, t: Themes.Theme): Colours {
        val a = context.obtainStyledAttributes(t.style, intArrayOf(
            R.attr.tellyGround, R.attr.tellyAccent, R.attr.tellyCell, R.attr.tellyCellNow, R.attr.tellyText))
        try {
            return Colours(a.getColor(0, 0), a.getColor(1, 0), a.getColor(2, 0), a.getColor(3, 0), a.getColor(4, 0))
        } finally {
            a.recycle()
        }
    }

    private class Painter(val w: Int, val h: Int, val c: Colours, seed: Int) {
        val b: Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(b)
        val r = Random(seed * 7919 + 17)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        val u = w / 1920f // sizes are given for 1080p and scaled to the screen
        val left = seed % 2 == 0

        fun draw(style: Style): Bitmap {
            canvas.drawColor(c.ground)
            when (style) {
                Style.OFF, Style.GLOW, Style.NASA, Style.LANDSCAPE -> glows(60, 38)
                Style.STARS -> stars()
                Style.CONTOURS -> contours()
                Style.BOKEH -> bokeh()
                Style.AURORA -> aurora()
                Style.MESH -> mesh()
                Style.DOTS -> dots()
            }
            darkenFoot()
            grain()
            return b
        }

        fun alpha(colour: Int, a: Int) = (colour and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

        /** [colour] with its hue turned by [degrees]: a second colour that belongs with the first. */
        fun turned(colour: Int, degrees: Float): Int {
            val hsv = FloatArray(3)
            Color.colorToHSV(colour, hsv)
            hsv[0] = (hsv[0] + degrees + 360f) % 360f
            return Color.HSVToColor(hsv)
        }

        fun mix(a: Int, b: Int, t: Float) = Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())

        fun glow(x: Float, y: Float, radius: Float, colour: Int, a: Int) {
            paint.shader = RadialGradient(x, y, radius, intArrayOf(alpha(colour, a), alpha(colour, 0)),
                null, Shader.TileMode.CLAMP)
            canvas.drawRect(max(0f, x - radius), max(0f, y - radius), min(w.toFloat(), x + radius),
                min(h.toFloat(), y + radius), paint)
            paint.shader = null
        }

        /** A wide glow high on one side, a smaller one low on the other. */
        fun glows(a1: Int, a2: Int) {
            glow(w * (if (left) 0.12f else 0.88f) + r.nextFloat() * 120 * u, h * (0.05f + r.nextFloat() * 0.15f),
                w * 0.8f, c.accent, a1)
            glow(w * (if (left) 0.85f else 0.15f) + r.nextFloat() * 120 * u, h * (0.85f + r.nextFloat() * 0.15f),
                w * 0.55f, c.accent, a2)
        }

        fun stars() {
            glow(w * (if (left) 0.25f else 0.75f), h * 0.3f, w * 0.6f, c.accent, 34)
            glow(w * (if (left) 0.7f else 0.3f), h * 0.15f, w * 0.4f, turned(c.accent, 50f), 22)
            val n = (w * h / 1400)
            for (i in 0 until n) {
                val x = r.nextFloat() * w
                val y = r.nextFloat() * h
                val bright = r.nextFloat().pow(3) // most faint, a few bright
                val rad = (0.5f + bright * 1.4f) * u
                val tint = if (r.nextInt(5) == 0) mix(Color.WHITE, c.accent, 0.5f) else Color.WHITE
                paint.color = alpha(tint, (40 + bright * 200).toInt())
                canvas.drawCircle(x, y, rad, paint)
                if (bright > 0.75f) glow(x, y, rad * 7, tint, 50)
            }
        }

        /** A smooth hilly field, its height lines traced with marching squares. */
        fun contours() {
            glows(30, 20)
            val step = (4 * u).coerceAtLeast(2f)
            val gw = (w / step).toInt() + 2
            val gh = (h / step).toInt() + 2
            val hills = List(9) { floatArrayOf(r.nextFloat() * w, r.nextFloat() * h,
                (0.12f + r.nextFloat() * 0.25f) * w, if (r.nextBoolean()) 1f else -0.7f) }
            val f = Array(gh) { j -> FloatArray(gw) { i ->
                val x = i * step
                val y = j * step
                var v = 0.25f * sin(x / w * 2.3f * PI.toFloat() + 1.3f) * sin(y / h * 1.7f * PI.toFloat() + 0.4f)
                for ((hx, hy, hr, hs) in hills) {
                    val dx = (x - hx) / hr
                    val dy = (y - hy) / hr
                    v += hs * kotlin.math.exp(-(dx * dx + dy * dy))
                }
                v
            } }
            var lo = Float.MAX_VALUE
            var hi = -Float.MAX_VALUE
            for (row in f) for (v in row) { lo = min(lo, v); hi = max(hi, v) }
            val levels = 22
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            for (l in 1 until levels) {
                val iso = lo + (hi - lo) * l / levels
                val major = l % 5 == 0
                paint.strokeWidth = (if (major) 1.6f else 1.1f) * u
                paint.color = alpha(c.accent, if (major) 70 else 38)
                val path = Path()
                for (j in 0 until gh - 1) for (i in 0 until gw - 1) {
                    val a = f[j][i]; val b2 = f[j][i + 1]; val c2 = f[j + 1][i + 1]; val d = f[j + 1][i]
                    val idx = (if (a > iso) 8 else 0) or (if (b2 > iso) 4 else 0) or (if (c2 > iso) 2 else 0) or (if (d > iso) 1 else 0)
                    if (idx == 0 || idx == 15) continue
                    val x = i * step
                    val y = j * step
                    fun t(p: Float, q: Float) = ((iso - p) / (q - p)).coerceIn(0f, 1f)
                    val top = floatArrayOf(x + step * t(a, b2), y)
                    val right = floatArrayOf(x + step, y + step * t(b2, c2))
                    val bottom = floatArrayOf(x + step * t(d, c2), y + step)
                    val leftE = floatArrayOf(x, y + step * t(a, d))
                    fun seg(p: FloatArray, q: FloatArray) { path.moveTo(p[0], p[1]); path.lineTo(q[0], q[1]) }
                    when (idx) {
                        1, 14 -> seg(leftE, bottom)
                        2, 13 -> seg(bottom, right)
                        3, 12 -> seg(leftE, right)
                        4, 11 -> seg(top, right)
                        5 -> { seg(leftE, top); seg(bottom, right) }
                        6, 9 -> seg(top, bottom)
                        7, 8 -> seg(leftE, top)
                        10 -> { seg(leftE, bottom); seg(top, right) }
                    }
                }
                canvas.drawPath(path, paint)
            }
            paint.style = Paint.Style.FILL
        }

        /** Out-of-focus lights: soft-edged discs, bigger ones fainter, clustered to one side. */
        fun bokeh() {
            glows(34, 22)
            val colours = listOf(c.accent, turned(c.accent, 35f), turned(c.accent, -35f), c.text)
            repeat(34) {
                val big = r.nextFloat()
                val rad = (30 + big * big * 200) * u
                val x = (if (left) r.nextFloat().pow(1.6f) else 1 - r.nextFloat().pow(1.6f)) * w
                val y = h * (0.05f + r.nextFloat() * 0.75f)
                val col = colours[r.nextInt(colours.size)]
                val a = (46 - big * 30).toInt()
                paint.shader = RadialGradient(x, y, rad, intArrayOf(alpha(col, a), alpha(col, (a * 0.75f).toInt()),
                    alpha(col, a + 8), alpha(col, 0)), floatArrayOf(0f, 0.8f, 0.92f, 1f), Shader.TileMode.CLAMP)
                canvas.drawCircle(x, y, rad, paint)
            }
            paint.shader = null
        }

        /** Ribbons of light across the top, each a soft vertical band that bends as it goes. */
        fun aurora() {
            glows(24, 16)
            val colours = listOf(c.accent, turned(c.accent, 40f), turned(c.accent, -30f))
            val strip = 3 * u
            for ((k, col) in colours.withIndex()) {
                val base = h * (0.12f + k * 0.1f + r.nextFloat() * 0.06f)
                val amp = h * (0.05f + r.nextFloat() * 0.06f)
                val wave = 1.2f + r.nextFloat() * 1.4f
                val phase = r.nextFloat() * 6f
                val tall = h * (0.18f + r.nextFloat() * 0.12f)
                val strength = 60 - k * 12
                var x = 0f
                while (x < w) {
                    val t = x / w
                    val y = base + amp * sin(t * wave * 2 * PI.toFloat() + phase)
                    val fade = sin(t * PI.toFloat()).pow(0.6f) * (0.6f + 0.4f * sin(t * 9f + phase + k))
                    val a = (strength * fade).toInt()
                    paint.shader = LinearGradient(0f, y - tall * 0.15f, 0f, y + tall,
                        intArrayOf(alpha(col, 0), alpha(col, a), alpha(col, a / 3), alpha(col, 0)),
                        floatArrayOf(0f, 0.15f, 0.5f, 1f), Shader.TileMode.CLAMP)
                    canvas.drawRect(x, y - tall * 0.15f, x + strip + 1, y + tall, paint)
                    x += strip
                }
            }
            paint.shader = null
        }

        /** Four colours blended corner to corner. */
        fun mesh() {
            val corners = intArrayOf(
                mix(c.ground, c.accent, 0.34f), mix(c.ground, turned(c.accent, 45f), 0.24f),
                mix(c.ground, turned(c.accent, -40f), 0.2f), mix(c.ground, c.cellNow, 0.42f))
            if (!left) corners.reverse()
            val sw = 64
            val sh = 36
            val small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            for (j in 0 until sh) for (i in 0 until sw) {
                val x = i / (sw - 1f)
                val y = j / (sh - 1f)
                // Smoothstep, so the blend has no visible seams.
                val sx = x * x * (3 - 2 * x)
                val sy = y * y * (3 - 2 * y)
                small.setPixel(i, j, mix(mix(corners[0], corners[1], sx), mix(corners[2], corners[3], sx), sy))
            }
            canvas.drawBitmap(small, null, android.graphics.Rect(0, 0, w, h),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
            small.recycle()
        }

        /** A fine grid of dots over a faint glow. */
        fun dots() {
            glows(36, 22)
            val gap = 22 * u
            val rad = 1.3f * u
            var y = gap / 2
            while (y < h) {
                var x = gap / 2
                while (x < w) {
                    // Brighter near the top, so the grid's busy rows sit on a quieter part.
                    paint.color = alpha(c.text, (26 * (1.1f - y / h)).toInt())
                    canvas.drawCircle(x, y, rad, paint)
                    x += gap
                }
                y += gap
            }
        }

        /** Darker towards the foot, where the grid is busiest. */
        fun darkenFoot() {
            paint.shader = LinearGradient(0f, h * 0.4f, 0f, h.toFloat(), 0, 0x40000000, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            paint.shader = null
        }

        /** A light speckle that keeps the gradients from banding: a small random tile, repeated. */
        fun grain() {
            val n = 256
            val px = IntArray(n * n) {
                val v = r.nextInt(13) - 6
                if (v >= 0) Color.argb(v, 255, 255, 255) else Color.argb(-v, 0, 0, 0)
            }
            val tile = Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
            paint.shader = android.graphics.BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            paint.shader = null
        }
    }

    private val src = Rect()
    private val dst = RectF()
    private val at = IntArray(2)
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    /** Draws the part of the screen's backdrop that lies under [view]; false: none to draw. */
    fun drawUnder(view: View, canvas: Canvas): Boolean {
        val dm = view.resources.displayMetrics
        val b = bitmap(view.context, dm.widthPixels, dm.heightPixels) ?: return false
        view.getLocationOnScreen(at)
        src.set(0, 0, b.width, b.height)
        dst.set(-at[0].toFloat(), -at[1].toFloat(), dm.widthPixels - at[0].toFloat(), dm.heightPixels - at[1].toFloat())
        canvas.drawBitmap(b, src, dst, filter)
        return true
    }
}

/** The backdrop behind the guide's details, with the focused programme's colour over it. */
class BackdropView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val ground = Themes.color(context, R.attr.tellyGround)

    /** The programme's colour, eased in by Dressing; transparent: the backdrop alone. */
    var tint: Int = Color.TRANSPARENT
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        if (!Backdrop.drawUnder(this, canvas)) canvas.drawColor(ground)
        canvas.drawColor(tint)
    }
}
