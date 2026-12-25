package com.minibrowser.manager

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 阅读进度（移植自 Electron 版 reading-progress.js 的核心记录能力）。
 *
 * 按页面 URL 记录：标题、滚动比例（0..1）、滚动像素、累计阅读秒数、更新时间。
 * 页面加载完成后按滚动比例恢复位置；滚动时持续上报更新；前台驻留期间累计阅读时长。
 */
class ReadingProgressManager private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("mb_reading_progress", Context.MODE_PRIVATE)

    data class Progress(
        val url: String,
        val title: String,
        val ratio: Float,
        val scrollY: Int,
        val readSeconds: Long,
        val updatedAt: Long,
        val page: Int = 0
    )

    private val records: MutableMap<String, Progress> = load()

    private fun load(): MutableMap<String, Progress> {
        val map = mutableMapOf<String, Progress>()
        try {
            val raw = prefs.getString(KEY_ALL, null) ?: return map
            val obj = JSONObject(raw)
            for (key in obj.keys()) {
                val o = obj.optJSONObject(key) ?: continue
                map[key] = Progress(
                    url = key,
                    title = o.optString("title"),
                    ratio = o.optDouble("ratio", 0.0).toFloat(),
                    scrollY = o.optInt("scrollY", 0),
                    readSeconds = o.optLong("readSeconds", 0L),
                    updatedAt = o.optLong("updatedAt", 0L),
                    page = o.optInt("page", 0)
                )
            }
        } catch (_: Exception) {
        }
        return map
    }

    @Synchronized
    private fun persist() {
        val obj = JSONObject()
        records.forEach { (url, p) ->
            obj.put(url, JSONObject().apply {
                put("title", p.title)
                put("ratio", p.ratio.toDouble())
                put("scrollY", p.scrollY)
                put("readSeconds", p.readSeconds)
                put("updatedAt", p.updatedAt)
                put("page", p.page)
            })
        }
        prefs.edit().putString(KEY_ALL, obj.toString()).apply()
    }

    @Synchronized
    fun get(url: String): Progress? {
        if (!isRecordable(url)) return null
        return records[url]
    }

    /** 更新滚动位置（ratio 由页面 scrollY / (scrollHeight - viewportHeight) 换算）。 */
    @Synchronized
    fun updatePosition(url: String, title: String, ratio: Float, page: Int = 0) {
        if (!isRecordable(url)) return
        val old = records[url]
        val r = ratio.coerceIn(0f, 1f)
        records[url] = Progress(
            url = url,
            title = title.ifEmpty { old?.title ?: "" },
            ratio = r,
            scrollY = 0,
            readSeconds = old?.readSeconds ?: 0L,
            updatedAt = System.currentTimeMillis(),
            page = if (page > 0) page else (old?.page ?: 0)
        )
        persist()
    }

    /** 累计阅读时长（秒）。 */
    @Synchronized
    fun addReadingTime(url: String, title: String, seconds: Long) {
        if (!isRecordable(url) || seconds <= 0L) return
        val old = records[url]
        records[url] = Progress(
            url = url,
            title = title.ifEmpty { old?.title ?: "" },
            ratio = old?.ratio ?: 0f,
            scrollY = old?.scrollY ?: 0,
            readSeconds = (old?.readSeconds ?: 0L) + seconds,
            updatedAt = System.currentTimeMillis(),
            page = old?.page ?: 0
        )
        persist()
    }

    fun all(): List<Progress> = synchronized(this) {
        records.values.sortedByDescending { it.updatedAt }
    }

    @Synchronized
    fun clear() {
        records.clear()
        prefs.edit().remove(KEY_ALL).apply()
    }

    private fun isRecordable(url: String): Boolean =
        url.startsWith("http://", true) || url.startsWith("https://", true) ||
            url.startsWith("file://", true) || url.startsWith("content://", true)

    companion object {
        private const val KEY_ALL = "progress"

        @Volatile
        private var instance: ReadingProgressManager? = null

        fun getInstance(context: Context): ReadingProgressManager =
            instance ?: synchronized(this) {
                instance ?: ReadingProgressManager(context.applicationContext).also { instance = it }
            }
    }
}
