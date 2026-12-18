package com.minibrowser.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.os.Bundle
import android.view.ContextMenu
import android.view.Menu
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.minibrowser.R
import com.minibrowser.download.SourceKind
import com.minibrowser.download.VideoDownloadManager
import com.minibrowser.download.VideoRequest
import com.minibrowser.manager.AppDownloadManager
import com.minibrowser.manager.BookmarkManager
import com.minibrowser.manager.HistoryManager
import com.minibrowser.manager.SettingsManager
import com.minibrowser.model.Bookmark
import com.minibrowser.model.Folder
import com.minibrowser.web.BrowserWebView
import com.minibrowser.web.LocalFileKind
import com.minibrowser.web.MarkdownConverter
import com.minibrowser.web.hostOf
import com.minibrowser.web.normalizeUrl
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream

/**
 * 主浏览器界面（对应 Electron 版 renderer.js + main.js 的外壳部分）。
 * 管理多标签页 WebView、工具栏、地址栏、标签条、收藏夹栏、查找条、下载面板、上下文菜单与主题。
 */
class MainActivity : AppCompatActivity(), BrowserWebView.Host {

    private lateinit var settings: SettingsManager
    private lateinit var bookmarks: BookmarkManager
    private lateinit var history: HistoryManager

    private lateinit var webContainer: FrameLayout
    private lateinit var urlInput: EditText
    private lateinit var progress: ProgressBar
    private lateinit var tabStripContainer: LinearLayout
    private lateinit var bookmarkBarContainer: LinearLayout
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private lateinit var btnReload: Button
    private lateinit var btnBookmark: Button

    private val tabs = mutableListOf<BrowserWebView>()
    private var active: BrowserWebView? = null

    /** 最近一次上报的页面视频源（用于「下载视频」）。 */
    private var lastPageVideos: List<VideoEntry> = emptyList()

    /**
     * lastPageVideos 的归属 webview：上报天然跨标签，导航/切标签后旧数据不能再被消费。
     * 与 Electron 版 renderer.js 的 lastPageVideosWv 同一思路。
     */
    private var lastPageVideosWv: BrowserWebView? = null

    /** 待消费的「下载视频」请求：页面报告回来即刻消费，不必等满兜底延时。 */
    private var pendingVideoConsumer: (() -> Unit)? = null

    /** 视频请求序号：连续多次点击「下载视频」时只认最后一次。 */
    private var videoRequestSeq = 0

    /** 网页 <input type="file"> 的回调暂存 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>
    private lateinit var openFileLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var requestPermissionLauncher: ActivityResultLauncher<String>

    data class VideoSource(val url: String, val kind: String)
    data class VideoEntry(val sources: List<VideoSource>, val title: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        settings = SettingsManager.getInstance(this)
        bookmarks = BookmarkManager.getInstance(this)
        history = HistoryManager.getInstance(this)
        AppDownloadManager.init(this)
        VideoDownloadManager.init(this)

        webContainer = findViewById(R.id.webContainer)
        urlInput = findViewById(R.id.urlInput)
        progress = findViewById(R.id.progress)
        tabStripContainer = findViewById(R.id.tabStripContainer)
        bookmarkBarContainer = findViewById(R.id.bookmarkBarContainer)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)
        btnReload = findViewById(R.id.btnReload)
        btnBookmark = findViewById(R.id.btnBookmark)

        fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val cb = fileChooserCallback ?: return@registerForActivityResult
            fileChooserCallback = null
            val result = if (r.resultCode == RESULT_OK && r.data != null) {
                runCatching { WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data) }.getOrNull()
            } else null
            cb.onReceiveValue(result)
        }
        // 打开本地文件：系统文件选择器放开到所有类型，再按扩展名分流。
        //   可渲染类型（网页/文本/图片/音视频）→ 复制到应用缓存 → file:// 新标签内嵌渲染
        //   PDF / Office / 电子书 / 压缩包 → 复制到应用缓存 → FileProvider 交系统查看器
        // 复制一份到 cacheDir 是为了拿到稳定的 Uri：ACTION_OPEN_DOCUMENT 返回的 Uri
        // 可能只在当前授权周期内有效，直接跨 Activity 交给第三方查看器经常读不到。
        openFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) openLocalFileFromUri(uri)
        }
        requestPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

        wireToolbar()
        wireFindBar()
        wireBack()
        renderBookmarkBar()

        // 外部「在浏览器中打开」的 Intent 优先；否则按会话恢复 / 主页打开
        val incoming = if (intent?.action == Intent.ACTION_VIEW) intent.dataString else null
        if (!incoming.isNullOrEmpty()) {
            createTab(incoming)
        } else {
            val restored = if (settings.restoreSession) settings.loadTabs() else emptyList()
            if (restored.isNotEmpty()) {
                restored.forEach { createTab(it, setActive = false) }
                setActiveTab(tabs.first())
            } else {
                createTab(settings.homeUrl)
            }
        }

        requestNotificationPermissionIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val u = intent.dataString
        if (!u.isNullOrEmpty()) {
            createTab(u)
            // 避免配置变更重建时重复打开同一个链接
            intent.setAction(null)
        }
    }

    override fun onResume() {
        super.onResume()
        // 从收藏夹管理 / 设置返回后，收藏可能已变动，刷新收藏栏与星标
        renderBookmarkBar()
        updateBookmarkStar(active?.tabUrl ?: "")
        renderTabStrip()
    }

    // ---------------- 返回键 ----------------
    private fun wireBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = active
                when {
                    wv?.canGoBack() == true -> wv.goBack()
                    tabs.size > 1 -> closeTab(wv!!)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // ---------------- 工具栏 ----------------
    private fun wireToolbar() {
        findViewById<Button>(R.id.btnBack).setOnClickListener { active?.goBack() }
        findViewById<Button>(R.id.btnForward).setOnClickListener { active?.goForward() }
        btnReload.setOnClickListener {
            if (active?.isLoading == true) active?.stopLoading() else active?.reload()
        }
        findViewById<Button>(R.id.btnHome).setOnClickListener {
            active?.loadUrl(settings.homeUrl)
            urlInput.setText(settings.homeUrl)
        }
        findViewById<Button>(R.id.btnGo).setOnClickListener { navigate(urlInput.text.toString()) }
        urlInput.setOnEditorActionListener { _, _, _ -> navigate(urlInput.text.toString()); true }
        btnBookmark.setOnClickListener { toggleBookmark() }
        findViewById<Button>(R.id.btnMenu).setOnClickListener { showOverflowMenu(it) }
    }

    private fun navigate(text: String) {
        val wv = active ?: return
        wv.navigate(text)
        urlInput.clearFocus()
    }

    private fun showOverflowMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.apply {
                add(Menu.NONE, 1, Menu.NONE, R.string.menu_new_tab)
                add(Menu.NONE, 2, Menu.NONE, R.string.menu_bookmarks)
                add(Menu.NONE, 3, Menu.NONE, R.string.menu_history)
                add(Menu.NONE, 4, Menu.NONE, R.string.menu_downloads)
                add(Menu.NONE, 5, Menu.NONE, R.string.menu_find)
                add(Menu.NONE, 6, Menu.NONE, R.string.menu_save_page)
                add(Menu.NONE, 7, Menu.NONE, R.string.menu_video_download)
                add(Menu.NONE, 8, Menu.NONE, R.string.menu_share)
                add(Menu.NONE, 9, Menu.NONE, "放大")
                add(Menu.NONE, 10, Menu.NONE, "缩小")
                add(Menu.NONE, 11, Menu.NONE, "重置缩放")
                add(Menu.NONE, 12, Menu.NONE, R.string.menu_settings)
                add(Menu.NONE, 13, Menu.NONE, R.string.menu_open_file)
            }
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> createTab(settings.homeUrl)
                    2 -> openBookmarks()
                    3 -> startActivity(Intent(this@MainActivity, HistoryActivity::class.java))
                    4 -> showDownloadsSheet()
                    5 -> openFindBar()
                    6 -> saveCurrentPage()
                    7 -> requestAndDownloadVideo()
                    8 -> shareCurrent()
                    9 -> changeZoom(+10)
                    10 -> changeZoom(-10)
                    11 -> changeZoom(0)
                    12 -> startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    13 -> openFileLauncher.launch(arrayOf("*/*"))
                }
                true
            }
            show()
        }
    }

    /** 打开收藏夹管理，并带上当前页信息（供「收藏当前页」使用）。 */
    private fun openBookmarks() {
        startActivity(Intent(this, BookmarksActivity::class.java).apply {
            putExtra(BookmarksActivity.EXTRA_URL, active?.tabUrl ?: "")
            putExtra(BookmarksActivity.EXTRA_TITLE, active?.tabTitle ?: "")
        })
    }

    // ---------------- 标签管理 ----------------
    private fun createTab(
        url: String,
        setActive: Boolean = true,
        localFile: Boolean = false,
        convertedHtml: String? = null
    ): BrowserWebView {
        val wv = BrowserWebView(this, this)
        wv.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        )
        wv.visibility = View.GONE
        webContainer.addView(wv)
        tabs.add(wv)
        registerForContextMenu(wv)
        // 默认全站关闭 file: 访问（BrowserWebView 初始化里 allowFileAccess=false）；
        // 只对「打开本地文件」产生的标签单独放开，避免普通网页获得本地文件读取能力。
        if (localFile) wv.settings.allowFileAccess = true
        if (convertedHtml != null) {
            // 内容转换通道（Markdown 等）：加载转换后的 HTML，baseUrl 指向源文件所在目录。
            val baseUrl = Uri.fromFile(File(url).parentFile ?: cacheDir).toString() + "/"
            wv.loadConverted(convertedHtml, baseUrl)
        } else {
            wv.loadUrl(if (url.isNotEmpty()) normalizeUrl(url, settings.searchUrl()) else settings.homeUrl)
        }
        if (setActive) setActiveTab(wv)
        else renderTabStrip()
        return wv
    }

    private fun setActiveTab(wv: BrowserWebView) {
        active = wv
        tabs.forEach {
            it.visibility = if (it === wv) View.VISIBLE else View.GONE
        }
        urlInput.setText(wv.tabUrl)
        updateBookmarkStar(wv.tabUrl)
        renderTabStrip()
        saveSession()
    }

    private fun closeTab(wv: BrowserWebView) {
        val idx = tabs.indexOf(wv)
        if (idx < 0) return
        tabs.removeAt(idx)
        webContainer.removeView(wv)
        unregisterForContextMenu(wv)
        wv.destroy()
        if (tabs.isEmpty()) {
            createTab(settings.homeUrl)
            return
        }
        val next = tabs.getOrNull(idx.coerceAtMost(tabs.lastIndex)) ?: tabs.last()
        setActiveTab(next)
    }

    private fun renderTabStrip() {
        tabStripContainer.removeAllViews()
        tabs.forEach { wv ->
            val chip = Button(this, null, 0, R.style.BookmarkChip).apply {
                text = (wv.tabTitle.takeIf { it != "新标签页" } ?: wv.tabUrl).take(18)
                setOnClickListener {
                    if (wv === active) closeTab(wv) else setActiveTab(wv)
                }
                // 当前标签高亮
                if (wv === active) {
                    setBackgroundColor(getColor(R.color.accent))
                    setTextColor(Color.WHITE)
                }
            }
            tabStripContainer.addView(chip)
        }
        val plus = Button(this, null, 0, R.style.ToolbarButton).apply {
            text = "＋"
            contentDescription = getString(R.string.btn_new_tab)
            setOnClickListener { createTab(settings.homeUrl) }
        }
        tabStripContainer.addView(plus)
    }

    // ---------------- 收藏夹栏 ----------------
    private fun renderBookmarkBar() {
        bookmarkBarContainer.removeAllViews()
        bookmarks.getRoot().children.forEach { node ->
            val chip = Button(this, null, 0, R.style.BookmarkChip).apply {
                when (node) {
                    is Bookmark -> {
                        text = node.title
                        setOnLongClickListener {
                            bookmarks.removeBookmarkByUrl(node.url)
                            renderBookmarkBar()
                            updateBookmarkStar(active?.tabUrl ?: "")
                            toast(getString(R.string.toast_unbookmarked))
                            true
                        }
                        setOnClickListener { active?.loadUrl(node.url); urlInput.setText(node.url) }
                    }
                    is Folder -> {
                        text = "📁 ${node.title}"
                        setOnClickListener { openBookmarks() }
                    }
                }
            }
            bookmarkBarContainer.addView(chip)
        }
    }

    private fun toggleBookmark() {
        val url = active?.tabUrl ?: return
        if (url.isEmpty()) return
        if (bookmarks.findBookmarkByUrl(url) != null) {
            bookmarks.removeBookmarkByUrl(url)
            updateBookmarkStar(url)
            toast(getString(R.string.toast_unbookmarked))
        } else {
            bookmarks.addBookmark(bookmarks.getRoot(), active?.tabTitle ?: url, url)
            updateBookmarkStar(url)
            toast(getString(R.string.toast_bookmarked))
        }
        renderBookmarkBar()
    }

    private fun updateBookmarkStar(url: String) {
        val marked = url.isNotEmpty() && bookmarks.findBookmarkByUrl(url) != null
        btnBookmark.text = if (marked) "★" else "☆"
    }

    // ---------------- 查找条 ----------------
    private fun wireFindBar() {
        findViewById<Button>(R.id.findPrev).setOnClickListener { active?.findNext(false) }
        findViewById<Button>(R.id.findNext).setOnClickListener { active?.findNext(true) }
        findViewById<Button>(R.id.findClose).setOnClickListener { closeFindBar() }
        findInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                runFind()
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
    }

    private fun openFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
    }

    private fun closeFindBar() {
        findBar.visibility = View.GONE
        active?.clearFind()
        findCount.text = ""
    }

    private fun runFind() {
        val text = findInput.text.toString()
        if (text.isEmpty()) {
            active?.clearFind()
            findCount.text = ""
            return
        }
        active?.findInPage(text) { activeMatch, total ->
            findCount.text = if (total > 0) "$activeMatch/$total" else "0"
        }
    }

    // ---------------- 缩放（按站点记忆）----------------
    private fun changeZoom(delta: Int) {
        val wv = active ?: return
        val host = hostOf(wv.tabUrl)
        val cur = settings.getZoom(host) ?: 100
        val next = if (delta == 0) 100 else (cur + delta).coerceIn(50, 300)
        settings.setZoom(host, if (next == 100) null else next)
        wv.setZoomPercent(next)
        toast("缩放 $next%")
    }

    override fun applySiteZoom(webView: BrowserWebView, url: String) {
        val z = settings.getZoom(hostOf(url)) ?: 100
        webView.setZoomPercent(z)
    }

    // ---------------- 保存页面 ----------------
    private fun saveCurrentPage() {
        val wv = active ?: return
        val dir = getExternalFilesDir("saved_pages") ?: filesDir
        dir.mkdirs()
        val base = (wv.tabTitle.ifEmpty { "page" }).replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60)
        val path = File(dir, "$base.mhtml").absolutePath
        toast(getString(R.string.toast_save_started))
        wv.savePageTo(path) { result ->
            runOnUiThread {
                if (result != null) toast(getString(R.string.toast_save_done))
                else toast(getString(R.string.toast_save_failed))
            }
        }
    }

    // ---------------- 视频下载 ----------------
    // 与 Electron 端 renderer.js 的 pickVideoSource 同序：HLS 优先（可无损转封装为 MP4），
    // 其次直链 mp4，最后兜底第一个源。
    private fun pickVideoSource(sources: List<VideoSource>): VideoSource? {
        if (sources.isEmpty()) return null
        return sources.firstOrNull { it.kind.equals("hls", ignoreCase = true) }
            ?: sources.firstOrNull { it.kind.equals("mp4", ignoreCase = true) }
            ?: sources.first()
    }

    private fun requestAndDownloadVideo() {
        val wv = active ?: return
        val seq = ++videoRequestSeq
        // 先清旧数据再扫描：报告没回来时得到「没找到视频」，而不是上一页（可能是
        // 另一个站点）的视频列表
        clearPageVideos(wv)
        wv.requestVideos()
        // 报告到达即消费（见 onVideosReported）；500ms 兜底只处理「报告一直不来」
        pendingVideoConsumer = {
            if (seq == videoRequestSeq) {
                pendingVideoConsumer = null
                consumePageVideos(wv)
            }
        }
        wv.postDelayed({
            if (seq == videoRequestSeq && pendingVideoConsumer != null) {
                pendingVideoConsumer = null
                consumePageVideos(wv)
            }
        }, 500)
    }

    /** 消费当前页视频列表：标签已切换/页面已导航/数据不属于这个 webview 时按「无视频」处理。 */
    private fun consumePageVideos(wv: BrowserWebView) {
        if (active !== wv || lastPageVideosWv !== wv || lastPageVideos.isEmpty()) {
            toast(getString(R.string.toast_no_video))
            return
        }
        val allSources = lastPageVideos.flatMap { it.sources }
        if (lastPageVideos.size > 1 || allSources.size > 1) showVideoPicker(allSources)
        else downloadSource(pickVideoSource(allSources))
    }

    /** 清掉指定 webview 上报的视频列表（导航时调用；其它标签的数据不受影响）。 */
    private fun clearPageVideos(wv: BrowserWebView) {
        if (lastPageVideosWv === wv) {
            lastPageVideos = emptyList()
            lastPageVideosWv = null
        }
    }

    private fun showVideoPicker(sources: List<VideoSource>) {
        val items = sources.map { "${kindLabel(it.kind)} · ${Uri.parse(it.url).host}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("选择要下载的视频（统一保存为 MP4）")
            .setItems(items) { _, which -> downloadSource(sources[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 源类型的中文标注，与 Electron 端视频选择面板的文案保持一致（并且都注明产物是 MP4）。 */
    private fun kindLabel(kind: String): String = when (kind.lowercase()) {
        "hls" -> "HLS 流 → MP4"
        "mp4" -> "MP4 直链"
        else -> "视频 → MP4"
    }

    /**
     * 发起视频下载：统一交给 [VideoDownloadManager] 产出 MP4。
     * 不再使用「按 URL 后缀猜扩展名」的旧方式（那会把 .m3u8 存成播放列表文本、.webm 存成 webm）。
     */
    private fun downloadSource(src: VideoSource?) {
        if (src == null) {
            toast(getString(R.string.toast_no_video))
            return
        }
        val wv = active ?: return
        VideoDownloadManager.enqueue(
            VideoRequest(
                url = src.url,
                kind = SourceKind.classify(src.url),
                title = wv.tabTitle.ifEmpty { "video" },
                referer = wv.tabUrl,
                userAgent = BrowserWebView.CHROME_MOBILE_UA
            )
        )
        toast(getString(R.string.toast_video_download_started))
        showDownloadsSheet()
    }

    // ---------------- 分享 ----------------
    private fun shareCurrent() {
        val url = active?.tabUrl ?: return
        if (url.isEmpty()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        startActivity(Intent.createChooser(intent, "分享链接"))
    }

    // ---------------- 打开本地文件 ----------------
    /**
     * 从 ACTION_OPEN_DOCUMENT 的 Uri 读取显示名。
     * 统一走 OpenableColumns 查询：document Uri 与普通 content Uri 都支持。
     * （旧代码在这里调了框架中不存在的 DocumentsContract.getDocumentName——
     * Unresolved reference 会让整个工程编译失败；runCatching 只兜运行时异常，
     * 兜不住编译期错误。javap 核对过 android-34/36 的 android.jar 均无此方法。）
     */
    private fun displayNameOf(uri: Uri): String {
        val fromCursor = runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
        if (!fromCursor.isNullOrEmpty()) return fromCursor
        return "local-file"
    }

    /**
     * 系统文件选择器 → 应用缓存 → 按类型分流：
     *   TAB    —— 网页/文本/图片/音视频，复制到 cacheDir/localfile 后以 file:// 新标签内嵌渲染；
     *   SYSTEM —— PDF/Office/电子书/压缩包，FileProvider + ACTION_VIEW 交系统查看器。
     *
     * 复制一份到 cacheDir 是为了拿到稳定的 Uri：ACTION_OPEN_DOCUMENT 返回的 Uri
     * 可能只在当前授权周期内有效，直接跨 Activity 交给第三方查看器经常读不到；
     * 缓存文件经 FileProvider 暴露即可可靠读取。
     * 保留原扩展名很关键：WebView 靠扩展名判定 MIME，FileProvider 的 Intent 也要按类型给 mimeType。
     *
     * 全程在后台线程执行——文件复制（可能上百 MB）与 Markdown 读文本都是磁盘 I/O，
     * 放主线程大文件会 ANR；建标签/交查看器/toast 等 UI 操作抛回主线程。
     */
    private fun openLocalFileFromUri(uri: Uri) {
        Thread {
            try {
                val rawName = displayNameOf(uri)
                // 去掉路径分隔符与控制字符，保留中文名和扩展名
                val name = rawName.replace(Regex("[\\\\/\\x00-\\x1f]"), "_").ifEmpty { "local-file" }
                val stamp = System.currentTimeMillis()
                val kind = LocalFileKind.of(name)
                val subDir = if (kind == LocalFileKind.TAB) "localfile" else "shared"
                val dir = File(cacheDir, subDir).apply { mkdirs() }
                val file = File(dir, "$stamp-$name")

                val input = contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
                input.use { src -> FileOutputStream(file).use { dst -> src.copyTo(dst) } }

                if (kind == LocalFileKind.TAB) {
                    // Markdown 等内容转换格式：读文本 → 转 HTML → 标签内渲染。
                    // 其余类型仍直接 file:// 交给 WebView 原生渲染。
                    if (MarkdownConverter.isConvertible(name)) {
                        val source = file.readText(Charsets.UTF_8)
                        val title = MarkdownConverter.guessTitle(source, name)
                        val html = MarkdownConverter.toHtml(source, title)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                createTab(file.absolutePath, localFile = true, convertedHtml = html)
                            }
                        }
                    } else {
                        // createTab 的 normalizeUrl 放行 file: 协议；该标签单独放开 allowFileAccess，
                        // file:// 指向本应用私有目录，WebView 可读；其它网页标签仍保持 file: 关闭。
                        val url = Uri.fromFile(file).toString()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) createTab(url, localFile = true)
                        }
                    }
                } else {
                    val shareUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(shareUri, LocalFileKind.mimeOf(name))
                        addCategory(Intent.CATEGORY_DEFAULT)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(intent, getString(R.string.file_open_with))
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) startActivity(chooser)
                    }
                }
            } catch (e: Exception) {
                val msg = getString(R.string.toast_file_open_failed, e.message ?: "未知错误")
                runOnUiThread { if (!isFinishing && !isDestroyed) toast(msg) }
            }
        }.start()
    }

    // ---------------- 下载面板 ----------------
    private var downloadsSheet: DownloadsSheet? = null

    private fun showDownloadsSheet() {
        // 持有唯一实例的引用：① 重复调用时先关掉旧面板（否则多层弹层叠加）；
        // ② onDestroy 需要凭它 dismiss，停掉面板里 600ms 的自排期轮询——
        // 轮询闭包持有视图树与本 Activity 的引用，不关就是整个 Activity 泄漏。
        downloadsSheet?.dismiss()
        DownloadsSheet(this).also { downloadsSheet = it }.show()
    }

    // ---------------- 会话持久化 ----------------
    private fun saveSession() {
        val cachePath = cacheDir.absolutePath
        settings.saveTabs(tabs.map { it.tabUrl }.filter { url ->
            if (url.isEmpty() || url == "about:blank") return@filter false
            // 「打开本地文件」的副本落在 cacheDir，系统随时可能清理；写进会话会在下次启动恢复出空白标签。
            val path = runCatching { Uri.parse(url).path }.getOrNull()
            if (url.startsWith("file:") && path != null && path.startsWith(cachePath)) return@filter false
            true
        })
    }

    override fun onPause() {
        saveSession()
        super.onPause()
    }

    override fun onDestroy() {
        // 停掉下载面板的轮询（自排期闭包持有视图与 Activity 的引用）
        downloadsSheet?.dismiss()
        downloadsSheet = null
        // 释放所有 WebView，避免 Activity 销毁后 WebView 仍在后台持有资源
        if (::webContainer.isInitialized) {
            tabs.forEach {
                runCatching {
                    it.stopLoading()
                    it.webViewClient = android.webkit.WebViewClient()
                    it.destroy()
                }
            }
            tabs.clear()
            active = null
            webContainer.removeAllViews()
        }
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) return
        requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // ---------------- BrowserWebView.Host ----------------
    override fun onOpenLinkNewTab(url: String) {
        // 桥接来自页面注入脚本：恶意页面可用 MBBridge.openLink 带任意 scheme
        // （data:/file:/mailto: 等）让应用开新标签。只放行 http(s) 与 about:，
        // 其余静默忽略（toast 会让页面借应用探测行为）。
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https" && scheme != "about") {
            android.util.Log.w("MainActivity", "页面 openLink 被忽略（scheme=$scheme）：$url")
            return
        }
        createTab(url)
    }

    override fun onVideosReported(json: String, webView: BrowserWebView) {
        if (webView !== active) return
        runCatching {
            val arr = JSONArray(json)
            val list = mutableListOf<VideoEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val sources = mutableListOf<VideoSource>()
                val sa = o.getJSONArray("sources")
                for (j in 0 until sa.length()) {
                    val s = sa.getJSONObject(j)
                    val u = s.getString("url")
                    // 只认 http(s)：上报来自页面注入脚本，恶意页面可伪造
                    // file:/blob:/data: 之类的地址喂进下载管线
                    val scheme = runCatching { Uri.parse(u).scheme?.lowercase() }.getOrNull()
                    if (scheme == "http" || scheme == "https") {
                        sources.add(VideoSource(u, s.optString("kind", "other")))
                    }
                }
                if (sources.isNotEmpty()) list.add(VideoEntry(sources, o.optString("title", "")))
            }
            lastPageVideos = list
            lastPageVideosWv = webView
        }
        // 有待消费的「下载视频」请求时立刻消费，不再让用户干等 500ms 兜底延时
        pendingVideoConsumer?.invoke()
        pendingVideoConsumer = null
    }

    override fun onPageStarted(webView: BrowserWebView, url: String) {
        // 导航即失效：旧页面的视频列表清掉，避免新页面报告没及时回来时
        // 「下载视频」点到上一个页面的视频
        clearPageVideos(webView)
        if (webView === active) {
            urlInput.setText(url)
            progress.visibility = View.VISIBLE
            progress.progress = 0
            btnReload.text = "✕"
        }
    }

    override fun onPageFinished(webView: BrowserWebView, url: String) {
        if (webView === active) {
            progress.visibility = View.GONE
            btnReload.text = "⟳"
        }
        // 记录历史（仅 http/https，由 HistoryManager 内部再过滤一次）
        if (url.isNotEmpty()) history.add(url, webView.tabTitle)
        updateBookmarkStar(webView.tabUrl)
        renderTabStrip()
    }

    override fun onProgressChanged(webView: BrowserWebView, newProgress: Int) {
        if (webView === active) {
            progress.progress = newProgress
            progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
        }
    }

    override fun onReceivedTitle(webView: BrowserWebView, title: String?) {
        renderTabStrip()
        if (webView === active) {
            urlInput.setText(webView.tabUrl)
        }
    }

    override fun onReceivedIcon(webView: BrowserWebView, bitmap: Bitmap?) {
        // 收藏夹栏/标签条暂用文字，favicon 已在内存中由 webView 持有
    }

    override fun onDownloadRequested(
        url: String, userAgent: String, contentDisposition: String, mimeType: String, contentLength: Long
    ) {
        AppDownloadManager.enqueue(this, url, userAgent, contentDisposition, mimeType)
        toast(getString(R.string.toast_download_started))
        showDownloadsSheet()
    }

    override fun onExternalScheme(url: String) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme == null || scheme == "intent") {
            // intent:// 是 Chrome 的私有包装格式：原样丢给 ACTION_VIEW 系统解析不了；
            // 若用 Intent.parseUri 解析后启动，网页就能指定任意导出组件并携带
            // extras 调起它（组件劫持）——一律拦截。scheme 为 null 是连绝对地址
            // 都算不上的畸形串，同样拦截（文案按实际原因给）。
            toast(if (scheme == "intent") "已阻止打开 intent:// 链接" else "已阻止打开该链接")
            return
        }
        // 外部协议（tel / mailto / market 等）由别的应用实际接管，静默跳转
        // 可被网页用来诱导用户拨号或打开付费页面——展示完整 URL，由用户决定。
        MaterialAlertDialogBuilder(this)
            .setTitle("用外部应用打开？")
            .setMessage(url)
            .setPositiveButton("打开") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }.onFailure {
                    toast("无法打开：$url")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun openLinksInNewTab(): Boolean = settings.openLinksInNewTab

    override fun searchBaseUrl(): String = settings.searchUrl()

    override fun onLoadError(webView: BrowserWebView, errorCode: Int, description: String?, url: String) {
        if (webView !== active) return
        progress.visibility = View.GONE
        btnReload.text = "⟳"
        val msg = description?.takeIf { it.isNotBlank() } ?: "错误码 $errorCode"
        toast("加载失败：$msg")
    }

    override fun onShowFileChooser(
        callback: ValueCallback<Array<Uri>>?, params: WebChromeClient.FileChooserParams
    ): Boolean {
        // 若有未完成的回调，先取消，避免网页侧一直等待
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = callback
        return try {
            fileChooserLauncher.launch(params.createIntent())
            true
        } catch (e: Exception) {
            fileChooserCallback = null
            callback?.onReceiveValue(null)
            false
        }
    }

    // ---------------- 链接上下文菜单（长按链接）----------------
    override fun onCreateContextMenu(menu: ContextMenu?, v: View?, menuInfo: ContextMenu.ContextMenuInfo?) {
        super.onCreateContextMenu(menu, v, menuInfo)
        if (v is WebView) {
            val result = v.hitTestResult
            if (result != null && result.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                val link = result.extra
                if (!link.isNullOrEmpty()) {
                    menu?.setHeaderTitle(link)
                    menu?.add(R.string.ctx_open_new_tab)?.setOnMenuItemClickListener {
                        createTab(link); true
                    }
                    menu?.add(R.string.ctx_copy_link)?.setOnMenuItemClickListener {
                        copyText(link); true
                    }
                    menu?.add(R.string.ctx_share_link)?.setOnMenuItemClickListener {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TITLE, link)
                            putExtra(Intent.EXTRA_TEXT, link)
                        }
                        startActivity(Intent.createChooser(intent, "分享链接")); true
                    }
                }
            }
        }
    }

    private fun copyText(text: String) {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("link", text))
        toast(getString(R.string.toast_copied))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
