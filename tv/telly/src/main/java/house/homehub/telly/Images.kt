package house.homehub.telly

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Art from Jellyfin, asked for at the size it's drawn, decoded off the main thread and
 * kept in a small memory cache (spec, "Look and feel").
 */
class Images(private val jellyfin: String, private val homehub: (String) -> ByteArray? = { null }) {
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val missing = HashSet<String>() // asked once, Jellyfin has none
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    /** [title]'s backdrop (or its poster, failing that), [width] px wide; null if there's none. */
    fun backdrop(title: String, width: Int, done: (Bitmap?) -> Unit) {
        val key = "$title@$width"
        cache.get(key)?.let { return done(it) }
        if (key in missing) return done(null)
        pool.execute {
            val image = if (Abstract.isArt(title)) Abstract.draw(title, width)
                else if (title.startsWith(ART)) homehub("/art/${title.removePrefix(ART)}")?.let { wide(it, width) }
                else fetch("/Items/$title/Images/Backdrop?fillWidth=$width&quality=80")
                    ?: fetch("/Items/$title/Images/Primary?fillWidth=$width&quality=80")
            main.post {
                if (image != null) cache.put(key, image) else missing.add(key)
                done(image)
            }
        }
    }

    /** An item's main image (a poster, a person's photo, an episode's still), [width] px wide. */
    fun primary(id: String, width: Int, done: (Bitmap?) -> Unit) =
        image("primary:$id@$width", "/Items/$id/Images/Primary?fillWidth=$width&quality=85", done)

    /** [title]'s logo (a series' or film's title art), [height] px tall; null if none. */
    fun logo(title: String, height: Int, done: (Bitmap?) -> Unit) =
        image("logo:$title@$height", "/Items/$title/Images/Logo?fillHeight=$height&format=png", done)

    /** A network's art (Jellyfin's studio image), [height] px tall; null if none. */
    fun network(name: String, height: Int, done: (Bitmap?) -> Unit) = image(
        "studio:$name@$height",
        "/Studios/${URLEncoder.encode(name, "UTF-8").replace("+", "%20")}/Images/Thumb?fillHeight=$height",
        done,
    )

    /** A channel's logo, [height] px tall: a network's from Jellyfin, a live channel's from
     *  homehub; null for any other channel, or when there's none. */
    fun channel(ch: Channel, height: Int, done: (Bitmap?) -> Unit) = when (ch.kind) {
        "network" -> network(ch.name, height, done)
        "live", "pluto" -> {
            val key = "live:${ch.number}@$height"
            cache.get(key)?.let { done(it) } ?: if (key in missing) done(null) else pool.execute {
                val image = homehub("/logos/${ch.number}")?.let { scaled(it, height) }
                main.post {
                    if (image != null) cache.put(key, image) else missing.add(key)
                    done(image)
                }
            }
        }
        else -> done(null)
    }

    private fun wide(data: ByteArray, width: Int): Bitmap? {
        val image = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
        if (image.width <= width) return image
        val height = (image.height * width / image.width.toFloat()).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(image, width, height, true)
    }

    private fun scaled(data: ByteArray, height: Int): Bitmap? {
        val image = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
        if (image.height <= height) return image
        val width = (image.width * height / image.height.toFloat()).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(image, width, height, true)
    }

    /** One image by path, cached under [key]; a miss is remembered too. */
    private fun image(key: String, path: String, done: (Bitmap?) -> Unit) {
        cache.get(key)?.let { return done(it) }
        if (key in missing) return done(null)
        pool.execute {
            val image = fetch(path)
            main.post {
                if (image != null) cache.put(key, image) else missing.add(key)
                done(image)
            }
        }
    }

    private fun fetch(path: String): Bitmap? = runCatching {
        val conn = URL(jellyfin + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 4_000
        conn.readTimeout = 8_000
        try {
            if (conn.responseCode != 200) null
            else conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    fun close() = pool.shutdownNow()

    companion object {
        const val ART = "art:" // a picture homehub keeps: a Pluto TV programme's

        /** Whether [title] is a Jellyfin id (not drawn or kept on homehub). */
        fun isJellyfin(title: String) = !title.contains(':')

        /**
         * A dark, muted colour from [art], for tinting what sits around it: the average of
         * a small copy, its most colourful pixels counted most, then kept dim and soft so
         * white text stays easy to read on it.
         */
        fun tint(art: Bitmap): Int {
            val small = Bitmap.createScaledBitmap(art, 24, 14, true)
            var r = 0.0
            var g = 0.0
            var b = 0.0
            var weight = 0.0
            val hsv = FloatArray(3)
            for (y in 0 until small.height) for (x in 0 until small.width) {
                val c = small.getPixel(x, y)
                Color.colorToHSV(c, hsv)
                val w = 0.15 + hsv[1] * hsv[2]
                r += Color.red(c) * w
                g += Color.green(c) * w
                b += Color.blue(c) * w
                weight += w
            }
            if (small !== art) small.recycle()
            Color.colorToHSV(Color.rgb((r / weight).toInt(), (g / weight).toInt(), (b / weight).toInt()), hsv)
            hsv[1] = hsv[1].coerceAtMost(0.55f)
            hsv[2] = 0.2f
            return Color.HSVToColor(hsv)
        }
    }
}
