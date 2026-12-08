package house.homehub.telly

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.provider.Settings
import android.view.WindowManager

/**
 * Sleep: at the chosen time telly stops and the TV goes to sleep. With
 * WRITE_SECURE_SETTINGS (granted once over adb) the Fire TV's idle sleep is cut to a few
 * seconds and put back as soon as the screen is off; without it, the TV sleeps by its
 * own idle timer.
 */
class SleepTimer(
    private val activity: Activity,
    private val main: Handler,
    private val stop: () -> Unit,
) {
    /** When it fires (wall clock, ms); 0: not set. */
    var at = 0L
        private set

    private val prefs = activity.getSharedPreferences("sleep", Context.MODE_PRIVATE)
    private val fire = Runnable { sleepNow() }

    val warning get() = at != 0L && at - System.currentTimeMillis() <= WARN_MS

    fun label() = if (at == 0L) "Sleep" else "Sleep ${clock(at)}"

    fun set(atMs: Long) {
        at = atMs
        resume()
    }

    fun cancel() {
        at = 0
        main.removeCallbacks(fire)
    }

    /** After the activity's handler was cleared (onStop): the timer again. */
    fun resume() {
        main.removeCallbacks(fire)
        if (at == 0L) return
        main.postDelayed(fire, (at - System.currentTimeMillis()).coerceAtLeast(0))
    }

    /** The TV's own sleep setting back, if telly changed it. */
    fun restore() {
        val saved = prefs.getInt(SAVED, -1)
        if (saved < 0) return
        runCatching { Settings.Secure.putInt(activity.contentResolver, SLEEP_TIMEOUT, saved) }
        prefs.edit().remove(SAVED).apply()
    }

    private fun sleepNow() {
        at = 0
        stop()
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (activity.checkSelfPermission(WRITE_SECURE) != PackageManager.PERMISSION_GRANTED) return
        val resolver = activity.contentResolver
        if (prefs.getInt(SAVED, -1) < 0) {
            prefs.edit().putInt(SAVED, Settings.Secure.getInt(resolver, SLEEP_TIMEOUT, DEFAULT_SLEEP_MS)).apply()
        }
        activity.applicationContext.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                context.unregisterReceiver(this)
                restore()
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF))
        runCatching { Settings.Secure.putInt(resolver, SLEEP_TIMEOUT, SOON_MS) }
    }

    companion object {
        const val WARN_MS = 60_000L
        private const val WRITE_SECURE = "android.permission.WRITE_SECURE_SETTINGS"
        private const val SLEEP_TIMEOUT = "sleep_timeout"
        private const val SAVED = "saved_sleep_timeout"
        private const val SOON_MS = 5_000
        private const val DEFAULT_SLEEP_MS = 480_000
    }
}
