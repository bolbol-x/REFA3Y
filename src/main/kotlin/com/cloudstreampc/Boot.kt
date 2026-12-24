package com.cloudstreampc

import com.cloudstreampc.db.Db
import com.cloudstreampc.db.ExtEntry
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.net.Mdns
import com.cloudstreampc.net.Net
import com.cloudstreampc.repo.RepositoryManager
import com.cloudstreampc.server.Jellyfin
import com.cloudstreampc.server.ServerInfo
import com.cloudstreampc.server.module
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import org.slf4j.LoggerFactory
import java.net.BindException
import java.util.concurrent.atomic.AtomicBoolean

/** Starts / stops everything the server needs. Shared by the Windows build (Main.kt) and the Android app (foreground service). */
object Boot {
    private val log = LoggerFactory.getLogger("boot")
    private val stopping = AtomicBoolean(false)
    private var server: NettyApplicationEngine? = null
    private var jfServer: NettyApplicationEngine? = null
    @Volatile var running = false; private set
    @Volatile var startError: String? = null; private set

    /** Returns null when the server is up, otherwise a message the user can read. */
    @Synchronized fun start(port: Int, jfPortWanted: Int): String? {
        if (running) return null
        stopping.set(false); startError = null
        // 1) DB, seed repos, seed built-in demo
        Db.init()
        com.cloudstreampc.media.Transcoder.cleanup()
        com.cloudstreampc.media.Ffmpeg.prepareAsync()   // unpack the bundled video converter in the background
        RepositoryManager.seedIfEmpty()
        runCatching { RepositoryManager.purgeArabic() }.onFailure { log.warn("Arabic purge: ${it.message}") }
        Db.seedBuiltin(
            ExtEntry(
                "archive", "Internet Archive (public domain)", "builtin:archive.provider.js", "en", "Movie,TvSeries,Cartoon,Anime", "Movie,TvSeries,Anime",
                null, "Public-domain films, classic TV and cartoons from archive.org. Real content, no setup.", "1.0"
            )
        )
        Db.seedBuiltin(
            ExtEntry(
                "demo", "Demo (built-in)", "builtin:demo.provider.js", "en", "Movie,TvSeries", "Movie,TvSeries", null,
                "Open-license sample videos. Use it to check that everything works.", "1.0"
            )
        )

        // 2) Server
        val ip = Net.localIPv4()
        ServerInfo.ip = ip; ServerInfo.port = port
        // Bind IPv4+IPv6 ("::" is dual-stack): pcname.local and "localhost" can resolve to IPv6 addresses.
        // Falls back to plain IPv4 (0.0.0.0) if IPv6 isn't available.
        var srv: NettyApplicationEngine? = null
        var lastErr: Throwable? = null
        for (bindHost in listOf("::", "0.0.0.0")) {
            val candidate = embeddedServer(Netty, port = port, host = bindHost, configure = {
                // /api/links?data=... carries every server link of a title and easily exceeds Netty's default 4 KB request line
                maxInitialLineLength = 256 * 1024; maxHeaderSize = 64 * 1024
            }) { module() }
            try { candidate.start(wait = false); srv = candidate; break }
            catch (t: Throwable) {
                lastErr = t; runCatching { candidate.stop(0, 0) }
                val inUse = t is BindException || t.cause is BindException || (t.message ?: "").contains("in use", true)
                if (inUse) break
            }
        }
        if (srv == null) {
            val t = lastErr
            val inUse = t is BindException || t?.cause is BindException || (t?.message ?: "").contains("in use", true)
            startError = if (inUse) "port $port is already in use. Close the other CloudStreamPC or set CSPC_PORT=8788 and retry." else "could not start the server: ${t?.message}"
            log.error(startError, t)
            return startError
        }
        server = srv
        // Jellyfin look-alike: Jellyfin apps (LG TV...) expect port 8096 (they also work on the main port when typed in by hand)
        val jfPort = jfPortWanted
        Jellyfin.port = port
        if (jfPort != port) runCatching {
            val j = embeddedServer(Netty, port = jfPort, host = "0.0.0.0", configure = { maxInitialLineLength = 256 * 1024; maxHeaderSize = 64 * 1024 }) { module() }
            j.start(wait = false); jfServer = j; Jellyfin.port = jfPort
        }.onFailure { Jellyfin.listenError = "Port $jfPort could not be opened (${it.message}). Another program (a real Jellyfin?) may be using it. Set CSPC_JF_PORT=8097 and restart, or connect the TV to port $port."; log.warn(Jellyfin.listenError) }
        Jellyfin.startDiscovery()
        Jellyfin.prepareWeb()
        com.cloudstreampc.server.JfCollections.warmUp()
        running = true

        // 3) mDNS (best-effort)
        Mdns.start(ip, port, ServerInfo.hostName)

        // 4) background refresh of all repos (non-blocking)
        Thread({
            Thread.sleep(1000)
            runCatching {
                kotlinx.coroutines.runBlocking {
                    val r = RepositoryManager.refreshAll()
                    log.info("Repo refresh done: ${r.count { it.ok }}/${r.size} repositories OK")
                    runCatching { RepositoryManager.enableDefaultSources() }.onFailure { log.warn("default sources: ${it.message}") }
                    // load every switched-on extension now (download + conversion take 10-40 s): the first Play after a start is not "cold"
                    if (com.cloudstreampc.server.Admin.flag("warmUp", true)) com.cloudstreampc.media.BrowserSniffer.prewarm()
                    if (com.cloudstreampc.server.Admin.flag("warmUp", true)) runCatching { Db.enabledJsExtensions().forEach { com.cloudstreampc.ext.ExtensionManager.warmUp(it.id) } }
                }
            }.onFailure { log.warn("Background refresh failed: ${it.message}") }
        }, "repo-refresh").apply { isDaemon = true }.start()
        return null
    }

    /** Re-announce after the network changed (Android: Wi-Fi reconnect gave a new IP address). */
    fun networkChanged() {
        if (!running) return
        val ip = Net.localIPv4()
        if (ip == ServerInfo.ip) return
        log.info("network changed: ${ServerInfo.ip} -> $ip")
        ServerInfo.ip = ip
        runCatching { Mdns.stop() }
        runCatching { Mdns.start(ip, ServerInfo.port, ServerInfo.hostName) }
    }

    @Synchronized fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        log.info("Shutting down CloudStreamPC...")
        running = false
        runCatching { Mdns.stop() }
        runCatching { com.cloudstreampc.media.BrowserSniffer.shutdown() }
        runCatching { ExtensionManager.shutdown() }
        runCatching { jfServer?.stop(100, 500) }
        runCatching { server?.stop(300, 1500) }
        runCatching { Net.close() }
    }
}
