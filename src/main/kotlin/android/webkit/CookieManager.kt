package android.webkit

/** No WebView on a PC: the cookie store is simply empty, so plugins that only peek at it carry on. */
open class CookieManager private constructor() {
    private val jar = java.util.concurrent.ConcurrentHashMap<String, String>()
    open fun getCookie(url: String?): String? = jar[url?.substringAfter("://")?.substringBefore('/') ?: ""]
    open fun setCookie(url: String?, value: String?) { if (url != null && value != null) jar[url.substringAfter("://").substringBefore('/')] = value }
    open fun setAcceptCookie(accept: Boolean) {}
    open fun setAcceptThirdPartyCookies(webView: Any?, accept: Boolean) {}
    open fun hasCookies(): Boolean = jar.isNotEmpty()
    open fun removeAllCookies(callback: ValueCallback<Boolean>?) { jar.clear(); callback?.onReceiveValue(true) }
    open fun removeSessionCookies(callback: ValueCallback<Boolean>?) { callback?.onReceiveValue(true) }
    open fun flush() {}

    companion object {
        private val instance = CookieManager()
        @JvmStatic fun getInstance(): CookieManager = instance
    }
}
