package house.homehub.telly

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val CLOCK = SimpleDateFormat("HH:mm", Locale.CANADA)
private val DAY = SimpleDateFormat("EEE ", Locale.CANADA)

/** "21:30". */
fun clock(ms: Long): String = CLOCK.format(Date(ms))

/** "Sat " for another day than today; "" for today. */
fun day(ms: Long): String {
    val today = DAY.format(Date())
    val then = DAY.format(Date(ms))
    return if (then == today) "" else then
}

/** "45 min", "1 h 5 min". */
fun span(ms: Long): String {
    val minutes = (ms / 60_000.0).roundToInt()
    return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${minutes % 60} min"
}
