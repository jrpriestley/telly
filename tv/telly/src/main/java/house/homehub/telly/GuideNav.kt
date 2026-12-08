package house.homehub.telly

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The guide's movement rules, apart from drawing, so they can be checked on their own. */
object GuideNav {
    const val HALF_HOUR = 30 * 60_000L

    /**
     * The time ▲ ▼ keep to once a programme from [start] to [end] is highlighted: the moment in
     * it closest to [now], kept to the times on screen. On now: now (and it follows the clock).
     * Later: its start. Earlier: its end. ▲ ▼ take what's on at that time and leave it be.
     */
    fun focusTime(start: Long, end: Long, now: Long, windowStart: Long, span: Long): Long = when {
        now in start until end -> now
        start > now -> max(start, windowStart)
        else -> min(end - 1, windowStart + span - 1)
    }.coerceIn(windowStart, windowStart + span - 1)

    /** One step rolls round; a page (CH+ CH−) stops at the ends. */
    fun step(at: Int, step: Int, size: Int): Int =
        if (abs(step) == 1) Math.floorMod(at + step, size) else (at + step).coerceIn(0, size - 1)

    /** The programme on at [t] in a row, else the next one after it. */
    fun cellAt(airings: List<Airing>, t: Long): Int {
        val i = airings.indexOfFirst { it.start <= t && t < it.end }
        return if (i >= 0) i else airings.indexOfFirst { it.start >= t }.coerceAtLeast(0)
    }

    /** The first row on screen, so [row] is in view and no space is left below the last. */
    fun firstRow(row: Int, firstRow: Int, shown: Int, size: Int): Int {
        var first = min(firstRow, max(0, size - shown))
        if (row < first) first = row
        if (row >= first + shown) first = row - shown + 1
        return first
    }

    /** The time ▲ ▼ look for in the next row: [anchor], kept inside the times on screen. */
    fun rowTime(anchor: Long, windowStart: Long, span: Long): Long =
        anchor.coerceIn(windowStart, windowStart + span - 1)

    /**
     * Where the times start, so [airing] is in view. [holdTime]: the times stay while at
     * least [minShown] of it (or all of it, if shorter) is on screen. A programme on now
     * keeps the grid at now; the times stay on half-hours and never pass the end of the data.
     */
    fun windowStart(
        airing: Airing, windowStart: Long, span: Long, now: Long, floorNow: Long, dataEnd: Long,
        holdTime: Boolean, minShown: Long = 1,
    ): Long {
        val shown = min(airing.end, windowStart + span) - max(airing.start, windowStart)
        if (holdTime && shown >= min(minShown, airing.end - airing.start)) return windowStart
        var out = windowStart
        val start = if (airing.start <= now && now < airing.end) max(airing.start, now - now % HALF_HOUR)
            else max(airing.start, floorNow)
        if (start < out || start >= out + span - HALF_HOUR / 2) out = max(floorNow, start - start % HALF_HOUR)
        if (out + span > dataEnd) {
            val fit = dataEnd - span
            out = max(floorNow, fit - Math.floorMod(fit, HALF_HOUR))
        }
        return out
    }
}
