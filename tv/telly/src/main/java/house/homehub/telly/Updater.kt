package house.homehub.telly

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Handler
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * Updates from homehub (tv/publish.sh puts the app there): at each start a newer app is
 * downloaded in the background, then offered; one OK on the Fire TV's prompt installs it.
 */
class Updater(
    private val activity: Activity,
    private val telly: Telly,
    private val background: ExecutorService,
    private val main: Handler,
    private val offer: (name: String, install: () -> Unit) -> Unit,
) {
    private var offered = 0

    fun check() {
        background.execute {
            val about = runCatching { JSONObject(String(telly.bytes("/app/version.json"))) }.getOrNull()
                ?: return@execute
            val code = about.optInt("code")
            if (code <= BuildConfig.VERSION_CODE || code == offered) return@execute
            val apk = File(activity.cacheDir, "telly-$code.apk")
            activity.cacheDir.listFiles { f -> f.name.startsWith("telly-") && f != apk }?.forEach { it.delete() }
            if (!apk.exists()) {
                val part = File(activity.cacheDir, "telly-$code.part")
                runCatching { part.writeBytes(telly.bytes("/app/telly.apk")) }.getOrNull() ?: return@execute
                part.renameTo(apk)
            }
            main.post {
                offered = code
                offer(about.optString("name", "$code")) { install(apk) }
            }
        }
    }

    private fun install(apk: File) {
        background.execute {
            val installer = activity.packageManager.packageInstaller
            val session = installer.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            installer.openSession(session).use { s ->
                apk.inputStream().use { input ->
                    s.openWrite("telly", 0, apk.length()).use { out ->
                        input.copyTo(out)
                        s.fsync(out)
                    }
                }
                val done = PendingIntent.getBroadcast(activity, 0, Intent(INSTALLED).setPackage(activity.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                main.post { listen() }
                s.commit(done.intentSender)
            }
        }
    }

    /** The installer asks first: its prompt is shown when it says so. */
    private fun listen() {
        activity.applicationContext.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    @Suppress("DEPRECATION")
                    (intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let {
                        activity.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                } else {
                    context.unregisterReceiver(this)
                }
            }
        }, IntentFilter(INSTALLED))
    }

    private companion object {
        const val INSTALLED = "house.homehub.telly.INSTALLED"
    }
}
