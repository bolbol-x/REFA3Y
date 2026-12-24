package com.lagradost.cloudstream3.syncproviders.providers

/**
 * The Android app's OpenSubtitles client lives in the app module. Plugins only read its request headers
 * (to fetch subtitles). Subtitles are not shown by CloudStreamPC, so plain headers are enough.
 */
open class OpenSubtitlesApi {
    companion object {
        val headers: Map<String, String> = mapOf("Content-Type" to "application/json")
    }
}
