package my.torrstream.app.browser

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebView.setWebContentsDebuggingEnabled
import androidx.annotation.RequiresApi
import androidx.webkit.WebResourceErrorCompat
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import my.torrstream.app.App
import my.torrstream.app.BuildConfig
import my.torrstream.app.MainActivity
import my.torrstream.app.R
import my.torrstream.app.helpers.Helpers.isTelegramInstalled
import my.torrstream.app.helpers.Helpers.debugLog
import org.json.JSONObject
import java.util.Locale
import my.torrstream.app.helpers.getNetworkErrorString
import my.torrstream.app.helpers.isAttachedToWindowCompat

// https://developer.android.com/develop/ui/views/layout/webapps/webview#kotlin
class SysView(override val mainActivity: MainActivity, override val viewResId: Int) : Browser {
    private var browser: WebView? = null
    override var isDestroyed = false

    companion object {
        const val LOG_TAG = "WEB CONSOLE"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun initialize() {
        browser = mainActivity.findViewById(viewResId)
        browser?.apply {
            isFocusable = true
            isFocusableInTouchMode = true
            keepScreenOn = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            // No Scrollbars at ALL
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isScrollContainer = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
            }
        }
        setFocus()

        val settings = browser?.settings
        @Suppress("DEPRECATION")
        settings?.apply {
            javaScriptEnabled = true
            builtInZoomControls = false
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            setRenderPriority(WebSettings.RenderPriority.HIGH)
            setNeedInitialFocus(false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings?.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            settings?.mediaPlaybackRequiresUserGesture = false
        }

        browser?.webViewClient = object : WebViewClientCompat() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                // Запасной путь только для самого Lampa, если document-start недоступен.
                if (isLampaOrigin(url)) {
                    seasonalThemesScript()?.let { view.evaluateJavascript(it, null) }
                }
                mainActivity.onBrowserPageFinished(view, url)
            }

            // https://developer.android.com/reference/android/webkit/WebViewClient#shouldOverrideUrlLoading(android.webkit.WebView,%20java.lang.String)
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                debugLog("shouldOverrideUrlLoading(view, url) view $view url $url")
                url?.let {
                    if (it.startsWith("tg://")) {
                        // Handle Telegram link
                        if (isTelegramInstalled(mainActivity)) {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            mainActivity.startActivity(intent)
                        } else {
                            // App.toast("Telegram app is not installed. Get in on Google Play.")
                            redirectToTelegramPlayStore()
                        }
                        return true // Indicate that the URL has been handled
                    }
                }
                return false // Load the URL in the WebView for other links
                // this will fail for non-http(s) links like lampa:// intent:// etc
                //return super.shouldOverrideUrlLoading(view, url)
            }

            // https://developer.android.com/reference/android/webkit/WebViewClient#shouldOverrideUrlLoading(android.webkit.WebView,%20android.webkit.WebResourceRequest)
            @RequiresApi(Build.VERSION_CODES.LOLLIPOP)
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                debugLog("shouldOverrideUrlLoading(view, request) view $view request $request")
                if (request.url.scheme.equals("tg", true)) {
                    if (isTelegramInstalled(mainActivity)) {
                        val intent = Intent(Intent.ACTION_VIEW, request.url)
                        mainActivity.startActivity(intent)
                    } else {
                        // App.toast("Telegram app is not installed. Get in on Google Play.")
                        redirectToTelegramPlayStore()
                    }
                    return true // Indicate that the URL has been handled
                }
                return false // Load the URL in the WebView for other links
                // this will fail for non-http(s) links like lampa:// intent:// etc
                //return super.shouldOverrideUrlLoading(view, request)
            }


            private fun redirectToTelegramPlayStore() {
                // Open the Telegram app page on the Play Store
                val playStoreIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=org.telegram.messenger")
                )
                try {
                    mainActivity.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("market://details?id=org.telegram.messenger")
                        )
                    )
                } catch (_: ActivityNotFoundException) {
                    mainActivity.startActivity(playStoreIntent)
                }
            }

            @RequiresApi(Build.VERSION_CODES.LOLLIPOP)
            override fun onReceivedError( // Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceErrorCompat
            ) {
                if (WebViewFeature.isFeatureSupported(
                        WebViewFeature.WEB_RESOURCE_ERROR_GET_CODE
                    ) &&
                    WebViewFeature.isFeatureSupported(
                        WebViewFeature.WEB_RESOURCE_ERROR_GET_DESCRIPTION
                    )
                ) {
                    debugLog("ERROR ${error.errorCode} ${error.description} on load ${request.url}")
                    if (request.url.toString().trimEnd('/')
                            .equals(MainActivity.LAMPA_URL, true)
                    ) {
                        view.loadUrl("about:blank")
                        // net::ERR_NAME_NOT_RESOLVED [-2]
                        // net::ERR_TIMED_OUT [-8]
                        // ...
                        val reason =
                            view.context.getNetworkErrorString(error.description.toString())
                        val msg = "${
                            view.context.getString(R.string.download_failed_message)
                        } ${MainActivity.LAMPA_URL} – $reason"
                        // net::ERR_INTERNET_DISCONNECTED [-2]
                        val noInternetErr = "net::ERR_INTERNET_DISCONNECTED"
                        if (error.description == noInternetErr) {
                            val html =
                                createErrorHtmlPage(view.context.getNetworkErrorString(noInternetErr))
                            view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                            view.invalidate()
                        } else
                            mainActivity.showUrlInputDialog(msg)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError( // Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                debugLog("ERROR $errorCode $description on load $failingUrl")
                if (failingUrl.toString().trimEnd('/').equals(MainActivity.LAMPA_URL, true)) {
                    view?.loadUrl("about:blank")
                    val reason = App.context.getNetworkErrorString(description.toString())
                    val msg =
                        "${App.context.getString(R.string.download_failed_message)} ${MainActivity.LAMPA_URL} – $reason"
                    val noInternetErr = "net::ERR_INTERNET_DISCONNECTED"
                    if (description == noInternetErr) {
                        view?.apply {
                            val html =
                                createErrorHtmlPage(this.context.getNetworkErrorString(noInternetErr))
                            loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                            invalidate()
                        }
                    } else
                        mainActivity.showUrlInputDialog(msg)
                }
            }

            // Модули интерфейса с cash94.github.io — с диска (FrontendCache), картинки TMDB — из
            // дискового кэша (ImageCache), трейлеры RuTube — с устройства (TrailerDirect),
            // остальное как обычно
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest
            ): WebResourceResponse? =
                FrontendCache.intercept(request)
                    ?: ImageCache.intercept(request)
                    ?: TrailerDirect.intercept(request)
                    ?: super.shouldInterceptRequest(view, request)

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                debugLog("Ignore SSL error: $error")
                handler?.proceed() // Ignore SSL certificate errors
            }
        }

        if (BuildConfig.DEBUG)
            browser?.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    when (consoleMessage.messageLevel()) {
                        ConsoleMessage.MessageLevel.LOG -> Log.v(LOG_TAG, consoleMessage.message())
                        ConsoleMessage.MessageLevel.WARNING -> Log.w(LOG_TAG, consoleMessage.message())
                        ConsoleMessage.MessageLevel.ERROR -> Log.e(LOG_TAG, consoleMessage.message())
                        ConsoleMessage.MessageLevel.DEBUG -> Log.d(LOG_TAG, consoleMessage.message())
                        else -> Log.i(LOG_TAG,  consoleMessage.message())
                    }
                    return true
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    if (message != null) {
                        App.toast(message)
                    }
                    return false
                }
            }
        

        browser?.let { installSeasonalThemes(it) }
        mainActivity.onBrowserInitCompleted()
    }

    /** До скриптов Lampa: иначе season-* успевает встать на первый кадр. */
    private fun installSeasonalThemes(webView: WebView) {
        val origin = seasonalOriginRule() ?: return
        val script = seasonalThemesScript() ?: return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, script, setOf(origin))
        }
    }

    /** Не внедряем UI-хуки в посторонние сайты, открытые внутри WebView. */
    private fun isLampaOrigin(url: String): Boolean {
        val page = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val configured = runCatching { Uri.parse(MainActivity.LAMPA_URL) }.getOrNull() ?: return false
        val pageScheme = page.scheme?.lowercase(Locale.ROOT) ?: return false
        val configuredScheme = configured.scheme?.lowercase(Locale.ROOT) ?: return false
        val pageHost = page.host?.lowercase(Locale.ROOT) ?: return false
        val configuredHost = configured.host?.lowercase(Locale.ROOT) ?: return false
        return pageScheme == configuredScheme &&
            pageHost == configuredHost &&
            effectivePort(page) == effectivePort(configured)
    }

    private fun seasonalOriginRule(): String? {
        val uri = runCatching { Uri.parse(MainActivity.LAMPA_URL) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val port = effectivePort(uri)
        val defaultPort = if (scheme == "https") 443 else 80
        return "$scheme://$host" + if (port == defaultPort) "" else ":$port"
    }

    private fun effectivePort(uri: Uri): Int {
        if (uri.port != -1) return uri.port
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
    }

    private var seasonalScriptSource: String? = null

    private fun seasonalThemesScript(): String? {
        return try {
            val source = seasonalScriptSource
                ?: mainActivity.assets.open("seasonal-themes.js").bufferedReader().use { it.readText() }
                    .also { seasonalScriptSource = it }
            val labels = JSONObject()
                .put("title", mainActivity.getString(R.string.seasonal_themes_title))
                .put("description", mainActivity.getString(R.string.seasonal_themes_description))
                .put("enable", mainActivity.getString(R.string.seasonal_themes_enable))
            buildString {
                append("window.__torrstreamSeasonalThemeStrings = $labels;")
                append('\n')
                append(source)
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, "seasonal-themes.js", e)
            null
        }
    }

    override fun setUserAgentString(ua: String?) {
        browser?.settings?.userAgentString = ua
    }

    override fun getUserAgentString(): String? {
        return browser?.settings?.userAgentString
    }

    @SuppressLint("AddJavascriptInterface", "JavascriptInterface")
    override fun addJavascriptInterface(jsObject: Any, name: String) {
        browser?.addJavascriptInterface(jsObject, name)
    }

    override fun loadUrl(url: String) {
        browser?.loadUrl(url)
    }

    override fun pauseTimers() {
        if (!isDestroyed)
            browser?.pauseTimers()
    }

    override fun resumeTimers() {
        browser?.resumeTimers()
    }

    @RequiresApi(Build.VERSION_CODES.KITKAT)
    override fun evaluateJavascript(script: String, resultCallback: (String) -> Unit) {
        browser?.evaluateJavascript(script, resultCallback)
    }

    override fun clearCache(includeDiskFiles: Boolean) {
        browser?.clearCache(includeDiskFiles)
    }

    override fun destroy() {
        browser?.let {
            // Remove from parent if attached
            if (it.isAttachedToWindowCompat())
                (it.parent as? ViewGroup)?.removeView(it)
        }
        browser?.stopLoading()
        browser?.destroy()
        isDestroyed = true
    }

    override fun setBackgroundColor(color: Int) {
        browser?.setBackgroundColor(color)
    }

    override fun canGoBack(): Boolean {
        return browser?.canGoBack() == true
    }

    override fun goBack() {
        browser?.goBack()
    }

    override fun setFocus() {
        browser?.requestFocus(View.FOCUS_DOWN)
    }

    override fun getView(): View? {
        return browser
    }

    private fun createErrorHtmlPage(
        errorMessage: String,
        iconColor: String = "#D72828",
        textColor: String = "#E6E6E6"
    ): String {
        return """
        <html>
            <body style="margin:0;padding:0;overflow:hidden;">
                <div style="display:table;width:100%;height:100vh;overflow:hidden;">
                    <div align="center" style="display:table-cell;vertical-align:middle;">
                        <svg width="120" height="120" 
                             style="overflow:visible;enable-background:new 0 0 120 120" 
                             viewBox="0 0 32 32" 
                             xmlns="http://www.w3.org/2000/svg">
                            <g>
                                <circle cx="16" cy="16" r="16" style="fill:$iconColor;"/>
                                <path d="M14.5,25h3v-3h-3V25z M14.5,6v13h3V6H14.5z" 
                                      style="fill:$textColor;"/>
                            </g>
                        </svg>
                        <br/><br/>
                        <p style="color:$textColor;">$errorMessage</p>
                    </div>
                </div>
            </body>
        </html>
        """.trimIndent()
    }
}