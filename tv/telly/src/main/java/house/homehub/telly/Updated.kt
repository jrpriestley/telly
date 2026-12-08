package house.homehub.telly

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After an update the system has closed telly: open it again, so the TV carries on. */
class Updated : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        context.startActivity(Intent(context, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
