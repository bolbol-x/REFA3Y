package com.lagradost.cloudstream3

import android.app.Activity
import org.slf4j.LoggerFactory

/** There is never a foreground Activity on a PC, so plugins that check for one skip their UI code. */
object CommonActivity {
    var activity: Activity? = null

    /** Toasts go to the CloudStreamPC log. */
    fun showToast(message: String?, duration: Int? = null) {
        LoggerFactory.getLogger("plugin").info("toast: {}", message)
    }
}
