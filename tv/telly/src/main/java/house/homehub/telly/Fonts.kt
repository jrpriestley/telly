package house.homehub.telly

import android.content.Context
import android.graphics.Typeface
import java.io.File

/**
 * Ember, the house font, fetched from homehub the first time and kept in the app's files
 * (it's never in the repo or the APK). Until it's here, the system font.
 */
object Fonts {
    private val names = listOf("ember-400.ttf", "ember-700.ttf")

    /** The regular and bold faces, fetching them if need be (call off the main thread). */
    fun load(context: Context, telly: Telly): Pair<Typeface, Typeface>? = runCatching {
        val faces = names.map { name ->
            val file = File(context.filesDir, name)
            if (!file.exists() || file.length() == 0L) {
                val tmp = File(context.filesDir, "$name.tmp")
                tmp.writeBytes(telly.bytes("/fonts/$name"))
                tmp.renameTo(file)
            }
            Typeface.createFromFile(file)
        }
        faces[0] to faces[1]
    }.getOrNull()
}
