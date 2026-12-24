package com.cloudstreampc.dex

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.cloudstreampc.util.Utils
import com.googlecode.d2j.dex.Dex2jar
import java.io.File
import java.net.URLClassLoader

/**
 * PC version: turns a plugin's DEX code into a JVM jar (dex2jar) and loads that. The Android app has its own DexLoader.kt
 * that hands the DEX straight to Android's DexClassLoader.
 */
object DexLoader {
    private val convertLock = Any()   // dex2jar is memory hungry: one conversion at a time

    fun open(cs3: ByteArray, key: String, parent: ClassLoader): ClassLoader {
        val dir = File(Utils.dataDir, "cache/dex").apply { mkdirs() }
        val jar = File(dir, "$key.jar")
        if (!jar.exists() || jar.length() < 100) {
            val tmpCs3 = File(dir, "$key.cs3.tmp"); tmpCs3.writeBytes(cs3)
            val tmpJar = File(dir, "$key.jar.tmp")
            try {
                synchronized(convertLock) { Dex2jar.from(tmpCs3).skipDebug(true).dontSanitizeNames(true).to(tmpJar.toPath()) }
                tmpJar.copyTo(jar, overwrite = true)
            } catch (t: Throwable) {
                throw IllegalStateException("DEX conversion failed: ${Utils.friendly(t)}")
            } finally { tmpCs3.delete(); tmpJar.delete() }
        }
        return URLClassLoader(arrayOf(jar.toURI().toURL()), parent)
    }

    /** A stand-in for the app's Activity/Context (plugins call getResources() etc. on it). */
    fun hostContext(): Context = AppCompatActivity()
}
