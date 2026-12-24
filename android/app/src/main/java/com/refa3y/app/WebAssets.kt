package com.refa3y.app

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream

/** Unpacks the REFA3Y web UI (assets/web.zip) into the app folder; redone after every app update. */
object WebAssets {
    fun unpack(c: Context): File {
        val dir = File(c.filesDir, "web-ui")
        val stamp = File(dir, ".stamp")
        val now = c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime.toString()
        if (stamp.isFile && stamp.readText() == now && File(dir, "index.html").isFile) return dir
        dir.deleteRecursively(); dir.mkdirs()
        val root = dir.canonicalPath + File.separator
        c.assets.open("web.zip").use { raw ->
            ZipInputStream(raw.buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val out = File(dir, e.name)
                    if (!out.canonicalPath.startsWith(root)) continue   // never write outside the folder
                    if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) } }
                }
            }
        }
        stamp.writeText(now)
        return dir
    }
}
