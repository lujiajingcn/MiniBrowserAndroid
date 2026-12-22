package com.minibrowser.manager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 离线英汉词典（移植自 Electron 版 dictionary.js）。
 *
 * 词库：assets/ecdict-lite.json（ECDICT 高频词，约 1.8 万词 / 2.9MB）。
 * 约定与桌面端一致：
 *  ① 查询走 sw（stripWord：去非字母数字 + 小写），Running / take-off / don't 都能命中；
 *  ② translation 里的字面量 "\n" 转真换行；
 *  ③ 词形还原用 ECDICT exchange 字段反查（looked → look）；
 *  ④ 未命中返回前缀推荐（最多 8 个）。
 */
object DictionaryManager {

    private const val ASSET = "ecdict-lite.json"
    private const val MAX_WORD_LEN = 64
    private const val MAX_SUGGEST = 8
    private const val MAX_CACHE = 500
    private const val MAX_TRANSLATION_CHARS = 1200

    data class Entry(
        val word: String,
        val phonetic: String,
        val translation: String,
        val tags: List<String>
    )

    data class Result(
        val ok: Boolean,
        val query: String = "",
        val sw: String = "",
        val found: Boolean = false,
        val via: String = "none",
        val entries: List<Entry> = emptyList(),
        val suggestions: List<String> = emptyList(),
        val error: String = ""
    )

    private class RawEntry(val w: String, val s: String, val p: String, val t: String, val g: String, val x: String)

    private var bySw: Map<String, List<RawEntry>>? = null
    private var byLemma: Map<String, List<String>>? = null
    private var loadError = ""
    private val cache = object : LinkedHashMap<String, Result>(MAX_CACHE + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Result>?): Boolean =
            size > MAX_CACHE
    }

    /** strip-word：只保留字母数字并转小写。 */
    fun stripWord(s: String?): String =
        (s ?: "").replace(Regex("[^\\p{L}\\p{N}]"), "").lowercase(Locale.ROOT)

    /** 是否值得离线查词：单词（含连字符/撇号），不含空格、中文，长度合理。 */
    fun looksLikeWord(text: String?): Boolean {
        val t = (text ?: "").trim()
        if (t.isEmpty() || t.length > MAX_WORD_LEN) return false
        if (Regex("[\\s\\u4e00-\\u9fff]").containsMatchIn(t)) return false
        return Regex("[A-Za-z]").containsMatchIn(t)
    }

    private fun normalizeTranslation(t: String): String =
        t.replace("\\n", "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
            .take(MAX_TRANSLATION_CHARS)

    @Synchronized
    private fun ensureLoaded(context: Context): Boolean {
        if (bySw != null) return true
        if (loadError.isNotEmpty()) return false
        return try {
            val raw = context.applicationContext.assets.open(ASSET)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(raw)
            val words = root.optJSONArray("words") ?: JSONArray()
            val sw = HashMap<String, MutableList<RawEntry>>()
            val lemma = HashMap<String, MutableSet<String>>()
            for (i in 0 until words.length()) {
                val o = words.optJSONObject(i) ?: continue
                val w = o.optString("w")
                val s = o.optString("s").ifEmpty { stripWord(w) }
                if (w.isEmpty() || s.isEmpty()) continue
                val entry = RawEntry(
                    w = w,
                    s = s,
                    p = o.optString("p"),
                    t = o.optString("t"),
                    g = o.optString("g"),
                    x = o.optString("x")
                )
                sw.getOrPut(s) { mutableListOf() }.add(entry)
                val x = entry.x
                if (x.isNotEmpty()) {
                    for (token in x.split(Regex("[\\s/]+"))) {
                        val m = Regex("^[0-9dpsiert]:(.+)$").find(token) ?: continue
                        val form = stripWord(m.groupValues[1])
                        if (form.isEmpty() || form == s) continue
                        lemma.getOrPut(form) { mutableSetOf() }.add(s)
                    }
                }
            }
            bySw = sw
            byLemma = lemma.mapValues { it.value.toList() }
            true
        } catch (e: Exception) {
            loadError = e.message ?: e.toString()
            false
        }
    }

    /** 查词。应在后台线程调用（首次会解析 3MB 词库）。 */
    fun lookup(context: Context, rawWord: String?): Result {
        val word = (rawWord ?: "").trim()
        if (word.isEmpty() || word.length > MAX_WORD_LEN) {
            return Result(ok = false, error = "查询词为空或过长")
        }
        val ck = word.lowercase(Locale.ROOT)
        synchronized(cache) { cache[ck]?.let { return it } }
        if (!ensureLoaded(context)) {
            return Result(ok = false, error = "词库加载失败：$loadError")
        }
        val sw = stripWord(word)
        val map = bySw ?: return Result(ok = false, error = "词库加载失败")
        var via = "none"
        var hits = map[sw] ?: emptyList()
        if (hits.isEmpty()) {
            val lemmas = byLemma?.get(sw) ?: emptyList()
            if (lemmas.isNotEmpty()) {
                val acc = mutableListOf<RawEntry>()
                for (lm in lemmas) {
                    for (e in map[lm] ?: emptyList()) {
                        if (acc.none { it.w == e.w }) acc.add(e)
                    }
                }
                hits = acc
                if (hits.isNotEmpty()) via = "lemma"
            }
        } else {
            via = "exact"
        }
        val suggestions = mutableListOf<String>()
        if (hits.isEmpty() && sw.length >= 3) {
            for ((key, list) in map) {
                if (key.startsWith(sw) && suggestions.size < MAX_SUGGEST) {
                    list.firstOrNull()?.let { suggestions.add(it.w) }
                }
            }
        }
        val result = Result(
            ok = true,
            query = word,
            sw = sw,
            found = hits.isNotEmpty(),
            via = via,
            entries = hits.take(5).map {
                Entry(
                    word = it.w,
                    phonetic = it.p,
                    translation = normalizeTranslation(it.t),
                    tags = if (it.g.isEmpty()) emptyList() else it.g.split(",")
                )
            },
            suggestions = suggestions
        )
        synchronized(cache) { cache[ck] = result }
        return result
    }
}
