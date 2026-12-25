package com.minibrowser.manager

import android.content.Context
import androidx.webkit.ProxyConfig as WebkitProxyConfig
import androidx.webkit.ProxyController
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executors

/**
 * 全局 HTTP 代理配置（对应桌面端把 session 代理注入 ffmpeg / 网络请求）。
 * 设置项保存为 "host:port"（空 = 直连）；同时应用到 WebView（ProxyController）与
 * 应用内 HttpURLConnection（HttpFetcher / Vimeo / 搜索 / 智能体）。
 */
object ProxyConfig {

    @Volatile private var proxyHost: String = ""
    @Volatile private var proxyPort: Int = 0

    fun refresh(context: Context) {
        val raw = SettingsManager.getInstance(context).proxy.trim()
        val hp = parse(raw)
        proxyHost = hp?.first ?: ""
        proxyPort = hp?.second ?: 0
        applyToWebView(context, raw)
    }

    private fun parse(raw: String): Pair<String, Int>? {
        val s = raw.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (s.isEmpty()) return null
        val idx = s.lastIndexOf(':')
        if (idx <= 0) return null
        val host = s.substring(0, idx).trim()
        val port = s.substring(idx + 1).toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }

    private fun applyToWebView(context: Context, raw: String) {
        runCatching {
            val controller = ProxyController.getInstance()
            if (raw.isBlank() || parse(raw) == null) {
                controller.clearProxyOverride(Executors.newSingleThreadExecutor()) {}
            } else {
                val cfg = WebkitProxyConfig.Builder()
                    .addProxyRule("http://${raw.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')}")
                    .build()
                controller.setProxyOverride(cfg, Executors.newSingleThreadExecutor()) {}
            }
        }
    }

    fun isEnabled(): Boolean = proxyHost.isNotEmpty() && proxyPort > 0

    fun proxy(): Proxy? =
        if (isEnabled()) Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort)) else null

    /** 用当前代理打开连接（未配置代理时等同 URL.openConnection）。 */
    fun open(url: String): HttpURLConnection {
        val p = proxy()
        val conn = if (p != null) URL(url).openConnection(p) else URL(url).openConnection()
        return conn as HttpURLConnection
    }
}
