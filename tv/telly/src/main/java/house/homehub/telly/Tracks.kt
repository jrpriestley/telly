package house.homehub.telly

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks as PlayerTracks
import androidx.media3.exoplayer.ExoPlayer
import java.util.Locale

/**
 * Subtitles and audio for what's playing. A choice is kept as this TV's preference (by
 * language), so later programmes and channels follow it. Subtitles off still shows
 * forced ones (a film's foreign-language lines).
 */
class Tracks(context: Context, private val player: () -> ExoPlayer) {
    private val prefs = context.getSharedPreferences("tracks", Context.MODE_PRIVATE)

    /** The saved choices, before anything plays. */
    fun applySaved() {
        val p = player()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage(prefs.getString(TEXT, null))
            .setIgnoredTextSelectionFlags(if (prefs.getString(TEXT, null) == null) C.SELECTION_FLAG_DEFAULT else 0)
            .setPreferredAudioLanguage(prefs.getString(AUDIO, null))
            .build()
    }

    /** The action's label, or null when there's nothing to choose. */
    fun label(): String? {
        val text = groups(C.TRACK_TYPE_TEXT).isNotEmpty()
        val audio = groups(C.TRACK_TYPE_AUDIO).sumOf { it.length } > 1
        return when {
            text && audio -> "Subtitles & audio"
            text -> "Subtitles"
            audio -> "Audio"
            else -> null
        }
    }

    /** For the menu: each choice, ✓ on the ones in use, and which to highlight. */
    fun choices(): Pair<List<Pair<String, () -> Unit>>, Int> {
        val out = mutableListOf<Pair<String, () -> Unit>>()
        var focus = 0
        val texts = groups(C.TRACK_TYPE_TEXT)
        if (texts.isNotEmpty()) {
            val anyOn = texts.any { g -> (0 until g.length).any { g.isTrackSelected(it) && !forced(g.getTrackFormat(it)) } }
            out += mark(!anyOn, "Subtitles off") to { subtitlesOff() }
            for ((g, i) in tracksOf(texts)) {
                val f = g.getTrackFormat(i)
                if (forced(f)) continue
                val on = g.isTrackSelected(i)
                if (on) focus = out.size
                out += mark(on, "Subtitles: ${name(f)}") to { choose(C.TRACK_TYPE_TEXT, g, i, TEXT, f) }
            }
        }
        val audios = groups(C.TRACK_TYPE_AUDIO)
        if (audios.sumOf { it.length } > 1) {
            for ((g, i) in tracksOf(audios)) {
                val f = g.getTrackFormat(i)
                out += mark(g.isTrackSelected(i), "Audio: ${name(f)}${channels(f)}") to
                    { choose(C.TRACK_TYPE_AUDIO, g, i, AUDIO, f) }
            }
        }
        return out.distinctBy { it.first }.take(MAX_CHOICES) to focus
    }

    private fun subtitlesOff() {
        prefs.edit().remove(TEXT).apply()
        val p = player()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setPreferredTextLanguage(null)
            .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
    }

    private fun choose(type: Int, g: PlayerTracks.Group, i: Int, key: String, f: Format) {
        f.language?.let { prefs.edit().putString(key, it).apply() }
        val p = player()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(type)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
            .apply {
                if (type == C.TRACK_TYPE_TEXT) setPreferredTextLanguage(f.language).setIgnoredTextSelectionFlags(0)
                else setPreferredAudioLanguage(f.language)
            }
            .build()
    }

    private fun groups(type: Int) = player().currentTracks.groups.filter { it.type == type && it.isSupported }

    private fun tracksOf(groups: List<PlayerTracks.Group>) =
        groups.flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }

    private fun forced(f: Format) = f.selectionFlags and C.SELECTION_FLAG_FORCED != 0

    private fun mark(on: Boolean, label: String) = (if (on) "✓  " else "     ") + label

    private fun name(f: Format): String {
        val language = f.language?.takeIf { it != C.LANGUAGE_UNDETERMINED && it != "und" }
            ?.let { Locale.forLanguageTag(it).displayLanguage.ifEmpty { it } }
        val label = f.label?.takeIf { it.isNotBlank() && !it.equals(language, ignoreCase = true) }
        return listOfNotNull(language, label).joinToString(" · ").ifEmpty { "Unnamed" }
    }

    private fun channels(f: Format) = when (f.channelCount) {
        1 -> " (mono)"
        2 -> " (stereo)"
        6 -> " (5.1)"
        8 -> " (7.1)"
        else -> ""
    }

    private companion object {
        const val TEXT = "text"
        const val AUDIO = "audio"
        const val MAX_CHOICES = 12
    }
}
