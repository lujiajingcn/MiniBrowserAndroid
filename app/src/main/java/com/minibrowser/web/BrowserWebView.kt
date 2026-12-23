package com.minibrowser.web

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * 单个标签页的 WebView（对应 Electron 版的 <webview> 实例）。
 * 负责：安全配置、导航回调、链接拦截、视频探测注入、页面内查找、保存网页、按站点缩放。
 */
@SuppressLint("SetJavaScriptEnabled")
class BrowserWebView(context: android.content.Context, private val host: Host) :
    WebView(context) {

    interface Host {
        fun onOpenLinkNewTab(url: String)
        fun onVideosReported(json: String, webView: BrowserWebView)
        /** 页面选区变化（查词 / 文字收藏浮动条） */
        fun onSelectionReported(text: String, webView: BrowserWebView)
        /** 页面滚动位置（阅读进度） */
        fun onScrollReported(y: Float, scrollHeight: Float, viewportHeight: Float, webView: BrowserWebView)
        /** 点读取词 */
        fun onLookupWord(word: String, webView: BrowserWebView)
        /** 网络请求嗅探到的媒体资源（对应桌面端 video-sniff.js） */
        fun onSniffedMedia(url: String, kind: String, webView: BrowserWebView)
        fun onPageStarted(webView: BrowserWebView, url: String)
        fun onPageFinished(webView: BrowserWebView, url: String)
        fun onProgressChanged(webView: BrowserWebView, progress: Int)
        fun onReceivedTitle(webView: BrowserWebView, title: String?)
        fun onReceivedIcon(webView: BrowserWebView, bitmap: Bitmap?)
        fun onDownloadRequested(
            url: String, userAgent: String, contentDisposition: String, mimeType: String, contentLength: Long
        )
        fun onExternalScheme(url: String)
        /** 链接是否应在新标签打开（读取实时设置） */
        fun openLinksInNewTab(): Boolean
        /** 页面提交（导航完成、DOM 就绪）后由宿主套用按站点记忆的缩放 */
        fun applySiteZoom(webView: BrowserWebView, url: String)
        /** 地址栏输入非 URL 时使用的搜索前缀（读取实时设置） */
        fun searchBaseUrl(): String
        /** 主框架加载失败，宿主应隐藏进度条并给出提示 */
        fun onLoadError(webView: BrowserWebView, errorCode: Int, description: String?, url: String)
        /** 网页触发文件选择（input[type=file]）；返回 true 表示宿主已接管 */
        fun onShowFileChooser(
            callback: ValueCallback<Array<Uri>>?, params: WebChromeClient.FileChooserParams
        ): Boolean
    }

    var tabUrl: String = ""
    var tabTitle: String = "新标签页"
    var pageFavicon: Bitmap? = null
    var isLoading: Boolean = false

    private val bridge = MiniBrowserJsBridge(
        onOpenLink = { url -> host.onOpenLinkNewTab(url) },
        onVideos = { json -> host.onVideosReported(json, this) },
        onSelection = { text -> host.onSelectionReported(text, this) },
        onScroll = { y, sh, vh -> host.onScrollReported(y, sh, vh, this) },
        onLookupWord = { word -> host.onLookupWord(word, this) }
    )

    private val sniffedUrls = java.util.Collections.synchronizedSet(HashSet<String>())

    // 页面增强开关状态（导航后按状态重放到新文档，对应桌面端 dom-ready 的 force 重注入）
    private var deboldOn = false
    private var grayscaleOn = false
    private var plainTextOn = false
    private var eraserOn = false
    private var pointReadOn = false

    init {
        configureSettings()
        webViewClient = MiniBrowserClient()
        webChromeClient = MiniBrowserChrome()
        setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            host.onDownloadRequested(url, userAgent, contentDisposition, mimeType, contentLength)
        }
        addJavascriptInterface(bridge, "MBBridge")
    }

    private fun configureSettings() {
        with(settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            // 允许 https 页面加载 http 资源（兼容更多站点）
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                safeBrowsingEnabled = true
            }
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            // 允许页面自动播放（浏览器场景更符合预期，用户手势要求会导致多数站点点播无响应）
            mediaPlaybackRequiresUserGesture = false
            // 桌面端 Electron 用 Chrome UA；Android 上用移动 UA 兼容性更好
            userAgentString = CHROME_MOBILE_UA
            allowFileAccess = false
            allowContentAccess = false
        }
    }

    fun navigate(input: String) {
        val url = normalizeUrl(input, host.searchBaseUrl())
        if (url.isNotEmpty()) loadUrl(url)
    }

    /**
     * 加载转换后的 HTML（Markdown 等内容转换通道）。
     * baseUrl 指向源文件所在目录的 file://，使转换结果里的相对图片可解析；
     * 该标签由「打开本地文件」产生，allowFileAccess 已单独放开，其它标签不受影响。
     */
    fun loadConverted(html: String, baseUrl: String) {
        loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
    }

    /** 注入视频探测 + 链接拦截 + 选区/滚动/点读观察脚本，并重放页面增强开关。 */
    fun injectDetection(openInNewTab: Boolean) {
        evaluateJavascript("window.MB_OPEN_NEW_TAB = ${if (openInNewTab) "true" else "false"};", null)
        evaluateJavascript(VideoDetector.SCRIPT, null)
        evaluateJavascript(PageEnhance.OBSERVER_SCRIPT, null)
        reapplyEnhancements()
    }

    // ---------------- 页面增强（去粗体 / 黑白 / 纯文本 / 橡皮擦 / 点读） ----------------
    fun applyDebold(on: Boolean) {
        deboldOn = on
        evaluateJavascript(PageEnhance.debold(on), null)
    }

    fun applyGrayscale(on: Boolean) {
        grayscaleOn = on
        evaluateJavascript(PageEnhance.grayscale(on), null)
    }

    fun applyPlainText(on: Boolean) {
        plainTextOn = on
        evaluateJavascript(PageEnhance.plainText(on), null)
    }

    fun applyEraser(on: Boolean) {
        eraserOn = on
        evaluateJavascript(PageEnhance.eraser(on), null)
    }

    fun setPointRead(on: Boolean) {
        pointReadOn = on
        evaluateJavascript("window.__mbPointRead = ${if (on) "true" else "false"};", null)
    }

    val isDebold: Boolean get() = deboldOn
    val isGrayscale: Boolean get() = grayscaleOn
    val isPlainText: Boolean get() = plainTextOn
    val isEraser: Boolean get() = eraserOn
    val isPointRead: Boolean get() = pointReadOn

    /** 导航完成后把当前生效的页面增强重放到新文档（注入的样式/覆盖层随导航丢失）。 */
    private fun reapplyEnhancements() {
        if (deboldOn) evaluateJavascript(PageEnhance.debold(true), null)
        if (grayscaleOn) evaluateJavascript(PageEnhance.grayscale(true), null)
        if (plainTextOn) evaluateJavascript(PageEnhance.plainText(true), null)
        if (eraserOn) evaluateJavascript(PageEnhance.eraser(true), null)
        evaluateJavascript("window.__mbPointRead = ${if (pointReadOn) "true" else "false"};", null)
    }

    /** 读取当前页面选中文字（用于「查词 / 收藏选中文字」菜单入口）。 */
    fun getSelection(callback: (String) -> Unit) {
        evaluateJavascript("(window.MB_getSelection ? window.MB_getSelection() : '')") { raw ->
            val text = runCatching { org.json.JSONTokener(raw).nextValue() as? String ?: "" }
                .getOrDefault("")
            callback(text)
        }
    }

    /** 按比例恢复阅读位置（0..1）。 */
    fun scrollToRatio(ratio: Float) {
        val r = ratio.coerceIn(0f, 1f)
        evaluateJavascript("if(window.MB_scrollToRatio) window.MB_scrollToRatio($r);", null)
    }

    fun setZoomPercent(percent: Int) {
        settings.textZoom = percent.coerceIn(50, 300)
    }

    fun findInPage(text: String, listener: (activeMatch: Int, total: Int) -> Unit) {
        // minSdk 24，无需再做 JELLY_BEAN 版本判断
        setFindListener { activeMatch, nodesFound, _ /*isDoneCounting*/ ->
            listener(activeMatch, nodesFound)
        }
        findAllAsync(text)
    }

    fun clearFind() {
        findAllAsync("")
        clearMatches()
    }

    fun savePageTo(path: String, callback: (String?) -> Unit) {
        saveWebArchive(path, false) { result -> callback(result) }
    }

    /** 主动上报当前页面视频源（工具栏「下载视频」）。 */
    fun requestVideos() {
        evaluateJavascript("if(window.MB_scanVideos) window.MB_scanVideos();", null)
    }

    // ---------------- WebViewClient ----------------
    private inner class MiniBrowserClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
            handleUrl(url)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            handleUrl(request.url.toString())

        private fun handleUrl(url: String): Boolean {
            if (url.isEmpty()) return true
            if (Regex("^(https?:|about:blank|file:)", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
                return false // 交给 WebView 正常加载
            }
            // 其它协议（tel / mailto / market 等）交给系统处理
            host.onExternalScheme(url)
            return true
        }

        override fun shouldInterceptRequest(
            view: WebView, request: WebResourceRequest
        ): android.webkit.WebResourceResponse? {
            val url = request.url?.toString() ?: ""
            if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                val kind = sniffKind(url)
                if (kind != null && sniffedUrls.add(url)) {
                    host.onSniffedMedia(url, kind, this@BrowserWebView)
                }
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            tabUrl = url
            isLoading = true
            sniffedUrls.clear()
            this@BrowserWebView.pageFavicon = favicon
            host.onPageStarted(this@BrowserWebView, url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            isLoading = false
            tabUrl = url
            host.onPageFinished(this@BrowserWebView, url)
            // 页面加载完成后注入探测/观察脚本，并对当前开关同步一次
            injectDetection(host.openLinksInNewTab())
            host.applySiteZoom(this@BrowserWebView, url)
        }

        // 只关心主框架错误：子资源（图片/脚本）失败不应把进度条和页面状态搞乱
        override fun onReceivedError(
            view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError
        ) {
            if (!request.isForMainFrame) return
            isLoading = false
            host.onLoadError(
                this@BrowserWebView, error.errorCode, error.description?.toString(),
                request.url?.toString() ?: tabUrl
            )
        }

        override fun onReceivedHttpError(
            view: WebView, request: WebResourceRequest, errorResponse: android.webkit.WebResourceResponse
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
        }
    }

    // ---------------- WebChromeClient ----------------
    private inner class MiniBrowserChrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            host.onProgressChanged(this@BrowserWebView, newProgress)
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            if (!title.isNullOrEmpty()) {
                tabTitle = title
                host.onReceivedTitle(this@BrowserWebView, title)
            }
        }

        override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
            if (icon != null) {
                pageFavicon = icon
                host.onReceivedIcon(this@BrowserWebView, icon)
            }
        }

        // 网页里的 <input type="file"> / 上传按钮
        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams
        ): Boolean = host.onShowFileChooser(filePathCallback, fileChooserParams)
    }

    companion object {
        const val CHROME_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        /** 按 URL 扩展名识别媒体资源类型（对应桌面端 video-sniff-core 的判定规则）。 */
        fun sniffKind(url: String): String? {
            val u = url.lowercase()
            return when {
                u.contains(".m3u8") -> "hls"
                Regex("\\.mpd([?#]|$)").containsMatchIn(u) -> "dash"
                Regex("\\.(mp4|m4v)([?#]|$)").containsMatchIn(u) -> "mp4"
                Regex("\\.webm([?#]|$)").containsMatchIn(u) -> "webm"
                Regex("\\.flv([?#]|$)").containsMatchIn(u) -> "flv"
                Regex("\\.mkv([?#]|$)").containsMatchIn(u) -> "mkv"
                Regex("\\.(mp3|m4a|aac|wav|ogg|opus)([?#]|$)").containsMatchIn(u) -> "audio"
                else -> null
            }
        }
    }
}

/** 地址栏输入规整（对应 Electron 版 normalizeUrl）。非 URL 时用当前设置里选中的搜索引擎。 */
fun normalizeUrl(input: String, searchBase: String = DEFAULT_SEARCH_BASE): String {
    val url = input.trim()
    if (url.isEmpty()) return ""
    if (Regex("^(https?://|about:|file:|data:|mailto:)", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
        return url
    }
    // 其它显式 scheme（ftp://、magnet:、ipfs:// 等）原样保留——补 https:// 会得到
    // 「https://ftp://host/...」这种无效 URL。但「主机:端口」（localhost:8080、
    // 127.0.0.1:5000/x）不是 scheme：冒号后是纯数字（可再跟路径）时仍要补 https://
    val schemeLike = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$", RegexOption.DOT_MATCHES_ALL)
        .matchEntire(url)
    if (schemeLike != null && !Regex("^\\d+(/|$)").containsMatchIn(schemeLike.groupValues[2])) {
        return url
    }
    // 含点（看起来是域名）或含协议分隔符/路径 -> 补 https://
    if (url.contains(".") || url.contains(":") || url.contains("/")) return "https://$url"
    // 否则当作搜索词
    return searchBase + Uri.encode(url)
}

/** 提取主机名（用于按站点记忆缩放 / 展示）。 */
fun hostOf(url: String): String = runCatching { Uri.parse(url).host ?: "" }.getOrDefault("")

/** 兜底搜索前缀（SettingsManager 不可用时的默认值）。 */
const val DEFAULT_SEARCH_BASE = "https://www.bing.com/search?q="
