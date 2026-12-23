package com.minibrowser.manager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 文档标注持久化（移植自 Electron 版 annotations.js 的存储约定）：
 * 每个文档一个 JSON 文件，落在应用 filesDir/Annotations/<docKey>.json。
 * 标注条目结构由前端 PDF 阅读器定义并原样保存：
 *   { id, type: highlight|underline|note|bookmark, page, text, offset, prefix, suffix, note, createdAt }
 */
object AnnotationsManager {

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "Annotations").apply { mkdirs() }

    private fun fileNameOf(docKey: String): String {
        val md = MessageDigest.getInstance("SHA-256").digest(docKey.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }.take(40) + ".json"
    }

    fun load(context: Context, docKey: String): String {
        val f = File(dir(context), fileNameOf(docKey))
        if (!f.exists()) return "[]"
        return try {
            val raw = f.readText(Charsets.UTF_8)
            // 校验是合法 JSON 数组，损坏则回落空数组
            val arr = JSONArray(raw)
            arr.toString()
        } catch (_: Exception) {
            "[]"
        }
    }

    fun save(context: Context, docKey: String, json: String): Boolean {
        return try {
            val arr = JSONArray(json) // 校验合法性
            val f = File(dir(context), fileNameOf(docKey))
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun summary(context: Context, docKey: String): JSONObject {
        val obj = JSONObject()
        val arr = runCatching { JSONArray(load(context, docKey)) }.getOrDefault(JSONArray())
        var highlights = 0; var underlines = 0; var notes = 0; var bookmarks = 0
        for (i in 0 until arr.length()) {
            when (arr.optJSONObject(i)?.optString("type")) {
                "highlight" -> highlights++
                "underline" -> underlines++
                "note" -> notes++
                "bookmark" -> bookmarks++
            }
        }
        obj.put("count", arr.length())
        obj.put("highlights", highlights)
        obj.put("underlines", underlines)
        obj.put("notes", notes)
        obj.put("bookmarks", bookmarks)
        return obj
    }
}
