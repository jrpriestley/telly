package house.homehub.telly

import android.content.res.Resources
import android.util.TypedValue

// telly's one set of sizes; res/values/dimens.xml holds the same for layouts.
// Spacing, corners and lines are in dp, text in sp.

object Space {
    const val HAIR = 2f
    const val XS = 4f
    const val S = 8f
    const val M = 12f
    const val L = 16f
    const val XL = 24f
    const val EDGE = 32f
}

object Type {
    const val CAPTION = 12f
    const val SMALL = 14f
    const val BODY = 17f
    const val TITLE = 20f
    const val LARGE = 28f
}

object Corner {
    const val SMALL = 4f
    const val LARGE = 8f
}

object Stroke {
    const val HAIR = 1f
    const val LINE = 2f
    const val RING = 3f
}

/** Pixels in one sp. */
fun spUnit(res: Resources): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, res.displayMetrics)
