package android.util

/** android.util.Base64 re-implemented on java.util.Base64 (same flags, lenient decoding like Android). */
object Base64 {
    const val DEFAULT = 0
    const val NO_PADDING = 1
    const val NO_WRAP = 2
    const val CRLF = 4
    const val URL_SAFE = 8

    @JvmStatic fun decode(str: String, flags: Int): ByteArray = decode(str.toByteArray(Charsets.ISO_8859_1), flags)

    @JvmStatic fun decode(input: ByteArray, flags: Int): ByteArray = decode(input, 0, input.size, flags)

    @JvmStatic fun decode(input: ByteArray, offset: Int, len: Int, flags: Int): ByteArray {
        var s = String(input, offset, len, Charsets.ISO_8859_1)
        s = if (flags and URL_SAFE != 0) s.replace('-', '+').replace('_', '/') else s
        s = s.filter { it.isLetterOrDigit() || it == '+' || it == '/' }   // padding/whitespace are optional
        return java.util.Base64.getDecoder().decode(s)
    }

    @JvmStatic fun encode(input: ByteArray, flags: Int): ByteArray = encodeToString(input, flags).toByteArray(Charsets.ISO_8859_1)

    @JvmStatic fun encodeToString(input: ByteArray, flags: Int): String = encodeToString(input, 0, input.size, flags)

    @JvmStatic fun encodeToString(input: ByteArray, offset: Int, len: Int, flags: Int): String {
        val part = input.copyOfRange(offset, offset + len)
        var enc = if (flags and URL_SAFE != 0) java.util.Base64.getUrlEncoder() else java.util.Base64.getEncoder()
        if (flags and NO_PADDING != 0) enc = enc.withoutPadding()
        val out = enc.encodeToString(part)
        return if (flags and NO_WRAP != 0) out else out.chunked(76).joinToString(if (flags and CRLF != 0) "\r\n" else "\n").let { if (it.isNotEmpty()) it + (if (flags and CRLF != 0) "\r\n" else "\n") else it }
    }
}
