package com.lagradost.cloudstream3

import android.content.Context
import com.cloudstreampc.dex.DexPrefs

/** Stand-in for the Android app's Application class: the few members plugins read (context, key/value store). */
open class CloudStreamApp {
    companion object {
        var context: Context? = null

        fun setKey(path: String, value: Any?) {
            val e = DexPrefs.get("data_store").edit()
            if (value == null) e.remove(path) else e.putString(path, value.toString())
            e.apply()
        }

        fun getKeyString(path: String): String? = DexPrefs.get("data_store").getString(path, null)
    }
}
