package com.minibrowser.download

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Vimeo 播放器 config 解析（对应 Electron 版 video-vimeo.js）。
 * 从 vimeo.com/<id> 或 player.vimeo.com/video/<id> 取 video id，请求 /config，
 * 解析 HLS / DASH / progressive 地址（下载管线统一产出 MP4）。
 */
object VimeoResolver {

    data class Source(val url: String, val kind: String)

    fun isVimeoUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "vimeo.com" || host.endsWith(".vimeo.com")
    }

    fun resolve(pageUrl: String, request: VideoRequest): List<Source> {
        val id = extractVideoId(pageUrl, request) ?: return emptyList()
        val configUrl = "https://player.vimeo.com/video/$id/config"
        val configReq = request.copy(url = configUrl, kind = SourceKind.OTHER)
        val text = HttpFetcher.getText(configUrl, configReq, attempts = 2)
        val root = JSONObject(text)
        val reqObj = root.optJSONObject("request")
        val files = reqObj?.optJSONObject("files") ?: root.optJSONObject("files") ?: return emptyList()
        val out = mutableListOf<Source>()
        fun add(url: String?, kind: String) {
            if (!url.isNullOrBlank() && out.none { it.url == url }) out.add(Source(url, kind))
        }
        // HLS
        files.optJSONObject("hls")?.optJSONObject("cdns")?.let { cdns ->
            val preferred = cdns.optString("default_cdn")
            val orderedKeys = mutableListOf<String>()
            if (preferred.isNotEmpty()) orderedKeys.add(preferred)
            cdns.keys().forEach { k -> if (!orderedKeys.contains(k)) orderedKeys.add(k) }
            orderedKeys.forEach { k ->
                val o = cdns.optJSONObject(k) ?: return@forEach
                add(o.optString("url"), "hls")
            }
        }
        // DASH
        files.optJSONObject("dash")?.optJSONObject("cdns")?.let { cdns ->
            val preferred = cdns.optString("default_cdn")
            val orderedKeys = mutableListOf<String>()
            if (preferred.isNotEmpty()) orderedKeys.add(preferred)
            cdns.keys().forEach { k -> if (!orderedKeys.contains(k)) orderedKeys.add(k) }
            orderedKeys.forEach { k ->
                val o = cdns.optJSONObject(k) ?: return@forEach
                add(o.optString("url"), "dash")
            }
        }
        // progressive mp4
        val progressive = files.optJSONArray("progressive")
        if (progressive != null) {
            for (i in 0 until progressive.length()) {
                val o = progressive.optJSONObject(i) ?: continue
                add(o.optString("url"), "mp4")
            }
        }
        return out
    }

    private fun extractVideoId(pageUrl: String, request: VideoRequest): String? {
        Regex("vimeo\\.com/(?:video/)?(\\d+)", RegexOption.IGNORE_CASE).find(pageUrl)?.let {
            return it.groupValues[1]
        }
        // 页面 HTML 里可能嵌了播放器 iframe
        val html = runCatching { HttpFetcher.getText(pageUrl, request, attempts = 1) }.getOrNull() ?: return null
        Regex("player\\.vimeo\\.com/video/(\\d+)", RegexOption.IGNORE_CASE).find(html)?.let {
            return it.groupValues[1]
        }
        Regex("data-vimeo-id=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE).find(html)?.let {
            return it.groupValues[1]
        }
        return null
    }
}
