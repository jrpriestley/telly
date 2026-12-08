package house.homehub.telly

import android.content.Context

/** Whether this TV shows live channels (on unless set). Pluto TV is switched on at homehub. */
object Sources {
    private const val LIVE = "show_live"

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun live(context: Context) = prefs(context).getBoolean(LIVE, true)

    fun setLive(context: Context, on: Boolean) = prefs(context).edit().putBoolean(LIVE, on).apply()

    /** The channel kinds to leave out of the lineup. */
    fun hidden(context: Context): Set<String> =
        setOfNotNull("live".takeUnless { live(context) })
}
