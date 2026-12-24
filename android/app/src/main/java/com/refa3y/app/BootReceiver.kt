package com.refa3y.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the server again after the phone restarts (or the app is updated) when "start when phone boots" is on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val on = context.getSharedPreferences("prefs", Context.MODE_PRIVATE).getBoolean("autostart", true)
        if (on && State.isWanted(context)) runCatching { ServerService.start(context) }
    }
}
