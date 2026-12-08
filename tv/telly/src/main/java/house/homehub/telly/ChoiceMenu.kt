package house.homehub.telly

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** A small menu over the screen: a heading and a column of choices. ▲ ▼ keep to its
 *  choices, OK takes one, Back closes it (see [key]). */
class ChoiceMenu(private val context: Context, host: ViewGroup) {
    private val dp = context.resources.displayMetrics.density
    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        val pad = (Space.L * dp).toInt()
        setPadding(pad, pad, pad, (Space.S * dp).toInt())
        background = GradientDrawable().apply {
            setColor(Themes.color(context, R.attr.tellyGround))
            setStroke((Stroke.LINE * dp).toInt(), Themes.color(context, R.attr.tellyCellNow))
            cornerRadius = Corner.SMALL * dp
        }
        elevation = 12 * dp
    }
    private var regular: Typeface? = null
    private var bold: Typeface? = null
    private var returnTo: View? = null
    private var backPressed = false

    init {
        host.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    val isOpen get() = column.visibility == View.VISIBLE

    fun useFonts(r: Typeface, b: Typeface) {
        regular = r
        bold = b
    }

    /** Opens with [choices] (label, what it does); the one at [focus] has the highlight. */
    fun show(heading: String, choices: List<Pair<String, () -> Unit>>, focus: Int = 0) {
        returnTo = column.rootView.findFocus()
        column.removeAllViews()
        column.addView(TextView(context).apply {
            text = heading
            textSize = Type.BODY
            setTextColor(Themes.color(context, R.attr.tellyText))
            typeface = bold ?: typeface
            setPadding(0, 0, 0, (Space.M * dp).toInt())
        })
        for ((label, act) in choices) column.addView(choice(label) { close(); act() })
        backPressed = false
        column.visibility = View.VISIBLE
        column.getChildAt(1 + focus.coerceIn(0, choices.size - 1))?.requestFocus()
    }

    fun close() {
        if (!isOpen) return
        column.visibility = View.GONE
        returnTo?.requestFocus()
        returnTo = null
    }

    /** A key while open: true when the menu took it; null for Android to click the choice. */
    fun key(event: KeyEvent): Boolean? {
        val down = event.action == KeyEvent.ACTION_DOWN
        val step = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return null
            KeyEvent.KEYCODE_BACK -> {
                // Closed on release, so the release doesn't reach what's underneath.
                if (down && event.repeatCount == 0) backPressed = true
                if (!down && backPressed) close()
                return true
            }
            else -> return true
        }
        if (!down) return true
        val to = column.indexOfChild(column.findFocus() ?: return true) + step
        if (to in 1 until column.childCount) column.getChildAt(to).requestFocus()
        return true
    }

    private fun choice(label: String, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = Type.SMALL
        setTextColor(context.resources.getColorStateList(R.color.action_text, context.theme))
        setBackgroundResource(R.drawable.action)
        isFocusable = true
        gravity = Gravity.CENTER
        typeface = regular ?: typeface
        layoutParams = LinearLayout.LayoutParams((260 * dp).toInt(), (36 * dp).toInt()).apply {
            bottomMargin = (Space.M * dp).toInt()
        }
        setOnClickListener { onClick() }
    }
}
