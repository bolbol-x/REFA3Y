package com.cloudstreampc.server

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/** Serves a local file with HTTP Range support (needed for seeking in <video>). */
object FileServe {
    private val rangeRe = Regex("""bytes=(\d*)-(\d*)""")

    /**
     * [total] is the full length of the video; [available] how many bytes from the start are really on disk
     * (a download in progress). Returns false, without answering, when the requested range is not fully available yet.
     */
    suspend fun serve(call: ApplicationCall, file: File, contentType: ContentType, total: Long = file.length(), available: Long = total): Boolean {
        val rh = call.request.headers[HttpHeaders.Range]
        var start = 0L; var end = total - 1; var partial = false
        if (rh != null) {
            val m = rangeRe.matchEntire(rh.trim())
            if (m != null) {
                val a = m.groupValues[1]; val b = m.groupValues[2]
                partial = true
                if (a.isEmpty() && b.isNotEmpty()) start = maxOf(0L, total - b.toLong())
                else if (a.isNotEmpty()) { start = a.toLong(); if (b.isNotEmpty()) end = minOf(end, b.toLong()) }
                if (start > end || start >= total) {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$total")
                    call.respondText("", status = HttpStatusCode.RequestedRangeNotSatisfiable); return true
                }
            }
        }
        if (end >= available) return false
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        if (partial) call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$total")
        val length = end - start + 1
        call.respondBytesWriter(contentType, if (partial) HttpStatusCode.PartialContent else HttpStatusCode.OK, length) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                var left = length
                val buf = ByteArray(128 * 1024)
                while (left > 0) {
                    val n = withContext(Dispatchers.IO) { raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt()) }
                    if (n < 0) break
                    writeFully(buf, 0, n); left -= n
                }
            }
        }
        return true
    }

    fun typeOf(name: String): ContentType = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> ContentType.parse("video/mp4")
        "webm" -> ContentType.parse("video/webm")
        "mkv" -> ContentType.parse("video/x-matroska")
        "mov" -> ContentType.parse("video/quicktime")
        "avi" -> ContentType.parse("video/x-msvideo")
        "ts" -> ContentType.parse("video/mp2t")
        else -> ContentType.Application.OctetStream
    }
}
