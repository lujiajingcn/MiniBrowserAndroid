package com.minibrowser.manager

import android.content.Context
import android.content.SharedPreferences
import com.minibrowser.model.HistoryEntry
import org.json.JSONArray
import org.json.JSONObject

/**
 * 历史记录管理：url、标题、时间戳列表，最多保留 200 条（对应 Electron 版 addHistory）。
 */
class HistoryManager private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("mb_settings", Context.MODE_PRIVATE)

    private var cache: MutableList<HistoryEntry> = load()

    private fun load(): MutableList<HistoryEntry> {
        val raw = prefs.getString("mb_history", null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<HistoryEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(HistoryEntry(o.getString("url"), o.optString("title", ""), o.optLong("time", 0L)))
            }
            out
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun persist() {
        val arr = JSONArray()
        cache.forEach {
            arr.put(JSONObject().put("url", it.url).put("title", it.title).put("time", it.time))
        }
        prefs.edit().putString("mb_history", arr.toString()).apply()
    }

    fun add(url: String, title: String) {
        if (!Regex("^https?:", RegexOption.IGNORE_CASE).containsMatchIn(url)) return
        cache.removeAll { it.url == url }
        cache.add(0, HistoryEntry(url, title))
        // 注意：subList 返回的是原 list 的视图，后续再 add 会作用到被截断的视图上，
        // 这里必须拷贝成一个独立列表。
        if (cache.size > MAX_ENTRIES) cache = cache.take(MAX_ENTRIES).toMutableList()
        persist()
    }

    fun getAll(): List<HistoryEntry> = cache.toList()

    fun clear() {
        cache.clear()
        prefs.edit().remove("mb_history").apply()
    }

    companion object {
        private const val MAX_ENTRIES = 200

        @Volatile
        private var instance: HistoryManager? = null

        fun getInstance(context: Context): HistoryManager =
            instance ?: synchronized(this) {
                instance ?: HistoryManager(context.applicationContext).also { instance = it }
            }
    }
}
