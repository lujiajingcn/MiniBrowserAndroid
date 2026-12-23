package com.minibrowser.manager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 整书全文索引（移植自 Electron 版 book-index.js 的核心能力）。
 *
 * PDF 阅读器把每页文本提取后交给这里，按文档落盘为 JSON：
 *   { docId, title, filePath, totalPages, indexedAt, pages: [page1Text, ...], outline: [{title,page,depth}] }
 * 提供三个只读查询给智能体工具：
 *   search_book / read_book_pages / book_outline
 */
object BookIndexManager {

    private const val MAX_PAGES = 5000
    private const val MAX_PAGE_CHARS = 200_000
    private const val MAX_INDEX_CHARS = 8_000_000
    private const val MAX_QUERY_LEN = 100
    private const val MAX_RESULTS = 8
    private const val SNIPPET_CHARS = 180

    data class SearchHit(val page: Int, val snippet: String)

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "BookIndex").apply { mkdirs() }

    private fun fileNameOf(docId: String): String {
        val md = MessageDigest.getInstance("SHA-256").digest(docId.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }.take(40) + ".json"
    }

    private fun fileOf(context: Context, docId: String): File = File(dir(context), fileNameOf(docId))

    fun hasIndex(context: Context, docId: String): Boolean {
        val f = fileOf(context, docId)
        return f.exists() && f.length() > 8
    }

    /** 保存索引（pages 下标 0 对应第 1 页；outline JSON 字符串可为空）。 */
    fun saveIndex(
        context: Context,
        docId: String,
        title: String,
        filePath: String,
        pages: List<String>,
        outlineJson: String
    ): Boolean {
        return try {
            val arr = JSONArray()
            var totalChars = 0
            for (i in 0 until minOf(pages.size, MAX_PAGES)) {
                var t = pages[i].take(MAX_PAGE_CHARS)
                if (totalChars + t.length > MAX_INDEX_CHARS) t = ""
                totalChars += t.length
                arr.put(t)
            }
            val outline = runCatching { JSONArray(outlineJson) }.getOrDefault(JSONArray())
            val obj = JSONObject().apply {
                put("version", 1)
                put("docId", docId)
                put("title", title.take(300))
                put("filePath", filePath)
                put("totalPages", pages.size)
                put("indexedAt", System.currentTimeMillis())
                put("pages", arr)
                put("outline", outline)
            }
            val f = fileOf(context, docId)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(obj.toString(), Charsets.UTF_8)
                tmp.delete()
            }
            setCurrentDoc(context, docId, title, filePath)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun load(context: Context, docId: String): JSONObject? {
        return try {
            val f = fileOf(context, docId)
            if (!f.exists()) return null
            JSONObject(f.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    // ---------------- 当前文档（供智能体工具定位当前本地书） ----------------
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("mb_book_index", Context.MODE_PRIVATE)

    fun setCurrentDoc(context: Context, docId: String, title: String, filePath: String) {
        prefs(context).edit()
            .putString("docId", docId)
            .putString("title", title)
            .putString("filePath", filePath)
            .apply()
    }

    fun currentDoc(context: Context): Triple<String, String, String>? {
        val p = prefs(context)
        val id = p.getString("docId", "") ?: ""
        if (id.isEmpty()) return null
        return Triple(id, p.getString("title", "") ?: "", p.getString("filePath", "") ?: "")
    }

    fun status(context: Context, docId: String): JSONObject {
        val o = load(context, docId)
        return JSONObject().apply {
            put("ok", o != null)
            put("docId", docId)
            if (o != null) {
                put("title", o.optString("title"))
                put("totalPages", o.optInt("totalPages"))
                put("indexedAt", o.optLong("indexedAt"))
            }
        }
    }

    fun totalPages(context: Context, docId: String): Int =
        load(context, docId)?.optInt("totalPages") ?: 0

    fun searchBook(context: Context, docId: String, rawQuery: String, limit: Int = MAX_RESULTS): JSONObject {
        val query = rawQuery.trim().take(MAX_QUERY_LEN)
        if (query.isEmpty()) return JSONObject().put("ok", false).put("error", "查询词为空")
        val o = load(context, docId) ?: return JSONObject().put("ok", false).put("error", "未找到该书的索引")
        val pages = o.optJSONArray("pages") ?: JSONArray()
        val hits = mutableListOf<SearchHit>()
        val needle = query.lowercase()
        val compactNeedle = needle.replace(Regex("\\s+"), "")
        for (i in 0 until pages.length()) {
            if (hits.size >= limit.coerceIn(1, 20)) break
            val text = pages.optString(i)
            if (text.isEmpty()) continue
            var at = text.lowercase().indexOf(needle)
            var matchedLen = query.length
            if (at < 0 && compactNeedle.isNotEmpty()) {
                val flat = text.lowercase().replace(Regex("\\s+"), "")
                val flatAt = flat.indexOf(compactNeedle)
                if (flatAt >= 0) {
                    // 松散匹配：直接把整页前段作为摘要
                    at = 0
                    matchedLen = 0
                }
            }
            if (at >= 0) {
                val from = maxOf(0, at - SNIPPET_CHARS / 3)
                val to = minOf(text.length, at + maxOf(matchedLen, 1) + SNIPPET_CHARS)
                val snippet = text.substring(from, to).replace(Regex("\\s+"), " ").trim()
                hits.add(SearchHit(i + 1, snippet))
            }
        }
        val arr = JSONArray()
        hits.forEach { arr.put(JSONObject().put("page", it.page).put("snippet", it.snippet)) }
        return JSONObject().apply {
            put("ok", true)
            put("query", query)
            put("totalPages", pages.length())
            put("hits", arr)
        }
    }

    fun readPages(context: Context, docId: String, fromPage: Int, toPage: Int, maxChars: Int = 20000): JSONObject {
        val o = load(context, docId) ?: return JSONObject().put("ok", false).put("error", "未找到该书的索引")
        val pages = o.optJSONArray("pages") ?: JSONArray()
        val total = pages.length()
        val from = fromPage.coerceIn(1, maxOf(1, total))
        val to = toPage.coerceIn(from, maxOf(from, total))
        val sb = StringBuilder()
        var endPage = from - 1
        for (p in from..to) {
            val text = pages.optString(p - 1)
            val header = "\n\n--- 第 $p 页 ---\n"
            if (sb.length + header.length + text.length > maxChars) {
                val room = maxChars - sb.length - header.length
                if (room > 0) {
                    sb.append(header).append(text.take(room))
                    endPage = p
                }
                break
            }
            sb.append(header).append(text)
            endPage = p
        }
        return JSONObject().apply {
            put("ok", true)
            put("totalPages", total)
            put("from", from)
            put("to", endPage.coerceAtLeast(from))
            put("truncated", endPage < to)
            put("text", sb.toString().trim())
        }
    }

    fun outline(context: Context, docId: String): JSONObject {
        val o = load(context, docId) ?: return JSONObject().put("ok", false).put("error", "未找到该书的索引")
        val arr = o.optJSONArray("outline") ?: JSONArray()
        return JSONObject().apply {
            put("ok", true)
            put("totalPages", o.optInt("totalPages"))
            put("outline", arr)
        }
    }
}
