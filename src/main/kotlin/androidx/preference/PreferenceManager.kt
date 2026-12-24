package androidx.preference

import android.content.Context
import android.content.SharedPreferences
import com.cloudstreampc.dex.DexPrefs

/** Only the "default SharedPreferences" entry point; settings screens themselves cannot be shown on a PC. */
class PreferenceManager private constructor() {
    companion object {
        @JvmStatic fun getDefaultSharedPreferences(context: Context): SharedPreferences = DexPrefs.get("default")
    }
}
