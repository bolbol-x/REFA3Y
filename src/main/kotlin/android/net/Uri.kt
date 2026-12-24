package android.net

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** Small android.net.Uri: parse + the read accessors plugins use. */
class Uri private constructor(private val raw: String) {
    private val uri: URI? = runCatching { URI(raw.replace(" ", "%20").replace("|", "%7C").replace("[", "%5B").replace("]", "%5D")) }.getOrNull()

    override fun toString() = raw
    override fun equals(other: Any?) = other is Uri && other.raw == raw
    override fun hashCode() = raw.hashCode()

    fun getScheme(): String? = uri?.scheme
    fun getHost(): String? = uri?.host ?: uri?.authority?.substringAfter('@')?.substringBefore(':')
    fun getAuthority(): String? = uri?.rawAuthority
    fun getPort(): Int = uri?.port ?: -1
    fun getPath(): String? = uri?.path
    fun getEncodedPath(): String? = uri?.rawPath
    fun getQuery(): String? = uri?.query
    fun getEncodedQuery(): String? = uri?.rawQuery
    fun getFragment(): String? = uri?.fragment
    fun getPathSegments(): List<String> = (getPath() ?: "").split('/').filter { it.isNotEmpty() }
    fun getLastPathSegment(): String? = getPathSegments().lastOrNull()
    fun isAbsolute(): Boolean = getScheme() != null

    fun getQueryParameter(key: String): String? {
        val q = uri?.rawQuery ?: return null
        for (pair in q.split('&')) {
            val k = pair.substringBefore('=')
            if (decode(k) == key) return if (pair.contains('=')) decode(pair.substringAfter('=')) else ""
        }
        return null
    }

    fun getQueryParameterNames(): Set<String> = (uri?.rawQuery ?: "").split('&').filter { it.isNotEmpty() }.map { decode(it.substringBefore('=')) }.toSet()

    companion object {
        @JvmStatic fun parse(uriString: String): Uri = Uri(uriString)
        @JvmStatic fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        @JvmStatic fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    }
}
