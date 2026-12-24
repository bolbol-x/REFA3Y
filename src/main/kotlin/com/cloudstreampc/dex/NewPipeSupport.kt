package com.cloudstreampc.dex

import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * YouTube-style plugins (YoutubeProvider, parts of Invidious...) use NewPipeExtractor, which needs the host app to provide a
 * Downloader. The Android app does that in MainActivity; on a PC (and in the Android server) we provide one here.
 */
object NewPipeSupport {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true).connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()

    private val restricted = setOf("connection", "content-length", "expect", "host", "upgrade")

    private val downloader = object : Downloader() {
        override fun execute(request: Request): Response {
            val b = okhttp3.Request.Builder().url(request.url())
            var hasUa = false
            request.headers()?.forEach { (k, vs) ->
                if (k.lowercase() in restricted) return@forEach
                if (k.equals("user-agent", true)) hasUa = true
                vs.forEach { v -> b.addHeader(k, v) }
            }
            if (!hasUa) b.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0")
            val body = request.dataToSend()
            val m = request.httpMethod().uppercase()
            val needsBody = m == "POST" || m == "PUT" || m == "PATCH"
            b.method(m, if (body != null) body.toRequestBody() else if (needsBody) ByteArray(0).toRequestBody() else null)
            client.newCall(b.build()).execute().use { r ->
                if (r.code == 429) throw ReCaptchaException("reCaptcha Challenge requested", request.url())
                var bytes = r.body.bytes()
                when ((r.header("content-encoding") ?: "").lowercase()) {
                    "gzip" -> bytes = GZIPInputStream(ByteArrayInputStream(bytes)).readBytes()
                    "deflate" -> bytes = InflaterInputStream(ByteArrayInputStream(bytes)).readBytes()
                }
                return Response(r.code, "", r.headers.toMultimap(), String(bytes, Charsets.UTF_8), r.request.url.toString())
            }
        }
    }

    @Synchronized
    fun ensureInit() {
        if (runCatching { NewPipe.getDownloader() }.getOrNull() == null) NewPipe.init(downloader)
    }

    /** Direct YouTube streams via NewPipe (used when a YouTube plugin hands the work to an extractor that yields nothing). */
    fun youtubeLinks(url: String): List<Triple<String, Int, Boolean>> {
        ensureInit()
        val info = org.schabi.newpipe.extractor.stream.StreamInfo.getInfo(url)
        val out = ArrayList<Triple<String, Int, Boolean>>()
        info.videoStreams.sortedByDescending { it.height }.forEach { v -> if (!v.isVideoOnly && v.content.startsWith("http")) out += Triple(v.content, v.height, false) }
        if (!info.hlsUrl.isNullOrBlank()) out += Triple(info.hlsUrl, 0, true)
        return out
    }
}
