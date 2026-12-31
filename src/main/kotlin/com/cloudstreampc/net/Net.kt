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
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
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
    @Volatile var active = false
        private set
    @Volatile var claimedName: String? = null
        private set
    @Volatile var note: String = ""
        private set
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var generation = 0

    private fun names(name: String) = listOf(name, "refa3y", "cloudstreampc").distinct()

    fun start(ip: String, port: Int, name: String) {
        val gen = ++generation
        Thread({
            synchronized(this) { closeNow() }
            try {
                val sock = MulticastSocket(null)
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(5353))
                sock.timeToLive = 255
                val group = InetAddress.getByName("224.0.0.251")
                var joined = 0
                runCatching {
                    for (ni in NetworkInterface.getNetworkInterfaces()) {
                        if (!ni.isUp || ni.isLoopback || !ni.supportsMulticast()) continue
                        runCatching { sock.joinGroup(InetSocketAddress(group, 5353), ni); joined++ }
                    }
                }
                if (joined == 0) runCatching { sock.joinGroup(group) }
                synchronized(this) {
                    if (gen != generation) { runCatching { sock.close() }; return@Thread }
                    socket = sock; active = true; claimedName = name; note = ""
                }
                log.info("mDNS responder: ${names(name).joinToString { "$it.local" }} -> $ip:$port (interfaces joined: $joined)")
                // announce a few times so devices learn the name immediately
                Thread({
                    repeat(3) { if (gen == generation) { announce(sock, ip, port, name); Thread.sleep(1000) } }
                    while (gen == generation) { Thread.sleep(60_000); if (gen == generation) announce(sock, ip, port, name) }
                }, "mdns-announce").apply { isDaemon = true }.start()
                val buf = ByteArray(4096)
                while (gen == generation && !sock.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (t: Throwable) { break }
                    runCatching { handle(sock, pkt, ip, port, name) }
                }
            } catch (t: Throwable) {
                if (gen == generation) { active = false; claimedName = null; note = "mDNS unavailable: ${t.message}" }
                log.warn("mDNS unavailable (${t.message}). No problem - just type the IP address: http://$ip:$port")
            }
        }, "mdns-responder").apply { isDaemon = true }.start()
    }

    private fun qname(name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (part in name.split('.')) { val b = part.toByteArray(Charsets.UTF_8); out.write(b.size); out.write(b) }
        out.write(0); return out.toByteArray()
    }
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    private data class Rec(val name: String, val type: Int, val rdata: ByteArray, val flush: Boolean = true)
    private fun records(ip: String, port: Int, name: String): List<Rec> {
        val ipBytes = InetAddress.getByName(ip).address
        val recs = mutableListOf<Rec>()
        for (n in names(name)) recs += Rec("$n.local", 1, ipBytes)
        for (svc in listOf("_http._tcp.local", "_refa3y._tcp.local")) {
            recs += Rec(svc, 12, qname("CloudStreamPC.$svc"), flush = false)
            recs += Rec("CloudStreamPC.$svc", 33, u16(0) + u16(0) + u16(port) + qname("$name.local"))
            val txt = "path=/".toByteArray(Charsets.UTF_8)
            recs += Rec("CloudStreamPC.$svc", 16, byteArrayOf(txt.size.toByte()) + txt)
        }
        return recs
    }
    private fun build(id: Int, answers: List<Rec>, extra: List<Rec> = emptyList()): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(u16(id)); out.write(u16(0x8400)); out.write(u16(0))
        out.write(u16(answers.size)); out.write(u16(0)); out.write(u16(extra.size))
        for (r in answers + extra) {
            out.write(qname(r.name)); out.write(u16(r.type))
            out.write(u16(if (r.flush) 0x8001 else 1)); out.write(u32(120))
            out.write(u16(r.rdata.size)); out.write(r.rdata)
        }
        return out.toByteArray()
    }
    private fun announce(sock: MulticastSocket, ip: String, port: Int, name: String) {
        runCatching {
            val data = build(0, records(ip, port, name))
            sock.send(DatagramPacket(data, data.size, InetAddress.getByName("224.0.0.251"), 5353))
        }
    }
    private fun readName(data: ByteArray, start: Int): Pair<String, Int> {
        val parts = mutableListOf<String>(); var off = start; var next = -1; var hops = 0
        while (off < data.size && hops++ < 20) {
            val len = data[off].toInt() and 0xff
            if (len == 0) { off++; break }
            if (len and 0xc0 == 0xc0) {
                if (next < 0) next = off + 2
                off = ((len and 0x3f) shl 8) or (data[off + 1].toInt() and 0xff); continue
            }
            parts += String(data, off + 1, len, Charsets.UTF_8); off += 1 + len
        }
        return parts.joinToString(".") to if (next >= 0) next else off
    }
    private fun handle(sock: MulticastSocket, pkt: DatagramPacket, ip: String, port: Int, name: String) {
        val data = pkt.data; if (pkt.length < 12) return
        val flags = ((data[2].toInt() and 0xff) shl 8) or (data[3].toInt() and 0xff)
        if (flags and 0x8000 != 0) return // response, not a query
        val qd = ((data[4].toInt() and 0xff) shl 8) or (data[5].toInt() and 0xff)
        var off = 12; val wanted = mutableListOf<Pair<String, Int>>(); var unicast = pkt.port != 5353
        repeat(qd) {
            val (q, next) = readName(data, off); off = next
            if (off + 4 > pkt.length) return
            val type = ((data[off].toInt() and 0xff) shl 8) or (data[off + 1].toInt() and 0xff)
            val qclass = ((data[off + 2].toInt() and 0xff) shl 8) or (data[off + 3].toInt() and 0xff)
            if (qclass and 0x8000 != 0) unicast = true
            wanted += q.lowercase().removeSuffix(".") to type; off += 4
        }
        val all = records(ip, port, name)
        val answers = all.filter { r -> wanted.any { (q, t) -> r.name == q && (t == 255 || t == r.type) } }
        if (answers.isEmpty()) return
        val extra = if (answers.any { it.type == 12 || it.type == 33 }) all.filter { it.type == 1 } else emptyList()
        val id = if (unicast) ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff) else 0
        val resp = build(id, answers, extra)
        val dest = if (unicast) pkt.address else InetAddress.getByName("224.0.0.251")
        val dport = if (unicast) pkt.port else 5353
        sock.send(DatagramPacket(resp, resp.size, dest, dport))
    }

    private fun closeNow() {
        val s = socket ?: return
        socket = null; active = false; claimedName = null
        runCatching { s.close() }
    }

    fun stop() {
        generation++
        synchronized(this) { closeNow() }
    }
}
