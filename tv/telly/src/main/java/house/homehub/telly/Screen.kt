package house.homehub.telly

import android.view.Window
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The screen's refresh rate: a film's own (24, 25, 30, or a multiple) while it plays, so
 * motion is even, and 60 Hz again when telly steps away, as curfew's Flow expects.
 * Nothing changes when the TV has no such mode at the size it's at.
 */
object Screen {
    /** Whether the mode changed: then the TV goes dark for a moment while it switches. */
    fun match(window: Window, fps: Float): Boolean {
        if (fps < 20f) return false
        return pick(window) { rate ->
            val times = (rate / fps).roundToInt()
            val off = abs(rate / fps - times)
            if (times >= 1 && off < 0.01f) off * 1000 + rate / 1000 else null // closest, then lowest
        }
    }

    fun sixty(window: Window) = pick(window) { rate -> if (abs(rate - 60f) < 1f) abs(rate - 60f) else null }

    /** The mode at the current size that [score] likes best (lowest); null scores are out. */
    private fun pick(window: Window, score: (Float) -> Float?): Boolean {
        @Suppress("DEPRECATION")
        val display = window.windowManager.defaultDisplay ?: return false
        val now = display.mode
        val best = display.supportedModes
            .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
            .mapNotNull { mode -> score(mode.refreshRate)?.let { mode to it } }
            .minByOrNull { it.second }?.first ?: return false
        if (best.modeId == now.modeId) return false
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        return true
    }
}
