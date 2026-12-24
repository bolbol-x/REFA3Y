package com.cloudstreampc.dex

import android.content.Context
import com.cloudstreampc.util.Platform
import com.cloudstreampc.util.Utils
import dalvik.system.DexClassLoader
import java.io.File

/**
 * Android version: the plugin's DEX code is loaded directly by Android's own DexClassLoader (no conversion needed).
 * Android 14+ refuses writable code files, so the copy is made read-only before it is loaded.
 */
object DexLoader {
    fun open(cs3: ByteArray, key: String, parent: ClassLoader): ClassLoader {
        val dir = File(Utils.dataDir, "cache/dex").apply { mkdirs() }
        val f = File(dir, "$key.jar")
        if (!f.exists() || f.length() < 100) {
            val tmp = File(dir, "$key.jar.tmp"); tmp.delete(); tmp.writeBytes(cs3)
            f.delete()
            if (!tmp.renameTo(f)) throw IllegalStateException("could not write ${f.path}")
        }
        f.setReadOnly()
        return DexClassLoader(f.path, null, null, parent)
    }

    fun hostContext(): Context = Platform.appContext as Context
}
