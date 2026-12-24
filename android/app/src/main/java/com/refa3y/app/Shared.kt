package com.refa3y.app

import android.content.Context
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

const val HTTP_PORT = 8787
const val JELLYFIN_PORT = 8096

/** Small files in the app folder are the "mailbox" between the screen process and the server process. */
object State {
    private fun wanted(c: Context) = File(c.filesDir, "server.wanted")
    private fun statusFile(c: Context) = File(c.filesDir, "server.status")
    fun isWanted(c: Context) = wanted(c).exists()
    fun setWanted(c: Context, on: Boolean) { if (on) runCatching { wanted(c).writeText("1") } else wanted(c).delete() }
    fun setStatus(c: Context, state: String, error: String? = null) { runCatching { statusFile(c).writeText(state + "\n" + (error ?: "")) } }
    /** state is starting / running / error / stopped; second = error text */
    fun status(c: Context): Pair<String, String> {
        val l = runCatching { statusFile(c).readText().split("\n", limit = 2) }.getOrNull() ?: return "stopped" to ""
        return (l.getOrNull(0) ?: "stopped") to (l.getOrNull(1) ?: "")
    }
    fun logText(c: Context, maxChars: Int = 90_000): String {
        val dir = File(c.filesDir, "logs")
        val files = listOf(File(dir, "refa3y.2.log"), File(dir, "refa3y.1.log"), File(dir, "refa3y.log")).filter { it.isFile }
        val all = files.joinToString("\n") { runCatching { it.readText() }.getOrDefault("") }
        return if (all.length > maxChars) all.takeLast(maxChars) else all
    }
}

/** (interface name, IPv4) for every network this phone is on that other devices could reach: Wi-Fi first, then hotspot / ethernet. */
fun lanAddresses(): List<Pair<String, String>> {
    val out = ArrayList<Triple<Int, String, String>>()
    runCatching {
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            val n = ni.name.lowercase()
            if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("v4-")) continue
            for (a in ni.inetAddresses) {
                if (a !is Inet4Address || a.isLoopbackAddress || a.isLinkLocalAddress) continue
                val ip = a.hostAddress ?: continue
                val priv = ip.startsWith("192.168.") || ip.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\..*").matches(ip)
                if (!priv) continue
                val score = when { n.startsWith("wlan0") -> 0; n.startsWith("wlan") -> 1; n.startsWith("eth") -> 2; n.startsWith("ap") || n.startsWith("swlan") -> 3; else -> 4 }
                out += Triple(score, ni.name, ip)
            }
        }
    }
    return out.sortedBy { it.first }.map { label(it.second) to it.third }
}

private fun label(n: String): String {
    val l = n.lowercase()
    return when {
        l.startsWith("wlan0") -> "Wi-Fi"
        l.startsWith("ap") || l.startsWith("swlan") || l.startsWith("wlan") -> "Hotspot"
        l.startsWith("eth") -> "Ethernet"
        else -> n
    }
}
