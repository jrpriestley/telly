package house.homehub.telly

import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.Executor

/** What's playing and where, sent to homehub each minute (spec, "Continue watching"). */
class Progress(
    private val s: Session,
    private val player: () -> ExoPlayer,
    private val telly: Telly,
    private val background: Executor,
) {
    private var playedMs = 0L // played since the last report
    private var lastReport = 0L

    /** Each second. */
    fun tick() {
        if (!s.started) return
        if (player().isPlaying) playedMs += 1_000
        if (telly.serverNow() - lastReport >= REPORT_EVERY_MS) flush()
    }

    fun flush() {
        val played = playedMs
        playedMs = 0
        lastReport = telly.serverNow()
        if (played <= 0) return
        val (item, ch, at) = playing() ?: return
        background.execute { runCatching { telly.progress(item, ch, at, played) } }
    }

    /** Where this TV is in [d], in ms from its start. */
    fun inDemand(d: Demand): Long = (d.play?.startsAtMs ?: 0) + player().currentPosition

    /** Where this TV is in the schedule (homehub's epoch ms). */
    fun position(): Long {
        val got = s.now ?: return telly.serverNow()
        val play = got.play ?: return got.airing.start + got.offsetMs + (telly.serverNow() - s.lastDriftCheck)
        if (play.isStream) return telly.serverNow()
        return got.airing.start + play.startsAtMs + player().currentPosition
    }

    /** Into the programme playing, in ms from its start. */
    fun inProgramme(): Long? {
        s.demand?.let { return inDemand(it) }
        val got = s.now ?: return null
        if (got.play == null) return null
        return position() - got.airing.start
    }

    private fun playing(): Triple<String, Int?, Long>? {
        s.demand?.let { return Triple(it.item.item, null, inDemand(it)) }
        val got = s.now ?: return null
        if (got.play == null || got.airing.item.isEmpty()) return null
        return Triple(got.airing.item, got.channel.number, position() - got.airing.start)
    }

    private companion object {
        const val REPORT_EVERY_MS = 60_000L
    }
}
