package house.homehub.telly

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Start with the TV: the Fire TV starts and wakes to its home screen, so telly brings
 * itself to the front after the TV starts up and as the screen comes on. Watching for that needs a running service; a foreground one,
 * since a background service is stopped soon after telly leaves the screen.
 */
object Wake {
    private const val KEY = "open_on_wake"

    @Volatile var inFront = false // telly on screen: nothing to bring forward

    fun on(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        follow(context)
    }

    /** The watching service running or not, as the setting says. */
    fun follow(context: Context) {
        val intent = Intent(context, WakeService::class.java)
        if (!on(context)) context.stopService(intent)
        else if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
        else context.startService(intent)
    }
}

class WakeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val open = Runnable {
        if (Wake.on(this) && !Wake.inFront) {
            startActivity(Intent(this, PlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            main.removeCallbacks(open)
            main.postDelayed(open, AFTER_HOME_MS) // the home screen comes up first
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTE_ID, note())
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        unregisterReceiver(screenOn)
        main.removeCallbacks(open)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun note(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Start with the TV", NotificationManager.IMPORTANCE_MIN))
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder.setSmallIcon(R.mipmap.ic_telly).setContentTitle("telly starts with the TV").build()
    }

    private companion object {
        const val CHANNEL = "wake"
        const val NOTE_ID = 1
        const val AFTER_HOME_MS = 1_500L
    }
}

/** After the TV starts up: telly on screen, and the watching service again. */
class Booted : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Wake.follow(context)
        if (Wake.on(context)) {
            context.startActivity(Intent(context, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
