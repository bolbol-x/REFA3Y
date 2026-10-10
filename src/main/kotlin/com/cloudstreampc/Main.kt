package com.cloudstreampc

import com.cloudstreampc.db.Db
import com.cloudstreampc.db.ExtEntry
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.net.Mdns
import com.cloudstreampc.net.Net
import com.cloudstreampc.repo.RepositoryManager
import com.cloudstreampc.server.ServerInfo
import com.cloudstreampc.server.module
import com.cloudstreampc.tray.Tray
import com.cloudstreampc.util.Utils
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import org.slf4j.LoggerFactory
import java.net.BindException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("main")
private val stopping = AtomicBoolean(false)
private val latch = CountDownLatch(1)
private var server: NettyApplicationEngine? = null

private fun shutdown() {
    if (!stopping.compareAndSet(false, true)) return
    log.info("Shutting down CloudStreamPC...")
    runCatching { Tray.remove() }
    runCatching { Mdns.stop() }
    runCatching { ExtensionManager.shutdown() }
    runCatching { server?.stop(300, 1500) }
    runCatching { Net.close() }
    latch.countDown()
}

fun main() {
    val port = System.getenv("CSPC_PORT")?.toIntOrNull() ?: 8787
    println("=== ${Utils.APP_NAME} ${Utils.VERSION} ===")
    println("Data folder: ${Utils.dataDir.absolutePath}")

    // 1) DB, seed repos, seed built-in demo
    Db.init()
    RepositoryManager.seedIfEmpty()
    Db.seedBuiltin(
        ExtEntry(
            "demo", "Demo (built-in)", "builtin:demo.provider.js", "en", "Movie,TvSeries", "Movie,TvSeries", null,
            "Open-license sample videos. Use it to check that everything works.", "1.0"
        )
    )

    // 2) Server
    val ip = Net.localIPv4()
    ServerInfo.ip = ip; ServerInfo.port = port
    val srv = embeddedServer(Netty, port = port, host = "0.0.0.0") { module() }
    try {
        srv.start(wait = false)
    } catch (t: Throwable) {
        val inUse = t is BindException || t.cause is BindException || (t.message ?: "").contains("in use", true)
        System.err.println(if (inUse) "ERROR: port $port is already in use. Close the other CloudStreamPC or set CSPC_PORT=8788 and retry."
        else "ERROR: could not start the server: ${t.message}")
        exitProcess(1)
    }
    server = srv
    println()
    println("  CloudStreamPC is running!")
    println("  On this PC:        ${ServerInfo.localUrl}")
    println("  On your network:   ${ServerInfo.lanUrl}   <- open this on phones / TVs / tablets")
    println()

    // 3) mDNS (best-effort) + tray
    Mdns.start(ip, port)
    Tray.install(ServerInfo.localUrl, ServerInfo.lanUrl, ip) { shutdown(); exitProcess(0) }

    // 4) background refresh of all repos (non-blocking)
    Thread({
        Thread.sleep(1000)
        runCatching {
            kotlinx.coroutines.runBlocking {
                val r = RepositoryManager.refreshAll()
                log.info("Repo refresh done: ${r.count { it.ok }}/${r.size} repositories OK")
            }
        }.onFailure { log.warn("Background refresh failed: ${it.message}") }
    }, "repo-refresh").apply { isDaemon = true }.start()

    Runtime.getRuntime().addShutdownHook(Thread { shutdown() })
    // 5) stay alive
    latch.await()
    exitProcess(0)
}
