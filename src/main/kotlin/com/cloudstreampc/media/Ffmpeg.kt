package com.cloudstreampc.media

import com.cloudstreampc.util.Utils
import org.slf4j.LoggerFactory
import java.io.File
import java.util.zip.ZipInputStream

/**
 * The video converter used by compatibility mode (see Transcoder.kt). Windows builds of ffmpeg ship inside the app
 * (resource /ffmpeg/ffmpeg-win64.zip) and are unpacked once into the data folder at startup - nothing is downloaded.
 * On other systems an ffmpeg that is already on PATH is used.
 */
object Ffmpeg {
    private val log = LoggerFactory.getLogger("ffmpeg")
    private val windows = System.getProperty("os.name").lowercase().contains("win")
    private val dir: File get() = File(Utils.dataDir, "ffmpeg").apply { mkdirs() }
    private const val RESOURCE = "/ffmpeg/ffmpeg-win64.zip"

    @Volatile var installing = false; private set
    @Volatile var error: String? = null; private set
    val progress: Int get() = if (available) 100 else 0

    private fun exe(tool: String) = if (windows) "$tool.exe" else tool

    fun find(tool: String): File? {
        val local = File(dir, exe(tool))
        if (local.isFile && local.length() > 0) return local
        System.getenv("PATH")?.split(File.pathSeparator)?.forEach { p ->
            val f = File(p.trim('"'), exe(tool)); if (f.isFile) return f
        }
        return null
    }
    val available: Boolean get() = find("ffmpeg") != null

    /** Unpacks the bundled ffmpeg (a couple of seconds, once). Safe to call repeatedly. */
    @Synchronized fun prepareAsync() {
        if (installing || available) return
        if (com.cloudstreampc.util.Platform.android) { error = "video conversion (ffmpeg) is not part of the Android app yet"; return }
        if (!windows) { error = "ffmpeg is not installed (install it with your package manager, e.g. sudo apt install ffmpeg)"; return }
        installing = true; error = null
        Thread({
            try {
                val res = Ffmpeg::class.java.getResourceAsStream(RESOURCE)
                    ?: throw IllegalStateException(if (windows) "the bundled ffmpeg is missing from this build" else "ffmpeg is not installed (install it with your package manager, e.g. sudo apt install ffmpeg)")
                res.use { raw ->
                    ZipInputStream(raw.buffered()).use { zin ->
                        while (true) {
                            val e = zin.nextEntry ?: break
                            if (!e.isDirectory && e.name.substringAfterLast('/').equals("ffmpeg.exe", true)) {
                                val part = File(dir, "ffmpeg.exe.part")
                                part.outputStream().use { zin.copyTo(it) }
                                val dest = File(dir, "ffmpeg.exe"); dest.delete()
                                if (!part.renameTo(dest)) throw IllegalStateException("could not write ${dest.path}")
                            }
                        }
                    }
                }
                if (!available) throw IllegalStateException("ffmpeg.exe was not found in the bundled archive")
                log.info("ffmpeg ready in ${dir.absolutePath}")
            } catch (t: Throwable) {
                error = Utils.friendly(t); log.warn("ffmpeg setup failed: $error")
            } finally { installing = false }
        }, "ffmpeg-setup").apply { isDaemon = true }.start()
    }

    fun installAsync() = prepareAsync()
}
