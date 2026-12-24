package android.webkit

import android.content.Context
import android.view.ViewGroup

/** A WebView that never loads anything: plugins that need one (Cloudflare pages, hidden players) simply get no result and time out. */
open class WebView(ctx: Context? = null) : ViewGroup(ctx) {
    private val s = WebSettings()
    private var wvc: WebViewClient? = null
    open fun getSettings(): WebSettings = s
    open fun setWebViewClient(c: WebViewClient?) { wvc = c }
    open fun setWebChromeClient(c: WebChromeClient?) {}
    open fun loadUrl(url: String?) {}
    open fun loadUrl(url: String?, headers: Map<String, String>?) {}
    open fun loadData(d: String?, mime: String?, enc: String?) {}
    open fun loadDataWithBaseURL(base: String?, d: String?, mime: String?, enc: String?, hist: String?) {}
    open fun evaluateJavascript(js: String?, cb: ValueCallback<String>?) { cb?.onReceiveValue("null") }
    open fun addJavascriptInterface(o: Any?, name: String?) {}
    open fun removeJavascriptInterface(name: String?) {}
    open fun stopLoading() {}
    open fun destroy() {}
    open fun onPause() {}
    open fun onResume() {}
    open fun clearCache(b: Boolean) {}
    open fun clearHistory() {}
    open fun getUrl(): String? = null
    open fun getTitle(): String? = null
    open fun setLayerType(t: Int, p: Any?) {}
    open fun setInitialScale(i: Int) {}
    open fun goBack() {}
    open fun canGoBack(): Boolean = false
    open fun reload() {}
}
open class WebSettings {
    private var ua: String? = null
    open fun setJavaScriptEnabled(b: Boolean) {}
    open fun setDomStorageEnabled(b: Boolean) {}
    open fun setUserAgentString(s: String?) { ua = s }
    open fun getUserAgentString(): String? = ua
    open fun setMediaPlaybackRequiresUserGesture(b: Boolean) {}
    open fun setBlockNetworkImage(b: Boolean) {}
    open fun setLoadsImagesAutomatically(b: Boolean) {}
    open fun setMixedContentMode(m: Int) {}
    open fun setCacheMode(m: Int) {}
    open fun setLoadWithOverviewMode(b: Boolean) {}
    open fun setUseWideViewPort(b: Boolean) {}
    open fun setJavaScriptCanOpenWindowsAutomatically(b: Boolean) {}
    open fun setAllowFileAccess(b: Boolean) {}
    open fun setDatabaseEnabled(b: Boolean) {}
    open fun setSupportMultipleWindows(b: Boolean) {}
    open fun setAllowContentAccess(b: Boolean) {}
    open fun setBuiltInZoomControls(b: Boolean) {}
    open fun setDisplayZoomControls(b: Boolean) {}
    open fun setSupportZoom(b: Boolean) {}
    companion object { const val MIXED_CONTENT_ALWAYS_ALLOW = 0; const val LOAD_NO_CACHE = 2; const val LOAD_DEFAULT = -1 }
}
open class WebViewClient {
    open fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean = false
    open fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean = false
    open fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? = null
    open fun shouldInterceptRequest(v: WebView?, url: String?): WebResourceResponse? = null
    open fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {}
    open fun onPageFinished(v: WebView?, url: String?) {}
    open fun onReceivedSslError(v: WebView?, h: SslErrorHandler?, e: android.net.http.SslError?) {}
    open fun onLoadResource(v: WebView?, url: String?) {}
}
open class WebChromeClient {
    open fun onConsoleMessage(m: ConsoleMessage?): Boolean = false
    open fun onProgressChanged(v: WebView?, p: Int) {}
}
class ConsoleMessage
open class SslErrorHandler { open fun proceed() {}; open fun cancel() {} }
interface WebResourceRequest { fun getUrl(): android.net.Uri?; fun getRequestHeaders(): Map<String, String>?; fun getMethod(): String? }
open class WebResourceResponse(private val mime: String? = null, private val enc: String? = null, private val data: java.io.InputStream? = null) {
    open fun getMimeType(): String? = mime
    open fun getEncoding(): String? = enc
    open fun getData(): java.io.InputStream? = data
}
