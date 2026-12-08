package house.homehub.telly

import android.app.Activity
import android.content.Context
import android.util.TypedValue

/**
 * telly's colour themes (res/values/themes.xml). Each TV keeps its own choice, in the
 * app's preferences on the TV, so it lasts through restarts and updates.
 */
object Themes {
    data class Theme(val name: String, val style: Int)

    val all = listOf(
        Theme("Ember", R.style.Telly_Ember),
        Theme("Ocean", R.style.Telly_Ocean),
        Theme("Forest", R.style.Telly_Forest),
        Theme("Rose", R.style.Telly_Rose),
        Theme("Midnight", R.style.Telly_Midnight),
        Theme("Mono", R.style.Telly_Mono),
        Theme("Crimson", R.style.Telly_Crimson),
        Theme("Gold", R.style.Telly_Gold),
        Theme("Teal", R.style.Telly_Teal),
        Theme("Slate", R.style.Telly_Slate),
        Theme("Coral", R.style.Telly_Coral),
        Theme("Cinema", R.style.Telly_Cinema),
    )

    private const val PREFS = "settings"
    private const val KEY = "theme"

    fun current(context: Context): Theme {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        return all.firstOrNull { it.name == name } ?: all.first()
    }

    fun choose(context: Context, theme: Theme) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, theme.name).apply()
    }

    /** Before setContentView: the views are made in the TV's theme. */
    fun apply(activity: Activity) = activity.setTheme(current(activity).style)

    /** One of the theme's colours (R.attr.tellyAccent, …). */
    fun color(context: Context, attr: Int): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(attr, value, true)
        return value.data
    }

    /** A theme's accent, for its swatch in Settings, without switching to it. */
    fun accentOf(context: Context, theme: Theme): Int {
        val a = context.obtainStyledAttributes(theme.style, intArrayOf(R.attr.tellyAccent))
        try {
            return a.getColor(0, 0)
        } finally {
            a.recycle()
        }
    }
}
