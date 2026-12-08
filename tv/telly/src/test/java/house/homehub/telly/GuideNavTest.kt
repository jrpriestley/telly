package house.homehub.telly

import org.junit.Assert.assertEquals
import org.junit.Test

class GuideNavTest {
    private val min = 60_000L
    private val half = GuideNav.HALF_HOUR
    private val span = 3 * half
    private val t0 = 1_800_000_000_000L - 1_800_000_000_000L % half // a half-hour

    private fun airing(start: Long, end: Long) =
        Airing(start, end, "episode", "", "item", "", "", "Show", 1, 1, 0, "")

    @Test fun `one step rolls round both ends`() {
        assertEquals(0, GuideNav.step(4, +1, 5))
        assertEquals(4, GuideNav.step(0, -1, 5))
        assertEquals(2, GuideNav.step(1, +1, 5))
    }

    @Test fun `a page stops at the ends`() {
        assertEquals(4, GuideNav.step(2, +8, 5))
        assertEquals(0, GuideNav.step(2, -8, 5))
    }

    @Test fun `the cell is the programme on at the time, else the next`() {
        val row = listOf(airing(t0, t0 + 20 * min), airing(t0 + 30 * min, t0 + 60 * min))
        assertEquals(0, GuideNav.cellAt(row, t0 + 5 * min))
        assertEquals(1, GuideNav.cellAt(row, t0 + 25 * min))
        assertEquals(0, GuideNav.cellAt(emptyList(), t0))
    }

    @Test fun `rows scroll only to keep the focused one on screen`() {
        assertEquals(3, GuideNav.firstRow(row = 4, firstRow = 3, shown = 5, size = 20))
        assertEquals(6, GuideNav.firstRow(row = 10, firstRow = 3, shown = 5, size = 20))
        assertEquals(2, GuideNav.firstRow(row = 2, firstRow = 3, shown = 5, size = 20))
        assertEquals(15, GuideNav.firstRow(row = 19, firstRow = 18, shown = 5, size = 20))
    }

    @Test fun `up and down keep the times while the programme is partly on screen`() {
        val window = t0 + 2 * half
        val film = airing(t0 - 2 * half, window + 10 * min) // started long before the left edge
        assertEquals(window, GuideNav.windowStart(film, window, span, now = t0, floorNow = t0,
            dataEnd = t0 + 48 * half, holdTime = true))
    }

    @Test fun `up and down move the times when the programme is off screen`() {
        val window = t0 + 4 * half
        val earlier = airing(t0, t0 + half)
        assertEquals(t0, GuideNav.windowStart(earlier, window, span, now = t0, floorNow = t0,
            dataEnd = t0 + 48 * half, holdTime = true))
    }

    @Test fun `a programme on now keeps the grid at now`() {
        val now = t0 + 10 * min
        val long = airing(t0 - 4 * half, t0 + half)
        assertEquals(t0, GuideNav.windowStart(long, t0 + 4 * half, span, now, floorNow = t0,
            dataEnd = t0 + 48 * half, holdTime = false))
    }

    @Test fun `the times never run past the data and stay on half-hours`() {
        val late = airing(t0 + 10 * half, t0 + 11 * half)
        val dataEnd = t0 + 11 * half + 10 * min
        val got = GuideNav.windowStart(late, t0, span, now = t0, floorNow = t0, dataEnd = dataEnd, holdTime = false)
        assertEquals(0L, got % half)
        assert(got + span <= dataEnd + half)
    }

    @Test fun `up and down look for the programme at a time on screen`() {
        val window = t0 + 4 * half
        assertEquals(window, GuideNav.rowTime(t0, window, span))
        assertEquals(window + 10 * min, GuideNav.rowTime(window + 10 * min, window, span))
        assertEquals(window + span - 1, GuideNav.rowTime(window + 9 * half, window, span))
    }

    @Test fun `left and right keep the times while enough of the programme is on screen`() {
        val window = t0 + 2 * half
        val film = airing(t0, window + 20 * min) // began before the left edge, 20 min showing
        assertEquals(window, GuideNav.windowStart(film, window, span, now = t0, floorNow = t0,
            dataEnd = t0 + 48 * half, holdTime = true, minShown = half / 2))
        val sliver = airing(window + span - 5 * min, window + span + half) // 5 min at the right
        assert(GuideNav.windowStart(sliver, window, span, now = t0, floorNow = t0,
            dataEnd = t0 + 48 * half, holdTime = true, minShown = half / 2) > window)
    }

    @Test fun `the focus time is the moment in the programme closest to now`() {
        val window = t0
        val now = t0 + 25 * min
        // On now: now, wherever it began.
        assertEquals(now, GuideNav.focusTime(t0 - 2 * half, t0 + 3 * half, now, window, span))
        // Later: its start; one that starts off the right edge keeps to the edge.
        assertEquals(t0 + 2 * half, GuideNav.focusTime(t0 + 2 * half, t0 + 3 * half, now, window, span))
        assertEquals(window + span - 1, GuideNav.focusTime(t0 + 9 * half, t0 + 10 * half, now, window, span))
        // Earlier: its end; one that ended off the left edge keeps to the edge.
        assertEquals(t0 + 20 * min - 1, GuideNav.focusTime(t0, t0 + 20 * min, now + half, window, span))
        assertEquals(window, GuideNav.focusTime(t0 - 2 * half, t0 - half, now, window, span))
    }
}
