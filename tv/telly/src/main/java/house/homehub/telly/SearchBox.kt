package house.homehub.telly

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.EditText

/** The search box. Back leaves it: Fire TV's keyboard would otherwise keep Back for itself. */
class SearchBox(context: Context, attrs: AttributeSet?) : EditText(context, attrs) {
    var onBack: (() -> Unit)? = null

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK) return super.onKeyPreIme(keyCode, event)
        if (event.action == KeyEvent.ACTION_UP) onBack?.invoke()
        return true
    }
}
