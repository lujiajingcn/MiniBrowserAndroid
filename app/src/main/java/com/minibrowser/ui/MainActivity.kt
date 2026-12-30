package com.minibrowser.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.view.ContextMenu
import android.view.Menu
import android.view.View
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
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
import com.minibrowser.agent.AgentHost
import com.minibrowser.agent.AgentHostHolder
import com.minibrowser.agent.AgentTab
import com.minibrowser.agent.AgentTools
import com.minibrowser.download.DashRep
import com.minibrowser.download.M3u8Variant
import com.minibrowser.download.SourceKind
import com.minibrowser.download.VideoDownloadManager
import com.minibrowser.download.VideoRequest
import com.minibrowser.download.VimeoResolver
import com.minibrowser.manager.AppDownloadManager
import com.minibrowser.manager.BookmarkManager
import com.minibrowser.manager.DictionaryManager
import com.minibrowser.manager.HistoryManager
import com.minibrowser.manager.ReadingProgressManager
import com.minibrowser.manager.SettingsManager
import com.minibrowser.manager.TextClipManager
import com.minibrowser.model.Bookmark
import com.minibrowser.model.Folder
import com.minibrowser.web.BrowserWebView
import com.minibrowser.web.DocConverter
import com.minibrowser.web.LocalFileKind
import com.minibrowser.web.MarkdownConverter
import com.minibrowser.web.hostOf
import com.minibrowser.web.normalizeUrl
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 主浏览器界面（对应 Electron 版 renderer.js + main.js 的外壳部分）。
 * 管理多标签页 WebView、工具栏、地址栏、标签条、收藏夹栏、查找条、下载面板、上下文菜单与主题。
 */
class MainActivity : AppCompatActivity(), BrowserWebView.Host, AgentHost {

    private lateinit var settings: SettingsManager
    private lateinit var bookmarks: BookmarkManager
    private lateinit var history: HistoryManager
    private lateinit var reading: ReadingProgressManager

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
    private lateinit var selectionBar: LinearLayout

    /** 最近一次页面选区上报的文字（划词浮动条 / 词典卡片 / 文字收藏共用）。 */
    private var lastSelectionText = ""
    private val selectionHandler = Handler(Looper.getMainLooper())
    private val hideSelectionRunnable = Runnable {
        if (::selectionBar.isInitialized) selectionBar.visibility = View.GONE
        lastSelectionText = ""
    }

    // 阅读进度计时器（前台每 10 秒结算一次当前页阅读时长）
    private val readingHandler = Handler(Looper.getMainLooper())
    private var lastReadingTick = 0L
    private val readingTickRunnable = object : Runnable {
        override fun run() {
            flushReadingTime()
            readingHandler.postDelayed(this, 10_000)
        }
    }

    private var tts: TextToSpeech? = null
    private var pendingSpeak: String? = null

    data class DownloadAsk(val url: String, val ua: String, val mime: String, val name: String)
    private var pendingDownloadAsk: DownloadAsk? = null

    private val tabs = mutableListOf<BrowserWebView>()
    private var active: BrowserWebView? = null

    /** 最近一次上报的页面视频源（用于「下载视频」）。 */
    private var lastPageVideos: List<VideoEntry> = emptyList()

    /**
     * lastPageVideos 的归属 webview：上报天然跨标签，导航/切标签后旧数据不能再被消费。
     * 与 Electron 版 renderer.js 的 lastPageVideosWv 同一思路。
     */
    private var lastPageVideosWv: BrowserWebView? = null

    /**
     * 视频源地址 → 智能标题的映射（标题取自视频元素周围的文字）。
     * 与 Electron 版 renderer.js 同一思路：按 URL 精确对应，
     * 免得一个页面上多个视频共用同一个名字。
     */
    private var lastPageVideoTitles: Map<String, String> = emptyMap()
    private var lastPageVideoTitlesWv: BrowserWebView? = null

    /** 待消费的「下载视频」请求：页面报告回来即刻消费，不必等满兜底延时。 */
    private var pendingVideoConsumer: (() -> Unit)? = null

    /** 视频请求序号：连续多次点击「下载视频」时只认最后一次。 */
    private var videoRequestSeq = 0

    /** 网络请求嗅探到的媒体源：webview -> ("kind\nurl") 集合（对应桌面端 video-sniff）。 */
    private val sniffedMedia = java.util.concurrent.ConcurrentHashMap<BrowserWebView, MutableSet<String>>()

    /** 网页 <input type="file"> 的回调暂存 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>
    private lateinit var openFileLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var requestPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var createDocLauncher: ActivityResultLauncher<Intent>

    data class VideoSource(val url: String, val kind: String)
    data class VideoEntry(val sources: List<VideoSource>, val title: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        AgentHostHolder.host = this

        settings = SettingsManager.getInstance(this)
        bookmarks = BookmarkManager.getInstance(this)
        history = HistoryManager.getInstance(this)
        reading = ReadingProgressManager.getInstance(this)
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
        selectionBar = findViewById(R.id.selectionBar)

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
        // 下载前询问保存位置：用户在系统文件选择器里选定保存位置后，用自研下载写入该 Uri
        createDocLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val req = pendingDownloadAsk
            pendingDownloadAsk = null
            val uri = r.data?.data
            if (r.resultCode == RESULT_OK && uri != null && req != null) {
                AppDownloadManager.enqueueToUri(this, req.url, req.ua, req.mime, req.name, uri)
                toast(getString(R.string.toast_download_started))
                showDownloadsSheet()
            } else if (req != null) {
                toast("已取消下载")
            }
        }

        wireToolbar()
        wireFindBar()
        wireSelectionBar()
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
        // 阅读进度计时：前台期间每 10 秒把时长结算到当前页
        lastReadingTick = SystemClock.elapsedRealtime()
        readingHandler.removeCallbacks(readingTickRunnable)
        readingHandler.postDelayed(readingTickRunnable, 10_000)
    }

    private fun flushReadingTime() {
        val now = SystemClock.elapsedRealtime()
        if (lastReadingTick > 0L) {
            val delta = (now - lastReadingTick) / 1000L
            lastReadingTick = now
            if (delta > 0L) {
                active?.let { wv ->
                    reading.addReadingTime(wv.tabUrl, wv.tabTitle, delta)
                }
            }
        }
    }

    // ---------------- 返回键 ----------------
    private fun wireBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = active
                if (wv?.isEraser == true) {
                    wv.applyEraser(false)
                    toast("已退出橡皮擦")
                    return
                }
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
        val wv = active
        val eraserOn = wv?.isEraser == true
        val plainOn = wv?.isPlainText == true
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
                add(Menu.NONE, 14, Menu.NONE, R.string.menu_saved_pages)
                add(Menu.NONE, 15, Menu.NONE, R.string.menu_text_clips)
                add(Menu.NONE, 21, Menu.NONE, R.string.menu_agent)
                add(Menu.NONE, 16, Menu.NONE, if (eraserOn) R.string.menu_eraser_exit else R.string.menu_eraser)
                add(Menu.NONE, 17, Menu.NONE, if (settings.debold) R.string.menu_debold_exit else R.string.menu_debold)
                add(Menu.NONE, 18, Menu.NONE, if (settings.grayscale) R.string.menu_grayscale_exit else R.string.menu_grayscale)
                add(Menu.NONE, 19, Menu.NONE, if (plainOn) R.string.menu_plaintext_exit else R.string.menu_plaintext)
                add(Menu.NONE, 20, Menu.NONE, if (settings.pointRead) R.string.menu_point_read_exit else R.string.menu_point_read)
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
                    14 -> startActivity(Intent(this@MainActivity, SavedPagesActivity::class.java))
                    15 -> startActivity(Intent(this@MainActivity, TextClipsActivity::class.java))
                    21 -> startActivity(Intent(this@MainActivity, AgentActivity::class.java))
                    16 -> toggleEraser()
                    17 -> toggleDebold()
                    18 -> toggleGrayscale()
                    19 -> togglePlainText()
                    20 -> togglePointRead()
                }
                true
            }
            show()
        }
    }

    // ---------------- 页面增强开关 ----------------
    private fun toggleEraser() {
        val wv = active ?: return
        val next = !wv.isEraser
        // 橡皮擦同一时间只作用于一个标签，避免多个页面误删元素
        if (next) tabs.forEach { if (it !== wv && it.isEraser) it.applyEraser(false) }
        wv.applyEraser(next)
        toast(if (next) "橡皮擦已开启：点击页面元素即可删除" else "已退出橡皮擦")
    }

    private fun toggleDebold() {
        settings.debold = !settings.debold
        tabs.forEach { it.applyDebold(settings.debold) }
        toast(if (settings.debold) "已去除粗体" else "已恢复粗体")
    }

    private fun toggleGrayscale() {
        settings.grayscale = !settings.grayscale
        tabs.forEach { it.applyGrayscale(settings.grayscale) }
        toast(if (settings.grayscale) "已开启黑白模式" else "已退出黑白模式")
    }

    private fun togglePlainText() {
        val wv = active ?: return
        val next = !wv.isPlainText
        wv.applyPlainText(next)
        toast(if (next) "已切换为纯文本视图" else "已恢复原始页面")
    }

    private fun togglePointRead() {
        settings.pointRead = !settings.pointRead
        tabs.forEach { it.setPointRead(settings.pointRead) }
        toast(if (settings.pointRead) "点读已开启：点击英文单词查词" else "已退出点读模式")
    }

    // ---------------- 划词浮动条 / 离线词典 / 文字收藏 ----------------
    private fun wireSelectionBar() {
        selectionBar.findViewById<Button>(R.id.btnSelDict).setOnClickListener {
            val text = lastSelectionText.trim()
            if (text.isEmpty()) { toast("请先选中文字"); return@setOnClickListener }
            lookupAndShowDictionary(text)
        }
        selectionBar.findViewById<Button>(R.id.btnSelClip).setOnClickListener {
            val fallback = lastSelectionText.trim()
            // 优先向页面实时取完整选区（上报的文本有长度上限）；页面选区已丢失则退回上报文本
            val wv = active
            if (wv != null) {
                wv.getSelection { live ->
                    val text = live.trim().ifEmpty { fallback }
                    if (text.isEmpty()) toast("请先选中文字") else saveSelectionClip(text)
                }
            } else if (fallback.isNotEmpty()) {
                saveSelectionClip(fallback)
            }
        }
        selectionBar.findViewById<Button>(R.id.btnSelClose).setOnClickListener {
            selectionBar.visibility = View.GONE
            lastSelectionText = ""
        }
    }

    private fun showSelectionBar(text: String) {
        selectionHandler.removeCallbacks(hideSelectionRunnable)
        if (text.trim().isEmpty()) {
            selectionHandler.postDelayed(hideSelectionRunnable, 1200)
            return
        }
        lastSelectionText = text
        selectionBar.visibility = View.VISIBLE
    }

    private fun saveSelectionClip(text: String) {
        val wv = active
        val url = wv?.tabUrl ?: ""
        val title = wv?.tabTitle ?: ""
        Thread {
            val err = TextClipManager.save(this, text, url, title)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (err == null) toast("已收藏到文字收藏")
                else toast("收藏失败：$err")
            }
        }.start()
    }

    private fun lookupAndShowDictionary(raw: String) {
        val word = raw.trim()
        if (word.isEmpty()) return
        Thread {
            val res = DictionaryManager.lookup(this, word)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showDictionaryDialog(word, res)
            }
        }.start()
    }

    private fun showDictionaryDialog(word: String, res: DictionaryManager.Result) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        fun addText(text: String, size: Float, bold: Boolean = false, color: Int? = null) {
            val tv = TextView(this).apply {
                this.text = text
                textSize = size
                if (bold) setTypeface(null, Typeface.BOLD)
                if (color != null) setTextColor(color)
                setPadding(0, pad / 4, 0, pad / 4)
            }
            box.addView(tv)
        }
        if (res.ok == false) {
            addText(word, 20f, bold = true)
            addText("查词失败：${res.error.ifEmpty { "未知错误" }}", 13f)
        } else {
            val first = res.entries.firstOrNull()
            val head = buildString {
                append(word)
                if (first != null && first.phonetic.isNotEmpty()) append("  /${first.phonetic}/")
            }
            addText(head, 20f, bold = true, color = Color.parseColor("#0969DA"))
            if (first != null && first.tags.isNotEmpty()) {
                addText(first.tags.joinToString(" · ").uppercase(Locale.ROOT), 11f)
            }
            if (res.found) {
                res.entries.forEach { e ->
                    addText(e.translation, 14f)
                }
                if (res.via == "lemma") {
                    addText("（词形还原自 ${res.sw}）", 11f)
                }
            } else {
                if (res.suggestions.isNotEmpty()) {
                    addText("未收录，你是不是想查：", 13f)
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    res.suggestions.forEach { s ->
                        val b = Button(this, null, 0, R.style.BookmarkChip).apply {
                            text = s
                            setOnClickListener { lookupAndShowDictionary(s) }
                        }
                        row.addView(b)
                    }
                    box.addView(row)
                } else {
                    addText("离线词库未收录。", 13f)
                }
            }
            // 操作按钮：朗读 / 复制释义 / 收藏
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun addAction(label: String, action: () -> Unit) {
                actions.addView(Button(this, null, 0, R.style.BookmarkChip).apply {
                    text = label
                    textSize = 13f
                    setOnClickListener { action() }
                })
            }
            if (first != null) {
                addAction("🔊 朗读") { speakEnglish(word) }
                addAction("复制释义") {
                    val txt = res.entries.joinToString("\n") { it.translation }
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm.setPrimaryClip(ClipData.newPlainText("dict", txt))
                    toast("已复制释义")
                }
            }
            addAction("收藏") {
                val text = lastSelectionText.ifEmpty { word }
                saveSelectionClip(text)
            }
            box.addView(actions)
        }
        val scroll = ScrollView(this).apply { addView(box) }
        MaterialAlertDialogBuilder(this)
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun speakEnglish(text: String) {
        try {
            val engine = tts
            if (engine != null) {
                engine.language = Locale.US
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mb-dict")
                return
            }
            pendingSpeak = text
            tts = TextToSpeech(this) { status ->
                val t = tts ?: return@TextToSpeech
                if (status == TextToSpeech.SUCCESS) {
                    t.language = Locale.US
                    pendingSpeak?.let {
                        t.speak(it, TextToSpeech.QUEUE_FLUSH, null, "mb-dict")
                        pendingSpeak = null
                    }
                } else {
                    toast("朗读不可用")
                }
            }
        } catch (_: Exception) {
            toast("朗读不可用")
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
        // 只对「打开本地文件 / 已保存页面」产生的标签单独放开，避免普通网页获得本地文件读取能力。
        if (localFile || url.startsWith("file:", ignoreCase = true)) wv.settings.allowFileAccess = true
        // 套用全局页面增强开关（导航完成后 BrowserWebView 会按状态重放到新文档）
        wv.applyDebold(settings.debold)
        wv.applyGrayscale(settings.grayscale)
        wv.setPointRead(settings.pointRead)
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
        // 切换标签时收起上一个页面的划词条
        selectionHandler.removeCallbacks(hideSelectionRunnable)
        selectionBar.visibility = View.GONE
        lastSelectionText = ""
        // 切换回已加载的标签时恢复该页的阅读位置
        val saved = reading.get(wv.tabUrl)
        if (saved != null && saved.ratio > 0.005f) {
            wv.scrollToRatio(saved.ratio)
        }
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
        val dir = com.minibrowser.manager.SavedPagesManager.dir(this)
        val base = (wv.tabTitle.ifEmpty { "page" }).replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60)
        var path = File(dir, "$base.mhtml").absolutePath
        var seq = 1
        while (File(path).exists()) {
            path = File(dir, "$base ($seq).mhtml").absolutePath
            seq++
        }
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
            ?: sources.firstOrNull { it.kind.equals("dash", ignoreCase = true) }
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

    /** 消费当前页视频列表：合并 DOM 探测 + 网络请求嗅探；空时尝试 Vimeo 解析。 */
    private fun consumePageVideos(wv: BrowserWebView) {
        if (active !== wv) return
        val pageSources = if (lastPageVideosWv === wv) lastPageVideos.flatMap { it.sources } else emptyList()
        val sniffed = sniffedMedia[wv]?.mapNotNull { item ->
            val idx = item.indexOf('\n')
            if (idx <= 0) null else VideoSource(item.substring(idx + 1), item.substring(0, idx))
        } ?: emptyList()
        val allSources = (pageSources + sniffed).distinctBy { it.url }
        if (allSources.isEmpty()) {
            val pageUrl = wv.tabUrl
            if (VimeoResolver.isVimeoUrl(pageUrl)) {
                toast("正在解析 Vimeo 视频地址…")
                val req = VideoRequest(
                    url = pageUrl, kind = SourceKind.OTHER,
                    title = pageVideoTitle(wv),
                    referer = pageUrl, userAgent = BrowserWebView.CHROME_MOBILE_UA
                )
                Thread {
                    val resolved = runCatching { VimeoResolver.resolve(pageUrl, req) }.getOrElse { emptyList() }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (active !== wv) return@runOnUiThread
                        if (resolved.isEmpty()) {
                            toast(getString(R.string.toast_no_video))
                        } else {
                            val sources = resolved.map { VideoSource(it.url, it.kind) }
                            if (sources.size > 1) showVideoPicker(sources)
                            else downloadSource(pickVideoSource(sources))
                        }
                    }
                }.start()
            } else {
                toast(getString(R.string.toast_no_video))
            }
            return
        }
        if (allSources.size > 1) showVideoPicker(allSources)
        else downloadSource(pickVideoSource(allSources))
    }

    /** 清掉指定 webview 上报的视频列表（导航时调用；其它标签的数据不受影响）。 */
    private fun clearPageVideos(wv: BrowserWebView) {
        if (lastPageVideosWv === wv) {
            lastPageVideos = emptyList()
            lastPageVideosWv = null
        }
        if (lastPageVideoTitlesWv === wv) {
            lastPageVideoTitles = emptyMap()
            lastPageVideoTitlesWv = null
        }
    }

    /**
     * 下载文件名用的标题：优先取「视频元素周围的文字」（按源地址精确对应），
     * 退回页面级标题。
     * 原先一律用 tabTitle（页面标题），而很多站点的页面标题就是网站名，
     * 于是同一站点下的所有视频都存成同一个名字（文件名看不出是哪个视频）。
     */
    private fun videoTitleFor(wv: BrowserWebView, url: String): String {
        if (lastPageVideoTitlesWv === wv) {
            val t = lastPageVideoTitles[url]
            if (!t.isNullOrBlank()) return t
        }
        return pageVideoTitle(wv)
    }

    /** 页面级标题（没有具体视频对应时用）：取页面里第一个视频的智能标题。 */
    private fun pageVideoTitle(wv: BrowserWebView): String {
        if (lastPageVideosWv === wv) {
            val t = lastPageVideos.firstOrNull()?.title
            if (!t.isNullOrBlank()) return t
        }
        return wv.tabTitle.ifEmpty { "video" }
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
        "dash" -> "DASH 流 → MP4"
        "mp4" -> "MP4 直链"
        "webm" -> "WebM → MP4"
        "flv" -> "FLV → MP4"
        "mkv" -> "MKV → MP4"
        "audio" -> "音频 → MP4"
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
        val req = VideoRequest(
            url = src.url,
            kind = SourceKind.classify(src.url),
            title = videoTitleFor(wv, src.url),
            referer = wv.tabUrl,
            userAgent = BrowserWebView.CHROME_MOBILE_UA
        )
        // HLS 主播放列表 / DASH MPD：先探测清晰度变体，大于 1 个时让用户选
        if (req.kind == SourceKind.HLS) {
            Thread {
                val variants = VideoDownloadManager.probeHlsVariants(req)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (variants.size > 1) showHlsVariantPicker(req, variants)
                    else enqueueVideo(req)
                }
            }.start()
        } else if (req.kind == SourceKind.DASH) {
            Thread {
                val variants = VideoDownloadManager.probeDashVariants(req)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (variants.size > 1) showDashVariantPicker(req, variants)
                    else enqueueVideo(req)
                }
            }.start()
        } else {
            enqueueVideo(req)
        }
    }

    private fun showDashVariantPicker(req: VideoRequest, variants: List<DashRep>) {
        val labels = mutableListOf("自动（最高码率）")
        variants.forEach { rep ->
            val parts = mutableListOf<String>()
            parts.add(
                if (rep.width > 0 && rep.height > 0) "${rep.width}×${rep.height}"
                else rep.id.ifEmpty { "未知分辨率" }
            )
            if (rep.bandwidth > 0) {
                parts.add(String.format(Locale.US, "%.2f Mbps", rep.bandwidth / 1_000_000.0))
            }
            if (rep.codecs.isNotEmpty()) parts.add(rep.codecs.take(24))
            labels.add(parts.joinToString(" · "))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("选择视频清晰度（DASH → MP4）")
            .setItems(labels.toTypedArray()) { _, which ->
                val chosen = if (which == 0) req.copy(dashVideoId = null)
                else req.copy(dashVideoId = variants[which - 1].id)
                enqueueVideo(chosen)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun enqueueVideo(req: VideoRequest) {
        VideoDownloadManager.enqueue(req)
        toast(getString(R.string.toast_video_download_started))
        showDownloadsSheet()
    }

    private fun showHlsVariantPicker(req: VideoRequest, variants: List<M3u8Variant>) {
        val labels = mutableListOf<String>()
        labels.add("自动（最高码率）")
        variants.forEach { v ->
            val parts = mutableListOf<String>()
            parts.add(v.resolution?.takeIf { it.isNotEmpty() } ?: "未知分辨率")
            if (v.bandwidth > 0) {
                parts.add(String.format(Locale.US, "%.2f Mbps", v.bandwidth / 1_000_000.0))
            }
            labels.add(parts.joinToString(" · "))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("选择视频清晰度（统一保存为 MP4）")
            .setItems(labels.toTypedArray()) { _, which ->
                val chosen = if (which == 0) req.copy(variantUri = null)
                else req.copy(variantUri = variants[which - 1].uri)
                enqueueVideo(chosen)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
                val ext = name.substringAfterLast('.', "").lowercase()

                // PDF → 应用内 PDF.js 阅读器（稳定副本按内容哈希命名，供标注/索引/进度复用）
                if (ext == "pdf") {
                    openPdfFromUri(uri, name)
                    return@Thread
                }

                val stamp = System.currentTimeMillis()
                val kind = LocalFileKind.of(name)
                val subDir = if (kind == LocalFileKind.TAB) "localfile" else "shared"
                val dir = File(cacheDir, subDir).apply { mkdirs() }
                val file = File(dir, "$stamp-$name")

                val input = contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
                input.use { src -> FileOutputStream(file).use { dst -> src.copyTo(dst) } }

                if (DocConverter.isConvertible(name)) {
                    // EPUB / DOCX / XLSX / PPTX / RTF / CSV / MOBI → 内置转换器渲染为 HTML
                    val result = DocConverter.convert(file, name)
                    val html = DocConverter.wrapHtml(result.title, result.bodyHtml)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            createTab(file.absolutePath, localFile = true, convertedHtml = html)
                        }
                    }
                } else if (kind == LocalFileKind.TAB) {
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

    /** 把 PDF 复制到 filesDir/pdfs/<sha256>.pdf 并打开应用内阅读器。 */
    private fun openPdfFromUri(uri: Uri, name: String) {
        val dir = File(filesDir, "pdfs").apply { mkdirs() }
        val tmp = File(dir, "incoming-${System.currentTimeMillis()}.tmp")
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val input = contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
        input.use { ins ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        val docId = md.digest().joinToString("") { "%02x".format(it) }.take(32)
        val dest = File(dir, "$docId.pdf")
        if (dest.exists()) {
            tmp.delete()
        } else if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        val title = name.substringBeforeLast('.').ifEmpty { "PDF" }
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                startActivity(Intent(this, PdfActivity::class.java).apply {
                    putExtra(PdfActivity.EXTRA_DOC_ID, docId)
                    putExtra(PdfActivity.EXTRA_FILE_PATH, dest.absolutePath)
                    putExtra(PdfActivity.EXTRA_TITLE, title)
                })
            }
        }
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
        flushReadingTime()
        readingHandler.removeCallbacks(readingTickRunnable)
        saveSession()
        super.onPause()
    }

    override fun onDestroy() {
        // 停掉下载面板的轮询（自排期闭包持有视图与 Activity 的引用）
        downloadsSheet?.dismiss()
        downloadsSheet = null
        readingHandler.removeCallbacksAndMessages(null)
        selectionHandler.removeCallbacksAndMessages(null)
        if (AgentHostHolder.host === this) AgentHostHolder.host = null
        runCatching { tts?.shutdown() }
        tts = null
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
            lastPageVideoTitles = list.flatMap { e -> e.sources.map { it.url to e.title } }.toMap()
            lastPageVideoTitlesWv = webView
        }
        // 有待消费的「下载视频」请求时立刻消费，不再让用户干等 500ms 兜底延时
        pendingVideoConsumer?.invoke()
        pendingVideoConsumer = null
    }

    override fun onPageStarted(webView: BrowserWebView, url: String) {
        // 导航即失效：旧页面的视频列表与嗅探结果清掉，避免新页面点「下载视频」点到上一页的
        clearPageVideos(webView)
        sniffedMedia.remove(webView)
        if (webView === active) {
            urlInput.setText(url)
            progress.visibility = View.VISIBLE
            progress.progress = 0
            btnReload.text = "✕"
            selectionHandler.removeCallbacks(hideSelectionRunnable)
            selectionBar.visibility = View.GONE
            lastSelectionText = ""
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
        // 阅读进度恢复：按上次记录的滚动比例回到原位置（等页面布局稳定后执行）
        val prog = reading.get(url)
        if (prog != null && prog.ratio > 0.005f) {
            webView.postDelayed({
                if (active === webView && webView.tabUrl == url) {
                    webView.scrollToRatio(prog.ratio)
                }
            }, 350)
        }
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

    override fun onSelectionReported(text: String, webView: BrowserWebView) {
        if (webView !== active) return
        showSelectionBar(text)
    }

    override fun onScrollReported(
        y: Float, scrollHeight: Float, viewportHeight: Float, webView: BrowserWebView
    ) {
        if (webView !== active) return
        val span = scrollHeight - viewportHeight
        if (span <= 4f) return
        val ratio = (y / span).coerceIn(0f, 1f)
        reading.updatePosition(webView.tabUrl, webView.tabTitle, ratio)
    }

    override fun onLookupWord(word: String, webView: BrowserWebView) {
        if (webView !== active) return
        lookupAndShowDictionary(word)
    }

    override fun onSniffedMedia(url: String, kind: String, webView: BrowserWebView) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https") return
        val set = sniffedMedia.getOrPut(webView) {
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
        }
        if (set.size < 120) set.add("$kind\n$url")
    }

    override fun onDownloadRequested(
        url: String, userAgent: String, contentDisposition: String, mimeType: String, contentLength: Long
    ) {
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType).ifEmpty { "download" }
        val mime = mimeType.ifEmpty { "application/octet-stream" }
        // ① 下载前询问保存位置 → 系统创建文档选择器
        if (settings.askWhereToSave) {
            pendingDownloadAsk = DownloadAsk(url, userAgent, mime, name)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime
                putExtra(Intent.EXTRA_TITLE, AppDownloadManager.safeName(name))
            }
            try {
                createDocLauncher.launch(intent)
            } catch (e: Exception) {
                pendingDownloadAsk = null
                AppDownloadManager.enqueue(this, url, userAgent, contentDisposition, mimeType)
                toast(getString(R.string.toast_download_started))
                showDownloadsSheet()
            }
            return
        }
        // ② 设置里指定了下载目录 → 在 SAF 树里创建文档并用自研下载写入
        val tree = settings.downloadDir
        if (tree.isNotEmpty()) {
            Thread {
                val dest = runCatching { createDocumentInTree(Uri.parse(tree), mime, name) }.getOrNull()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (dest != null) {
                        AppDownloadManager.enqueueToUri(this, url, userAgent, mime, name, dest)
                    } else {
                        // SAF 目录失效（用户删了目录/权限丢失）→ 回退系统下载
                        AppDownloadManager.enqueue(this, url, userAgent, contentDisposition, mimeType)
                    }
                    toast(getString(R.string.toast_download_started))
                    showDownloadsSheet()
                }
            }.start()
            return
        }
        // ③ 默认：系统 DownloadManager
        AppDownloadManager.enqueue(this, url, userAgent, contentDisposition, mimeType)
        toast(getString(R.string.toast_download_started))
        showDownloadsSheet()
    }

    private fun createDocumentInTree(treeUri: Uri, mime: String, name: String): Uri? {
        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDoc = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
        return DocumentsContract.createDocument(
            contentResolver, parentDoc, mime.ifEmpty { "application/octet-stream" },
            AppDownloadManager.safeName(name)
        )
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
            } else {
                // 页面菜单（非链接长按）：图片保存 + 刷新/查找/保存/分享
                if (result != null && result.type == WebView.HitTestResult.IMAGE_TYPE) {
                    val img = result.extra
                    if (!img.isNullOrEmpty()) {
                        menu?.setHeaderTitle(img)
                        menu?.add("保存图片")?.setOnMenuItemClickListener {
                            onDownloadRequested(img, BrowserWebView.CHROME_MOBILE_UA, "", "", -1)
                            true
                        }
                    }
                }
                menu?.add("刷新页面")?.setOnMenuItemClickListener {
                    (v as? BrowserWebView)?.reload(); true
                }
                menu?.add("在页面中查找")?.setOnMenuItemClickListener {
                    openFindBar(); true
                }
                menu?.add("保存页面")?.setOnMenuItemClickListener {
                    saveCurrentPage(); true
                }
                menu?.add("分享当前页")?.setOnMenuItemClickListener {
                    shareCurrent(); true
                }
            }
        }
    }

    // ---------------- AgentHost（智能体页面工具） ----------------
    override fun listTabs(): List<AgentTab> =
        tabs.mapIndexed { i, w -> AgentTab(i, w.tabTitle, w.tabUrl, w === active) }

    override fun activeTabUrl(): String? = active?.tabUrl

    override fun openTab(url: String): Boolean {
        if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url)) return false
        runOnUiThread { if (!isFinishing && !isDestroyed) createTab(url) }
        return true
    }

    private fun decodeJsString(raw: String?): String {
        if (raw == null) return ""
        return runCatching { JSONTokener(raw).nextValue() as? String ?: "" }.getOrDefault("")
    }

    /** 在后台线程调用：把 JS 放到 WebView 主线程执行并同步等待结果。 */
    private fun evalOnWebView(wv: BrowserWebView, js: String, timeoutSec: Long = 8): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val latch = CountDownLatch(1)
        var raw: String? = null
        runOnUiThread {
            try {
                wv.evaluateJavascript(js) { r ->
                    raw = r
                    latch.countDown()
                }
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        latch.await(timeoutSec, TimeUnit.SECONDS)
        return decodeJsString(raw)
    }

    override fun readTab(index: Int?, maxChars: Int): String? {
        val wv = if (index == null) active else tabs.getOrNull(index)
        if (wv == null) return null
        val js = "(function(){try{var t=document.body?document.body.innerText:'';" +
            "t=String(t||'').replace(/\\s+/g,' ').trim();" +
            "return JSON.stringify({url:location.href,title:document.title,text:t.slice(0,${maxChars.coerceIn(200, 30000)})});" +
            "}catch(e){return JSON.stringify({error:String(e)});}})()"
        val inner = evalOnWebView(wv, js) ?: return null
        val o = runCatching { JSONObject(inner) }.getOrNull() ?: return inner
        if (o.has("error")) return null
        val text = o.optString("text")
        return "标题：${o.optString("title")}\nURL：${o.optString("url")}\n\n$text"
    }

    override fun domSnapshot(index: Int?, selector: String?): String? {
        val wv = if (index == null) active else tabs.getOrNull(index)
        if (wv == null) return null
        val selJs = if (selector.isNullOrEmpty()) "null" else JSONObject.quote(selector)
        val js = "(function(){try{var sel=$selJs;var el=sel?document.querySelector(sel):(document.body||document.documentElement);" +
            "if(!el)return JSON.stringify({error:'not found'});" +
            "var h=String(el.outerHTML||el.innerText||'').slice(0,12000);" +
            "return JSON.stringify({url:location.href,title:document.title,html:h});" +
            "}catch(e){return JSON.stringify({error:String(e)});}})()"
        val inner = evalOnWebView(wv, js) ?: return null
        val o = runCatching { JSONObject(inner) }.getOrNull() ?: return inner
        if (o.has("error")) return "DOM 快照失败：${o.optString("error")}"
        return "URL：${o.optString("url")}\n标题：${o.optString("title")}\n\n${o.optString("html")}"
    }

    override fun screenshotTab(context: android.content.Context, index: Int?): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val wv = if (index == null) active else tabs.getOrNull(index)
        if (wv == null) return null
        val latch = CountDownLatch(1)
        var path: String? = null
        runOnUiThread {
            try {
                val w = wv.width
                val h = wv.height
                if (w > 0 && h > 0) {
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(bmp)
                    wv.draw(canvas)
                    val f = File(
                        AgentTools.artifactsDir(context),
                        "screenshot-${System.currentTimeMillis()}.png"
                    )
                    f.outputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
                    }
                    path = f.absolutePath
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(8, TimeUnit.SECONDS)
        return path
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
