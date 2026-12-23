package com.minibrowser.manager

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 全局设置（对应 Electron 版 mb_settings + 主进程 settings.json 的合并）。
 * 通过 SharedPreferences 持久化；读取时与默认值合并，避免旧数据缺字段。
 */
class SettingsManager private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("mb_settings", Context.MODE_PRIVATE)

    var theme: String
        get() = prefs.getString(KEY_THEME, "system") ?: "system"
        set(value) = prefs.edit().putString(KEY_THEME, value).apply()

    var homeUrl: String
        get() = prefs.getString(KEY_HOME, DEFAULT_HOME) ?: DEFAULT_HOME
        set(value) = prefs.edit().putString(KEY_HOME, normalizeHome(value)).apply()

    var searchEngine: String
        get() = prefs.getString(KEY_ENGINE, "bing") ?: "bing"
        set(value) = prefs.edit().putString(KEY_ENGINE, value).apply()

    var restoreSession: Boolean
        get() = prefs.getBoolean(KEY_RESTORE, true)
        set(value) = prefs.edit().putBoolean(KEY_RESTORE, value).apply()

    var openLinksInNewTab: Boolean
        get() = prefs.getBoolean(KEY_NEW_TAB, true)
        set(value) = prefs.edit().putBoolean(KEY_NEW_TAB, value).apply()

    var downloadDir: String
        get() = prefs.getString(KEY_DL_DIR, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DL_DIR, value).apply()

    var askWhereToSave: Boolean
        get() = prefs.getBoolean(KEY_ASK_SAVE, false)
        set(value) = prefs.edit().putBoolean(KEY_ASK_SAVE, value).apply()

    /** 去粗体（全局开关，对应桌面端 debold）。 */
    var debold: Boolean
        get() = prefs.getBoolean(KEY_DEBOLD, false)
        set(value) = prefs.edit().putBoolean(KEY_DEBOLD, value).apply()

    /** 黑白模式（全局开关，对应桌面端 grayscale）。 */
    var grayscale: Boolean
        get() = prefs.getBoolean(KEY_GRAYSCALE, false)
        set(value) = prefs.edit().putBoolean(KEY_GRAYSCALE, value).apply()

    /** 点读模式（全局开关，对应桌面端 point-read）。 */
    var pointRead: Boolean
        get() = prefs.getBoolean(KEY_POINT_READ, false)
        set(value) = prefs.edit().putBoolean(KEY_POINT_READ, value).apply()

    /** HTTP 代理（host:port，空 = 直连）。 */
    var proxy: String
        get() = prefs.getString(KEY_PROXY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PROXY, value.trim()).apply()

    /** 站点域名 -> 文本缩放百分比（按站点记忆缩放，对应 Electron 的 zoomLevels）。 */
    private var zoomLevels: MutableMap<String, Int> = run {
        val raw = prefs.getString(KEY_ZOOM, null)
        val map = mutableMapOf<String, Int>()
        if (!raw.isNullOrEmpty()) {
            try {
                val obj = JSONObject(raw)
                obj.keys().forEach { map[it] = obj.getInt(it) }
            } catch (_: Exception) {
                // 损坏则忽略
            }
        }
        map
    }

    fun getZoom(host: String?): Int? = if (host.isNullOrEmpty()) null else zoomLevels[host]

    fun setZoom(host: String?, percent: Int?) {
        if (host.isNullOrEmpty()) return
        if (percent == null || percent == 100) zoomLevels.remove(host)
        else zoomLevels[host] = percent
        val obj = JSONObject()
        zoomLevels.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_ZOOM, obj.toString()).apply()
    }

    fun searchUrl(): String = SEARCH_ENGINES[searchEngine] ?: SEARCH_ENGINES["bing"]!!

    fun clearHistory() = prefs.edit().remove("mb_history").apply()
    fun clearBookmarks() = prefs.edit().remove(KEY_BOOKMARKS).apply()
    fun clearAll() {
        prefs.edit()
            .remove("mb_history")
            .remove(KEY_BOOKMARKS)
            .remove(KEY_TABS)
            .apply()
    }

    // 标签会话（url 列表）持久化，用于「恢复上次会话」
    fun saveTabs(urls: List<String>) =
        prefs.edit().putString(KEY_TABS, JSONObject().put("tabs", org.json.JSONArray(urls)).toString()).apply()

    fun loadTabs(): List<String> {
        val raw = prefs.getString(KEY_TABS, null) ?: return emptyList()
        return try {
            val arr = JSONObject(raw).getJSONArray("tabs")
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) out.add(arr.getString(i))
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearTabs() = prefs.edit().remove(KEY_TABS).apply()

    companion object {
        private const val KEY_THEME = "theme"
        private const val KEY_HOME = "homeUrl"
        private const val KEY_ENGINE = "searchEngine"
        private const val KEY_RESTORE = "restoreSession"
        private const val KEY_NEW_TAB = "openLinksInNewTab"
        private const val KEY_DL_DIR = "downloadDir"
        private const val KEY_ASK_SAVE = "askWhereToSave"
        private const val KEY_ZOOM = "zoomLevels"
        private const val KEY_DEBOLD = "debold"
        private const val KEY_GRAYSCALE = "grayscale"
        private const val KEY_POINT_READ = "pointRead"
        private const val KEY_PROXY = "proxy"
        private const val KEY_BOOKMARKS = "mb_bookmarks"
        private const val KEY_TABS = "mb_tabs"

        const val DEFAULT_HOME = "https://www.example.com"

        val SEARCH_ENGINES = mapOf(
            "bing" to "https://www.bing.com/search?q=",
            "google" to "https://www.google.com/search?q=",
            "baidu" to "https://www.baidu.com/s?wd="
        )

        @Volatile
        private var instance: SettingsManager? = null

        fun getInstance(context: Context): SettingsManager =
            instance ?: synchronized(this) {
                instance ?: SettingsManager(context.applicationContext).also { instance = it }
            }
    }
}

/** 主页地址补全协议，容错用户只输入域名（对应 Electron normalizeHomeUrl）。 */
fun normalizeHome(value: String): String {
    val t = value.trim()
    if (t.isEmpty()) return SettingsManager.DEFAULT_HOME
    if (Regex("^(https?://|about:|file:)").containsMatchIn(t)) return t
    return "https://$t"
}
