package com.cloudstreampc.media

/**
 * The PC build drives Edge/Chrome to read streams out of embed pages (VidLink, VidSrc...). There is no such browser on a
 * phone, so those "embed servers" are not available in the Android app yet (planned: a hidden WebView).
 */
object BrowserSniffer {
    class Hit(val url: String, val kind: String, val headers: Map<String, String>, val score: Double, val seconds: Double = 0.0)
    class Result(val media: List<Hit>, val note: String = "")
    class Opts(val minSeconds: Double = 1200.0, val timeoutMs: Long = 50_000, val wrapperUrl: String)

    fun browserPath(): String? = null
    val available: Boolean get() = false
    fun shutdown() {}
    fun sniff(pageUrl: String, opts: Opts): Result = throw IllegalStateException("Embed servers are not in the Android app yet - use the other sources")
}
