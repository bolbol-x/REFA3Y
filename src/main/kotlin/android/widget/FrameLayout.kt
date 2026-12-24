package android.widget

import android.content.Context
import android.view.ViewGroup

open class FrameLayout(ctx: Context? = null) : ViewGroup(ctx) {
    open class LayoutParams(width: Int = 0, height: Int = 0) : ViewGroup.LayoutParams(width, height) {
        @JvmField var gravity: Int = 0
    }
}
