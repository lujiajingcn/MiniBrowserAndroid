package com.minibrowser.web

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

/**
 * 页面 -> 应用 的桥（对应 Electron 的 ipcRenderer.sendToHost）。
 *
 * 重要：`@JavascriptInterface` 方法运行在 WebView 的**后台线程**（chromium 的
 * JavaBridge HandlerThread），不在主线程。任何涉及 View 操作（如新建标签页 =
 * new WebView）的回调若不切回主线程，会直接抛
 * `IllegalStateException: Calling View methods on another thread than the UI thread`。
 * 因此这里统一 post 到主线程再回调宿主，宿主无需各自处理线程切换。
 */
class MiniBrowserJsBridge(
    private val onOpenLink: (String) -> Unit,
    private val onVideos: (String) -> Unit,
    private val onSelection: (String) -> Unit = {},
    private val onScroll: (Float, Float, Float) -> Unit = { _, _, _ -> },
    private val onLookupWord: (String) -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun runOnUi(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post {
                // 页面可能已销毁/宿主已解绑，避免异常冒泡到 JS 侧导致页面报错
                runCatching { action() }
            }
        }
    }

    @JavascriptInterface
    fun openLink(url: String) {
        runOnUi { onOpenLink(url) }
    }

    @JavascriptInterface
    fun reportVideos(json: String) {
        runOnUi { onVideos(json) }
    }

    /** 页面选区变化上报（划词浮动条 / 查词 / 文字收藏）。 */
    @JavascriptInterface
    fun reportSelection(text: String) {
        runOnUi { onSelection(text) }
    }

    /** 页面滚动位置上报（阅读进度）。 */
    @JavascriptInterface
    fun reportScroll(y: Float, scrollHeight: Float, viewportHeight: Float) {
        runOnUi { onScroll(y, scrollHeight, viewportHeight) }
    }

    /** 点读取词上报。 */
    @JavascriptInterface
    fun lookupWord(word: String) {
        runOnUi { onLookupWord(word) }
    }
}
