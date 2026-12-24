package android.content

import android.content.res.Resources
import com.cloudstreampc.dex.DexPrefs

/**
 * Stand-in for android.content.Context so plugins whose entry point is `load(context)` can start on a PC.
 * Only the non-UI parts exist: SharedPreferences (kept in memory), package name, resources placeholder.
 */
open class Context {
    open fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = DexPrefs.get(name ?: "default")
    open fun getResources(): Resources = Resources()
    open fun getPackageName(): String = "com.lagradost.cloudstream3"
    open fun getApplicationContext(): Context = this

    companion object {
        const val MODE_PRIVATE = 0
    }
}
