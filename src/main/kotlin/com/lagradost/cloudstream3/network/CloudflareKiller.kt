package com.lagradost.cloudstream3.network

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response

/**
 * The Android app solves Cloudflare challenges with a hidden WebView. There is no WebView on a PC, so this version only
 * forwards the request unchanged: sites without a challenge work, sites behind "Checking your browser" will not.
 */
class CloudflareKiller : Interceptor {
    val savedCookies: MutableMap<String, Map<String, String>> = HashMap()

    fun getCookieHeaders(url: String): Headers = Headers.Builder().build()

    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
}
