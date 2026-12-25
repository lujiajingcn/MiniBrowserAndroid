package com.minibrowser.manager

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文字收藏（移植自 Electron 版 text-clips.js）。
 *
 * 每条选中文字存成独立的 JSON 文件（与桌面端同结构：type/text/url/title/savedAt），
 * 落在应用专属目录 files/TextClips 下；列表只返回预览，正文按需读取。
 */
object TextClipManager {

    const val MAX_TEXT_LEN = 200000

    data class ClipSummary(
        val file: File,
        val name: String,
        val preview: String,
        val url: String,
        val title: String,
        val savedAt: String,
        val mtime: Long,
        val size: Long
    )

    data class ClipDetail(
        val name: String,
        val text: String,
        val url: String,
        val title: String,
        val savedAt: String
    )

    fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "TextClips").apply { mkdirs() }

    private fun safeFilePart(s: String, maxLen: Int): String {
        var out = (s).replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), " ")
            .replace(Regex("[\\u0000-\\u001f]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (out.length > maxLen) out = out.take(maxLen)
        return out.ifEmpty { "clip" }
    }

    private fun clipFileName(title: String, now: Date, seq: Int): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
        return "$stamp-$seq-${safeFilePart(title, 30)}.json"
    }

    /** 保存一条文字收藏；返回 null 表示成功，否则返回错误信息。 */
    @Synchronized
    fun save(context: Context, text: String, url: String, title: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return "没有选中的文字"
        if (t.length > MAX_TEXT_LEN) return "选中文字过长（上限 $MAX_TEXT_LEN 字）"
        val d = dir(context)
        val now = Date()
        var seq = 0
        var file = File(d, clipFileName(title.ifEmpty { t.take(30) }, now, seq))
        while (file.exists()) {
            seq++
            file = File(d, clipFileName(title.ifEmpty { t.take(30) }, now, seq))
        }
        return try {
            val rec = JSONObject().apply {
                put("type", "text-clip")
                put("text", t)
                put("url", url)
                put("title", title)
                put("savedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(now))
            }
            file.writeText(rec.toString(2), Charsets.UTF_8)
            null
        } catch (e: Exception) {
            "写入失败：${e.message ?: e}"
        }
    }

    fun list(context: Context): List<ClipSummary> {
        val d = dir(context)
        val out = mutableListOf<ClipSummary>()
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) }
            ?: return emptyList()
        for (f in files) {
            if (f.length() <= 0L) continue
            try {
                val o = JSONObject(f.readText(Charsets.UTF_8))
                val text = o.optString("text")
                if (text.isEmpty()) continue
                val flat = text.replace(Regex("\\s+"), " ").trim()
                out.add(
                    ClipSummary(
                        file = f,
                        name = f.name,
                        preview = flat.take(140) + if (flat.length > 140) "…" else "",
                        url = o.optString("url"),
                        title = o.optString("title"),
                        savedAt = o.optString("savedAt"),
                        mtime = f.lastModified(),
                        size = f.length()
                    )
                )
            } catch (_: Exception) {
                // 损坏/非本模块生成的 JSON 不列入
            }
        }
        return out.sortedByDescending { it.mtime }
    }

    /** 读取单条完整正文；只接受 TextClips 目录下的 .json 文件。 */
    fun read(context: Context, file: File): ClipDetail? {
        val d = dir(context).canonicalFile
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (target.parentFile != d) return null
        if (!target.name.endsWith(".json", ignoreCase = true)) return null
        return try {
            val o = JSONObject(target.readText(Charsets.UTF_8))
            val text = o.optString("text")
            if (text.isEmpty()) return null
            ClipDetail(
                name = target.name,
                text = text,
                url = o.optString("url"),
                title = o.optString("title"),
                savedAt = o.optString("savedAt")
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 删除单条收藏（仅允许 TextClips 目录内的 .json）。 */
    fun delete(context: Context, file: File): Boolean {
        val d = dir(context).canonicalFile
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return false
        if (target.parentFile != d) return false
        if (!target.name.endsWith(".json", ignoreCase = true)) return false
        return target.delete()
    }

    fun formatTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
}
