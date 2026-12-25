@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.cloudstreampc.util

import kotlinx.serialization.json.*
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

object Utils {
    const val APP_NAME = "CloudStreamPC"
    const val VERSION = "1.3.1"

    /** One shared Json config: lenient in, compact out, nulls omitted. */
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
        coerceInputValues = true
    }

    /** %APPDATA%\CloudStreamPC on Windows (override with CSPC_DATA), ~/.cloudstreampc elsewhere. */
    val dataDir: File by lazy {
        val override = System.getenv("CSPC_DATA")
        val dir = when {
            Platform.dataDirOverride != null -> Platform.dataDirOverride!!
            !override.isNullOrBlank() -> File(override)
            System.getProperty("os.name").lowercase().contains("win") ->
                File(System.getenv("APPDATA") ?: (System.getProperty("user.home") + "\\AppData\\Roaming"), APP_NAME)
            else -> File(System.getProperty("user.home"), ".cloudstreampc")
        }
        dir.mkdirs(); dir
    }

    fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** JSON-quote a string so it can be embedded safely into JavaScript source. */
    fun jsQuote(s: String): String = JsonPrimitive(s).toString()
        .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    /** Percent-encode characters that are illegal in an HTTP request line (spaces, [ ], non-ASCII ...) while keeping existing %XX escapes. */
    fun safeUrl(u: String): String {
        val sb = StringBuilder()
        val hashAt = u.indexOf('#').let { if (it < 0) u.length else it }
        val head = u.substring(0, hashAt)
        var i = 0
        while (i < head.length) {
            val cp = head.codePointAt(i); i += Character.charCount(cp)
            val ok = cp in 0x21..0x7e && cp.toChar() !in "[]\\^`{}|\"<>"
            if (ok) sb.append(cp.toChar()) else for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b.toInt() and 0xff))
        }
        return sb.toString()
    }

    fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")   // the Charset overload needs Android 13+

    /** Reads at most [max] bytes (InputStream.readNBytes(int) does not exist before Android 13). */
    fun readUpTo(ins: java.io.InputStream, max: Int): ByteArray {
        val bo = java.io.ByteArrayOutputStream(); val buf = ByteArray(16 * 1024); var left = max
        while (left > 0) { val n = ins.read(buf, 0, minOf(buf.size, left)); if (n < 0) break; bo.write(buf, 0, n); left -= n }
        return bo.toByteArray()
    }

    fun b64Enc(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
    fun b64Dec(s: String): String {
        val clean = s.trim().replace('+', '-').replace('/', '_').trimEnd('=')
        return String(Base64.getUrlDecoder().decode(clean), Charsets.UTF_8)
    }

    fun csv(s: String?): List<String> = s.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Short, human-readable error message (no JS stack traces, no giant payloads). */
    fun friendly(t: Throwable): String {
        val raw = (t.message ?: t.javaClass.simpleName).trim()
        val first = raw.lines().firstOrNull { it.isNotBlank() }?.trim() ?: t.javaClass.simpleName
        return if (first.length > 300) first.take(300) + "…" else first
    }
}

// ---- tolerant JSON accessors used when normalising extension output ----
fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.takeIf { it.isNotBlank() }
fun JsonObject.firstStr(vararg keys: String): String? { for (k in keys) this[k].str()?.let { return it }; return null }
fun JsonObject.firstArr(vararg keys: String): JsonArray? { for (k in keys) (this[k] as? JsonArray)?.let { return it }; return null }
fun JsonElement?.intOrNull(): Int? = (this as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() ?: Regex("\\d{1,4}").find(it.content)?.value?.toIntOrNull() }
