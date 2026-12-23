package com.minibrowser.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.minibrowser.R
import com.minibrowser.manager.AnnotationsManager
import com.minibrowser.manager.BookIndexManager
import com.minibrowser.manager.ReadingProgressManager
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * 应用内 PDF 阅读器（基于 assets/pdfjs 中的 pdf.js + 阅读器扩展）。
 * 提供：翻页/缩放/查找/目录、标注（高亮/下划线/批注/书签）持久化、
 * 阅读进度记录与恢复、整书文本索引提取（供智能体 search_book 等工具）。
 *
 * 页面资源通过 WebViewClient.shouldInterceptRequest 提供：
 *   https://appassets.androidplatform.net/assets/pdfjs/...  → assets 文件
 *   https://appassets.androidplatform.net/pdfdata/<docId>    → 本地 PDF 字节
 */
@SuppressLint("SetJavaScriptEnabled")
class PdfActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var titleView: TextView

    private var docId: String = ""
    private var filePath: String = ""
    private var docTitle: String = "PDF"
    private var docUrl: String = ""

    private val reading by lazy { ReadingProgressManager.getInstance(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var lastTick = 0L
    private val tickRunnable = object : Runnable {
        override fun run() {
            flushReadingTime()
            handler.postDelayed(this, 10_000)
        }
    }

    // 整书索引累积（JS 逐页回调）
    private val indexLock = Any()
    private val indexPages = mutableListOf<String>()
    private var indexTotal = 0
    private var indexSaved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf)
        webView = findViewById(R.id.pdfWebView)
        titleView = findViewById(R.id.pdfTitle)

        docId = intent.getStringExtra(EXTRA_DOC_ID) ?: ""
        filePath = intent.getStringExtra(EXTRA_FILE_PATH) ?: ""
        docTitle = intent.getStringExtra(EXTRA_TITLE) ?: "PDF"
        if (docId.isEmpty() || filePath.isEmpty()) {
            finish()
            return
        }
        docUrl = Uri.fromFile(File(filePath)).toString()
        titleView.text = docTitle

        findViewById<Button>(R.id.pdfBack).setOnClickListener { finish() }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        webView.addJavascriptInterface(Bridge(), "MBBridge")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage): Boolean {
                Log.d("PdfActivity", "${msg.message()} (${msg.lineNumber()})")
                return true
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? = intercept(request.url)
        }

        val pageUrl = "https://appassets.androidplatform.net/assets/pdfjs/pdf-viewer.html" +
            "?doc=" + Uri.encode(docId) +
            "&url=" + Uri.encode(docUrl) +
            "&name=" + Uri.encode(docTitle)
        webView.loadUrl(pageUrl)
    }

    override fun onResume() {
        super.onResume()
        lastTick = SystemClock.elapsedRealtime()
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 10_000)
    }

    override fun onPause() {
        flushReadingTime()
        handler.removeCallbacks(tickRunnable)
        super.onPause()
    }

    private fun flushReadingTime() {
        val now = SystemClock.elapsedRealtime()
        if (lastTick > 0L) {
            val delta = (now - lastTick) / 1000L
            lastTick = now
            if (delta > 0L) reading.addReadingTime(docUrl, docTitle, delta)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    // ---------------- 资源拦截 ----------------
    private fun intercept(uri: Uri): WebResourceResponse? {
        if (uri.host != "appassets.androidplatform.net") return null
        val path = uri.path ?: return null
        return when {
            path.startsWith("/assets/pdfjs/") -> {
                val name = path.removePrefix("/assets/pdfjs/").trimStart('/')
                if (name.contains("..")) return null
                val mime = when {
                    name.endsWith(".html") -> "text/html"
                    name.endsWith(".js") -> "application/javascript"
                    name.endsWith(".css") -> "text/css"
                    else -> "application/octet-stream"
                }
                val stream = runCatching { assets.open("pdfjs/$name") }.getOrNull() ?: return null
                WebResourceResponse(mime, "utf-8", stream)
            }
            path.startsWith("/pdfdata/") -> {
                val stream = runCatching { FileInputStream(File(filePath)) }.getOrNull() ?: return null
                WebResourceResponse("application/pdf", null, stream)
            }
            else -> null
        }
    }

    // ---------------- JS 桥 ----------------
    inner class Bridge {
        @JavascriptInterface
        fun pdfGetAnnotations(): String = AnnotationsManager.load(applicationContext, docId)

        @JavascriptInterface
        fun pdfSaveAnnotations(json: String): Boolean =
            AnnotationsManager.save(applicationContext, docId, json)

        @JavascriptInterface
        fun pdfGetProgress(): String {
            val p = reading.get(docUrl)
            return JSONObject().apply {
                put("ratio", p?.ratio ?: 0.0)
                put("page", p?.page ?: 0)
            }.toString()
        }

        @JavascriptInterface
        fun pdfReportProgress(ratio: Double, page: Int) {
            reading.updatePosition(docUrl, docTitle, ratio.toFloat(), page)
        }

        @JavascriptInterface
        fun pdfHasIndex(): Boolean = BookIndexManager.hasIndex(applicationContext, docId)

        @JavascriptInterface
        fun pdfIndexPage(page: Int, text: String, total: Int) {
            synchronized(indexLock) {
                if (indexSaved) return
                indexTotal = total
                while (indexPages.size < page - 1) indexPages.add("")
                if (indexPages.size == page - 1) indexPages.add(text)
                else indexPages[page - 1] = text
            }
        }

        @JavascriptInterface
        fun pdfIndexDone(total: Int, outlineJson: String) {
            val pages: List<String>
            synchronized(indexLock) {
                if (indexSaved) return
                indexSaved = true
                pages = indexPages.toList()
            }
            Thread {
                runCatching {
                    BookIndexManager.saveIndex(
                        applicationContext, docId, docTitle, filePath, pages, outlineJson
                    )
                }.onFailure { Log.w("PdfActivity", "保存整书索引失败", it) }
            }.start()
        }
    }

    companion object {
        const val EXTRA_DOC_ID = "doc_id"
        const val EXTRA_FILE_PATH = "file_path"
        const val EXTRA_TITLE = "title"
    }
}
