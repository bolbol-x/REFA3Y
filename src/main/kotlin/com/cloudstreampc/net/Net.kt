package com.cloudstreampc.net

import io.ktor.client.*
import io.ktor.client.call.body
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.content.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

data class HttpResult(val code: Int, val headers: Map<String, String>, val body: String, val url: String)

object Net {
    private val log = LoggerFactory.getLogger("net")

    /** Normal client: every request has a hard timeout. */
    val client = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = true
        install(HttpTimeout) { connectTimeoutMillis = 10_000; requestTimeoutMillis = 30_000; socketTimeoutMillis = 30_000 }
        engine { maxConnectionsCount = 200; endpoint { connectTimeout = 10_000; keepAliveTime = 5_000 } }
    }

    private val noRedirectClient by lazy { client.config { followRedirects = false } }

    /** Streaming client: no total-time limit (videos are long), but stalled sockets still time out. */
    val streamClient = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = true
        install(HttpTimeout) { connectTimeoutMillis = 15_000; requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS; socketTimeoutMillis = 60_000 }
        engine { maxConnectionsCount = 200; endpoint { connectTimeout = 15_000; keepAliveTime = 5_000 } }
    }

    /** Sites that moved: when the old domain no longer exists, the same site is tried under its other domains (remembered after the first success). */
    private val MIRRORS = mapOf("ak.sv" to listOf("akwam.ss", "akwam.com.co", "akwam.net"), "www.ak.sv" to listOf("akwam.ss", "akwam.com.co", "akwam.net"))
    private val aliasOf = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun mirrorsFor(host: String): List<String>? = MIRRORS[host.lowercase()]
    fun aliasFor(host: String): String? = aliasOf[host.lowercase()]
    fun rememberAlias(host: String, to: String) { aliasOf[host.lowercase()] = to; org.slf4j.LoggerFactory.getLogger("net").info("$host is gone, using $to instead") }
    fun isDnsFailure(t: Throwable): Boolean { var c: Throwable? = t; while (c != null) { if (c is java.net.UnknownHostException || c is java.nio.channels.UnresolvedAddressException) return true; c = c.cause }; return false }

    fun httpSync(
        url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null,
        timeoutMs: Long = 30_000, followRedirects: Boolean = true
    ): HttpResult {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()
        fun swapped(to: String) = httpOnce(url.replaceFirst("//$host", "//$to"), method, headers.mapValues { it.value.replace(host!!, to) }, body, timeoutMs, followRedirects)
        val known = host?.let { aliasOf[it] }
        if (host != null && known != null) return swapped(known)
        try { return httpOnce(url, method, headers, body, timeoutMs, followRedirects) }
        catch (t: Throwable) {
            val mirrors = host?.let { MIRRORS[it] }
            if (mirrors == null || !isDnsFailure(t)) throw t
            for (m in mirrors) { try { val r = swapped(m); aliasOf[host] = m; org.slf4j.LoggerFactory.getLogger("net").info("$host is gone, using $m instead"); return r } catch (_: Throwable) { } }
            throw t
        }
    }

    /** Blocking HTTP used by the JS bridge (runs on an engine thread, never on a server thread). */
    private fun httpOnce(
        url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null,
        timeoutMs: Long = 30_000, followRedirects: Boolean = true
    ): HttpResult = runBlocking {
        val resp = (if (followRedirects) client else noRedirectClient).request(url) {
            this.method = HttpMethod.parse(method.uppercase())
            timeout { requestTimeoutMillis = timeoutMs; socketTimeoutMillis = timeoutMs }
            headers.forEach { (k, v) -> if (!k.equals("content-type", true) && !k.equals("content-length", true)) header(k, v) }
            if (headers.keys.none { it.equals("user-agent", true) }) header(HttpHeaders.UserAgent, BROWSER_UA)
            if (body != null) {
                val ct = headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value
                setBody(TextContent(body, runCatching { ContentType.parse(ct ?: "text/plain; charset=utf-8") }.getOrDefault(ContentType.Text.Plain)))
            }
        }
        val bytes = resp.body<ByteArray>()
        if (bytes.size > 25_000_000) error("response too large (${bytes.size / 1_000_000} MB)")
        val cs = resp.contentType()?.charset() ?: Charsets.UTF_8
        val hs = LinkedHashMap<String, String>()
        resp.headers.forEach { k, vs -> hs[k.lowercase()] = vs.joinToString(", ") }
        HttpResult(resp.status.value, hs, String(bytes, cs), resp.request.url.toString())
    }

    /** GET raw bytes (plugin files), throws unless 2xx. */
    fun getBytes(url: String, timeoutMs: Long = 60_000, headers: Map<String, String> = emptyMap()): ByteArray = runBlocking {
        val resp = client.get(url) {
            timeout { requestTimeoutMillis = timeoutMs; socketTimeoutMillis = timeoutMs }
            if (headers.keys.none { it.equals("user-agent", true) }) header(HttpHeaders.UserAgent, BROWSER_UA)
            headers.forEach { (k, v) -> header(k, v) }
        }
        if (resp.status.value !in 200..299) error("HTTP ${resp.status.value} for $url")
        resp.body<ByteArray>()
    }

    /** GET text, throws unless 2xx. */
    fun getText(url: String, timeoutMs: Long = 25_000): String {
        val r = httpSync(url, timeoutMs = timeoutMs)
        if (r.code !in 200..299) error("HTTP ${r.code} for $url")
        return r.body
    }

    /** Best local IPv4 for LAN access (prefers 192.168.x.x, avoids virtual adapters). */
    fun localIPv4(): String {
        data class Cand(val ip: String, val score: Int)
        val cands = mutableListOf<Cand>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                val label = (ni.displayName + " " + ni.name).lowercase()
                val virtual = listOf("virtual", "vmware", "vbox", "docker", "hyper-v", "vethernet", "wsl", "tap", "tun", "loopback", "bluetooth")
                    .any { label.contains(it) }
                for (addr in ni.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    var score = 0
                    val ip = addr.hostAddress
                    if (ip.startsWith("192.168.")) score += 100 else if (addr.isSiteLocalAddress) score += 50
                    if (virtual) score -= 80
                    if (label.contains("wi-fi") || label.contains("wlan") || label.contains("ethernet") || label.contains("eth")) score += 10
                    cands += Cand(ip, score)
                }
            }
        }
        return cands.maxByOrNull { it.score }?.ip ?: runCatching { InetAddress.getLocalHost().hostAddress }.getOrNull()
            ?.takeIf { !it.startsWith("127.") } ?: "127.0.0.1"
    }

    /** This PC's name, used for the pcname.local address (Windows answers mDNS for its own computer name). */
    fun hostName(): String {
        com.cloudstreampc.util.Platform.hostName?.let { return it }
        val n = System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() } ?: System.getenv("HOSTNAME")?.takeIf { it.isNotBlank() }
            ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() } ?: "cloudstreampc"
        return n.substringBefore('.').lowercase()
    }

    fun close() { runCatching { client.close() }; runCatching { streamClient.close() } }
}

/**
 * Best-effort mDNS. Claims "<name>.local" for this PC's LAN IP (so http://<name>.local:8787 works from other devices)
 * and advertises the _http._tcp service "CloudStreamPC". Failure is never fatal: typing the IP always works.
 */
object Mdns {
    private val log = LoggerFactory.getLogger("mdns")
    @Volatile private var jmdns: JmDNS? = null
    @Volatile var active = false
        private set
    /** The name actually claimed on the network (may differ from the requested one if another device already owns it). */
    @Volatile var claimedName: String? = null
        private set
    @Volatile var note: String = ""
        private set

    fun start(ip: String, port: Int, name: String) {
        Thread({
            synchronized(this) {
                closeNow()
                try {
                    val j = JmDNS.create(InetAddress.getByName(ip), name)
                    j.registerService(ServiceInfo.create("_http._tcp.local.", "CloudStreamPC", port, 0, 0, mapOf("path" to "/")))
                    jmdns = j; active = true
                    val got = j.hostName.removeSuffix(".").removeSuffix(".local").lowercase()
                    claimedName = got
                    note = if (got != name.lowercase()) "\"$name.local\" is already used by another device, so $got.local is used instead." else ""
                    log.info("mDNS: $got.local -> $ip, service \"CloudStreamPC\" (_http._tcp) on port $port" + (if (note.isNotEmpty()) " ($note)" else ""))
                } catch (t: Throwable) {
                    active = false; claimedName = null; note = "mDNS unavailable: ${t.message}"
                    log.warn("mDNS unavailable (${t.message}). No problem - just type the IP address: http://$ip:$port")
                }
            }
        }, "mdns-start").apply { isDaemon = true }.start()
    }

    private fun closeNow() {
        val j = jmdns ?: return
        jmdns = null; active = false; claimedName = null
        runCatching { j.unregisterAllServices() }
        runCatching { j.close() }
    }

    fun stop() {
        Thread { synchronized(this) { closeNow() } }.apply { isDaemon = true; start(); runCatching { join(2500) } }
    }
}
