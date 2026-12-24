package android.app

import android.content.Context

/** Placeholder Activity: type checks and the few non-UI calls work; anything that needs a screen is simply not there. */
open class Activity : Context() {
    open fun isFinishing(): Boolean = false
    open fun isDestroyed(): Boolean = false
    open fun runOnUiThread(action: Runnable) { action.run() }
    open var requestedOrientation: Int = -1
    open fun finish() {}
}
