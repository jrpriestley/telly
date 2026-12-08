package house.homehub.telly

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * The house's settings, pushed to a TV by adb so every TV matches without the remote:
 * `am broadcast -n house.homehub.tv.telly/house.homehub.telly.SettingsFromAdb --es theme Ember
 * --es layout ROW --es wake on --es between CALM --es background LANDSCAPE --es photo ""`.
 * Any of them may be left out. Only the shell can send it (DUMP, in the manifest).
 */
class SettingsFromAdb : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        apply(context, intent.extras)
    }

    companion object {
        fun apply(context: Context, extras: Bundle?) {
            extras ?: return
            extras.getString("theme")?.let { n ->
                Themes.all.firstOrNull { it.name.equals(n, ignoreCase = true) }?.let { Themes.choose(context, it) }
            }
            extras.getString("layout")?.let { n ->
                ShelfView.Layout.values().firstOrNull { it.name.equals(n, ignoreCase = true) }?.let {
                    context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                        .putString(LibraryPanel.LAYOUT, it.name).apply()
                }
            }
            extras.getString("wake")?.let { Wake.set(context, it.equals("on", ignoreCase = true)) }
            extras.getString("live")?.let { Sources.setLive(context, it.equals("on", ignoreCase = true)) }
            extras.getString("between")?.let { n ->
                Between.Style.values().firstOrNull { it.name.equals(n, ignoreCase = true) }?.let { Between.set(context, it) }
            }
            extras.getString("background")?.let { n ->
                Backdrop.Style.values().firstOrNull { it.name.equals(n, ignoreCase = true) }?.let {
                    Backdrop.setStyle(context, it)
                }
            }
            extras.getString("photo")?.let { Backdrop.choosePhoto(context, it) }
        }
    }
}
