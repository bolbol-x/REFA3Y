package com.lagradost.cloudstream3.plugins

import android.content.Context
import android.content.res.Resources

/**
 * The Android app's `Plugin` base class lives in the app module, which does not exist on a PC.
 * This is the same contract: most .cs3 plugins extend it and override load(context).
 */
abstract class Plugin : BasePlugin() {
    @Throws(Throwable::class)
    open fun load(context: Context) { load() }

    var resources: Resources? = null
    var openSettings: ((context: Context) -> Unit)? = null
}
