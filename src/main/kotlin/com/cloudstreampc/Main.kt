package com.cloudstreampc

import com.cloudstreampc.net.Mdns
import com.cloudstreampc.net.Net
import com.cloudstreampc.server.Admin
import com.cloudstreampc.server.Jellyfin
import com.cloudstreampc.server.ServerInfo
import com.cloudstreampc.tray.Tray
import com.cloudstreampc.util.Utils
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("main")
private val latch = CountDownLatch(1)

private fun shutdown() {
    runCatching { Tray.remove() }
    Boot.stop()
    latch.countDown()
}

fun main() {
    Thread.setDefaultUncaughtExceptionHandler { t, e -> log.error("Uncaught exception in thread '${t.name}'", e) }
    val port = System.getenv("CSPC_PORT")?.toIntOrNull() ?: 8787
    val jfPort = System.getenv("CSPC_JF_PORT")?.toIntOrNull() ?: 8096
    println("=== ${Utils.APP_NAME} ${Utils.VERSION} ===")
    println("Data folder: ${Utils.dataDir.absolutePath}")

    // started a second time while REFA3Y is running: only show the control panel of the running one
    if (runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 400); true } }.getOrDefault(false)) {
        Tray.openPanel("http://127.0.0.1:$port"); Thread.sleep(1500); exitProcess(0)
    }
    val err = Boot.start(port, jfPort)
    if (err != null) {
        System.err.println("ERROR: $err")
        // REFA3Y is already running (the exe was started a second time): just show its control panel
        if (err.contains("already in use")) { Tray.openPanel("http://127.0.0.1:$port"); Thread.sleep(1500); exitProcess(0) }
        exitProcess(1)
    }
    val ip = ServerInfo.ip
    println("  Jellyfin apps (TV):  " + Jellyfin.lanAddresses().joinToString("   ") { "http://" + it.substringBefore('|') + ":" + Jellyfin.port })
    println()
    println("  CloudStreamPC is running!")
    println("  On this PC:        ${ServerInfo.localUrl}")
    println("  On your network:   ${ServerInfo.lanUrl}   <- open this on phones / TVs / tablets")
    println("  Or by PC name:     ${ServerInfo.hostUrl}   <- easier to remember (needs mDNS support on the device)")
    println()
    Tray.install(ServerInfo.localUrl, ServerInfo.lanUrl, ip) { shutdown(); exitProcess(0) }
    Admin.onQuit = { shutdown(); exitProcess(0) }
    if (System.getenv("CSPC_NO_PANEL") == null && com.cloudstreampc.db.Db.getSetting("panelOnStart") != "off") Tray.openPanel(ServerInfo.localUrl)

    Runtime.getRuntime().addShutdownHook(Thread { shutdown() })
    latch.await()
    exitProcess(0)
}
