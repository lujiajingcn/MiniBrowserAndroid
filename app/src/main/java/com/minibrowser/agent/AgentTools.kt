package com.minibrowser.agent

import android.content.Context
import android.net.Uri
import com.minibrowser.manager.BookIndexManager
import com.minibrowser.manager.ProxyConfig
import com.minibrowser.manager.ReadingProgressManager
import com.minibrowser.manager.TextClipManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale

/**
 * 智能体工具：OpenAI function tools 定义 + 本地执行。
 * 对应桌面端 agent-core.js / agent-tools-core.js 的工具集（按 Android 能力裁剪）：
 *  - 页面：list_tabs / read_current_page / read_tab / open_tab / dom_snapshot / screenshot_tab
 *  - 搜索：search_web
 *  - 工作区文件：list_dir / read_file / write_file / edit_file / grep_workspace
 *  - 阅读：save_text_clip / search_book / read_book_pages / book_outline
 *  - 技能：list_skills / load_skill
 */
object AgentTools {

    private const val MAX_READ_BYTES = 1_000_000
    private const val MAX_WRITE_CHARS = 200_000
    private const val MAX_LIST_ENTRIES = 200
    private const val MAX_RESULT_CHARS = 16_000

    fun workspaceDir(context: Context): File =
        File(context.applicationContext.filesDir, "agent_workspace").apply { mkdirs() }

    fun artifactsDir(context: Context): File =
        File(context.applicationContext.filesDir, "agent_artifacts").apply { mkdirs() }

    fun skillsDir(context: Context): File =
        File(context.applicationContext.filesDir, "AgentSkills").apply { mkdirs() }

    // ---------------- 技能 ----------------
    data class Skill(val id: String, val name: String, val description: String, val body: String)

    private fun parseSkill(id: String, raw: String): Skill {
        var name = id
        var desc = ""
        var body = raw
        if (raw.startsWith("---")) {
            val end = raw.indexOf("\n---", 3)
            if (end > 0) {
                val front = raw.substring(3, end).trim()
                body = raw.substring(end + 4).trim()
                front.lineSequence().forEach { line ->
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase()
                        val v = line.substring(idx + 1).trim()
                        if (k == "name") name = v
                        if (k == "description") desc = v
                    }
                }
            }
        }
        return Skill(id, name, desc, body)
    }

    private var builtinSkillsCache: List<Skill>? = null

    private fun builtinSkills(context: Context): List<Skill> {
        builtinSkillsCache?.let { return it }
        val out = mutableListOf<Skill>()
        runCatching {
            context.assets.list("skills")?.forEach { fn ->
                if (fn.endsWith(".md", true)) {
                    val id = fn.removeSuffix(".md")
                    val raw = context.assets.open("skills/$fn").bufferedReader(Charsets.UTF_8).use { it.readText() }
                    out.add(parseSkill(id, raw))
                }
            }
        }
        builtinSkillsCache = out
        return out
    }

    fun loadSkills(context: Context): List<Skill> {
        val out = mutableListOf<Skill>()
        builtinSkills(context).forEach { out.add(it) }
        val dir = skillsDir(context)
        dir.listFiles()?.forEach { d ->
            if (d.isDirectory) {
                val md = File(d, "SKILL.md")
                if (md.exists() && md.length() < 200_000) {
                    runCatching {
                        out.add(parseSkill(d.name, md.readText(Charsets.UTF_8)))
                    }
                }
            }
        }
        return out
    }

    fun skillsSummary(context: Context): String {
        val list = loadSkills(context)
        if (list.isEmpty()) return "（当前没有可用技能）"
        return list.joinToString("\n") { "- ${it.id}: ${it.name} — ${it.description}" }
    }

    // ---------------- 工作区路径 ----------------
    private fun resolveWorkspace(context: Context, rel: String?): File? {
        val root = workspaceDir(context).canonicalFile
        val r = (rel ?: "").trim().replace('\\', '/')
        if (r.contains('\u0000')) return null
        val f = if (r.isEmpty() || r == ".") root else File(root, r)
        val canonical = runCatching { f.canonicalFile }.getOrNull() ?: return null
        val rootPath = root.path + File.separator
        if (canonical.path != root.path && !canonical.path.startsWith(rootPath)) return null
        return canonical
    }

    fun listArtifacts(context: Context): List<File> {
        val files = mutableListOf<File>()
        workspaceDir(context).listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.let { files.addAll(it) }
        artifactsDir(context).listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.let { files.addAll(it) }
        return files.sortedByDescending { it.lastModified() }
    }

    // ---------------- 工具定义 ----------------
    private fun obj(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        pairs.forEach { (k, v) -> o.put(k, v) }
        return o
    }

    private fun schema(properties: JSONObject, required: List<String> = emptyList()): JSONObject =
        JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            put("required", JSONArray(required))
        }

    private fun prop(type: String, desc: String): JSONObject =
        JSONObject().put("type", type).put("description", desc)

    private fun tool(name: String, desc: String, params: JSONObject): JSONObject =
        JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("description", desc)
                put("parameters", params)
            })
        }

    fun toolDefinitions(): JSONArray {
        val arr = JSONArray()
        arr.put(tool("list_tabs", "列出浏览器当前所有标签页（索引、标题、URL、是否当前）", schema(JSONObject())))
        arr.put(tool("read_current_page", "读取当前标签页正文文本", schema(obj("max_chars" to prop("integer", "最多读取字符数，默认 8000")))))
        arr.put(tool("read_tab", "读取指定标签页正文文本", schema(obj(
            "index" to prop("integer", "标签页索引，省略为当前页"),
            "max_chars" to prop("integer", "最多读取字符数，默认 8000")
        ))))
        arr.put(tool("open_tab", "在新标签页打开 http/https 网址", schema(obj("url" to prop("string", "要打开的网址")), listOf("url"))))
        arr.put(tool("dom_snapshot", "获取标签页简化 DOM/文本快照", schema(obj(
            "index" to prop("integer", "标签页索引，省略为当前页"),
            "selector" to prop("string", "可选 CSS 选择器")
        ))))
        arr.put(tool("screenshot_tab", "截取标签页可见区域截图并保存为文件", schema(obj("index" to prop("integer", "标签页索引，省略为当前页")))))
        arr.put(tool("search_web", "联网搜索（Bing），返回标题/链接/摘要", schema(obj("query" to prop("string", "搜索关键词")), listOf("query"))))
        arr.put(tool("list_dir", "列出工作区目录", schema(obj("path" to prop("string", "相对路径，省略为根目录")))))
        arr.put(tool("read_file", "读取工作区文本文件", schema(obj(
            "path" to prop("string", "相对路径"),
            "offset" to prop("integer", "起始行号（1 起）"),
            "limit" to prop("integer", "读取行数")
        ), listOf("path"))))
        arr.put(tool("write_file", "写入/覆盖工作区文件", schema(obj(
            "path" to prop("string", "相对路径"),
            "content" to prop("string", "文件内容")
        ), listOf("path", "content"))))
        arr.put(tool("edit_file", "精确替换工作区文本文件中的内容", schema(obj(
            "path" to prop("string", "相对路径"),
            "old_string" to prop("string", "要替换的原文"),
            "new_string" to prop("string", "新内容"),
            "replace_all" to prop("boolean", "是否替换全部匹配")
        ), listOf("path", "old_string", "new_string"))))
        arr.put(tool("grep_workspace", "在工作区文本文件中搜索关键词", schema(obj("query" to prop("string", "关键词")), listOf("query"))))
        arr.put(tool("save_text_clip", "把一段文字保存到文字收藏", schema(obj(
            "text" to prop("string", "要收藏的文字"),
            "url" to prop("string", "来源网址"),
            "title" to prop("string", "来源标题")
        ), listOf("text"))))
        arr.put(tool("search_book", "在已建索引的当前 PDF 书中检索关键词", schema(obj(
            "query" to prop("string", "关键词"),
            "limit" to prop("integer", "最多返回条数")
        ), listOf("query"))))
        arr.put(tool("read_book_pages", "读取已建索引 PDF 的指定页码范围", schema(obj(
            "from" to prop("integer", "起始页（1 起）"),
            "to" to prop("integer", "结束页")
        ), listOf("from", "to"))))
        arr.put(tool("book_outline", "读取当前 PDF 书的目录大纲", schema(JSONObject())))
        arr.put(tool("list_skills", "列出可用技能", schema(JSONObject())))
        arr.put(tool("load_skill", "加载指定技能的完整指令", schema(obj("id" to prop("string", "技能 id")), listOf("id"))))
        return arr
    }

    // ---------------- 执行 ----------------
    private fun result(ok: Boolean, vararg pairs: Pair<String, Any?>): String =
        JSONObject().apply {
            put("ok", ok)
            pairs.forEach { (k, v) -> put(k, v) }
        }.toString()

    private fun err(msg: String): String = result(false, "error" to msg)

    private fun trimResult(s: String): String =
        if (s.length <= MAX_RESULT_CHARS) s else s.take(MAX_RESULT_CHARS) + "\n…（结果过长已截断）"

    fun execute(context: Context, name: String, args: JSONObject, host: AgentHost?): String {
        return runCatching {
            when (name) {
                "list_tabs" -> {
                    val tabs = host?.listTabs() ?: emptyList()
                    val arr = JSONArray()
                    tabs.forEach { t ->
                        arr.put(JSONObject().apply {
                            put("index", t.index)
                            put("title", t.title)
                            put("url", t.url)
                            put("active", t.active)
                        })
                    }
                    result(true, "tabs" to arr)
                }
                "read_current_page" -> {
                    val max = (args.optInt("max_chars", 8000)).coerceIn(500, 30000)
                    val text = readCurrentPage(context, null, max)
                    if (text == null) err("读取当前页面失败（没有可用页面）") else result(true, "text" to text)
                }
                "read_tab" -> {
                    val idx = if (args.has("index")) args.optInt("index") else null
                    val max = (args.optInt("max_chars", 8000)).coerceIn(500, 30000)
                    val text = readCurrentPage(context, idx, max)
                    if (text == null) err("读取标签页失败（索引无效或没有页面）") else result(true, "text" to text)
                }
                "open_tab" -> {
                    val url = args.optString("url").trim()
                    if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url)) err("只支持 http/https 网址")
                    else if (host == null) err("浏览器页面不可用")
                    else if (host.openTab(url)) result(true, "opened" to url) else err("打开失败")
                }
                "dom_snapshot" -> {
                    val idx = if (args.has("index")) args.optInt("index") else null
                    val sel = args.optString("selector").ifEmpty { null }
                    val snap = host?.domSnapshot(idx, sel)
                    if (snap == null) err("无法获取 DOM 快照") else result(true, "snapshot" to trimResult(snap))
                }
                "screenshot_tab" -> {
                    val idx = if (args.has("index")) args.optInt("index") else null
                    val path = host?.screenshotTab(context, idx)
                    if (path == null) err("截图失败") else result(true, "path" to path)
                }
                "search_web" -> searchWeb(args.optString("query"))
                "list_dir" -> listDir(context, args.optString("path").ifEmpty { null })
                "read_file" -> readFile(context, args)
                "write_file" -> writeFile(context, args)
                "edit_file" -> editFile(context, args)
                "grep_workspace" -> grepWorkspace(context, args.optString("query"))
                "save_text_clip" -> {
                    val text = args.optString("text")
                    val e = TextClipManager.save(context, text, args.optString("url"), args.optString("title"))
                    if (e == null) result(true, "saved" to true) else err(e)
                }
                "search_book" -> {
                    val doc = BookIndexManager.currentDoc(context) ?: return err("当前没有已建索引的 PDF 文档")
                    val r = BookIndexManager.searchBook(context, doc.first, args.optString("query"), args.optInt("limit", 8))
                    r.toString()
                }
                "read_book_pages" -> {
                    val doc = BookIndexManager.currentDoc(context) ?: return err("当前没有已建索引的 PDF 文档")
                    BookIndexManager.readPages(context, doc.first, args.optInt("from", 1), args.optInt("to", 1)).toString()
                }
                "book_outline" -> {
                    val doc = BookIndexManager.currentDoc(context) ?: return err("当前没有已建索引的 PDF 文档")
                    BookIndexManager.outline(context, doc.first).toString()
                }
                "list_skills" -> {
                    val arr = JSONArray()
                    loadSkills(context).forEach { s ->
                        arr.put(JSONObject().apply {
                            put("id", s.id); put("name", s.name); put("description", s.description)
                        })
                    }
                    result(true, "skills" to arr)
                }
                "load_skill" -> {
                    val id = args.optString("id")
                    val s = loadSkills(context).firstOrNull { it.id == id }
                    if (s == null) err("技能不存在：$id")
                    else result(true, "name" to s.name, "instructions" to s.body)
                }
                else -> err("未知工具：$name")
            }
        }.getOrElse { err(it.message ?: it.toString()) }
    }

    private fun readCurrentPage(context: Context, index: Int?, maxChars: Int): String? {
        val host = AgentHostHolder.host
        val fromPage = host?.readTab(index, maxChars)
        if (!fromPage.isNullOrBlank()) return fromPage
        // 回退：当前打开的是本地 PDF（有整书索引）时读取当前页
        if (index == null) {
            val doc = BookIndexManager.currentDoc(context) ?: return null
            val total = BookIndexManager.totalPages(context, doc.first)
            if (total <= 0) return null
            val url = "file://" + doc.third
            val page = ReadingProgressManager.getInstance(context).get(url)?.page?.takeIf { it > 0 } ?: 1
            val r = BookIndexManager.readPages(context, doc.first, page, page, maxChars)
            return if (r.optBoolean("ok")) {
                "标题：${doc.second}\n第 $page / $total 页\n\n" + r.optString("text")
            } else null
        }
        return fromPage
    }

    private fun listDir(context: Context, rel: String?): String {
        val dir = resolveWorkspace(context, rel) ?: return err("路径不合法或越出工作区")
        if (!dir.exists()) return err("路径不存在：${rel ?: "."}")
        if (!dir.isDirectory) return err("不是目录：${rel ?: "."}")
        val arr = JSONArray()
        dir.listFiles()?.filter { !it.name.startsWith(".") }?.sortedBy { it.name }?.take(MAX_LIST_ENTRIES)?.forEach { f ->
            arr.put(JSONObject().apply {
                put("name", f.name)
                put("type", if (f.isDirectory) "dir" else "file")
                put("size", if (f.isDirectory) 0 else f.length())
            })
        }
        return result(true, "path" to (rel ?: "."), "entries" to arr)
    }

    private fun readFile(context: Context, args: JSONObject): String {
        val f = resolveWorkspace(context, args.optString("path")) ?: return err("路径不合法或越出工作区")
        if (!f.exists() || !f.isFile) return err("文件不存在")
        if (f.length() > MAX_READ_BYTES) return err("文件超过 1MB 读取上限")
        val bytes = f.readBytes()
        if (bytes.any { it == 0.toByte() }) return err("二进制文件不支持读取")
        var text = String(bytes, Charsets.UTF_8)
        val offset = args.optInt("offset", 0)
        val limit = args.optInt("limit", 0)
        if (offset > 0 || limit > 0) {
            val lines = text.split("\n")
            val start = ((if (offset > 0) offset else 1) - 1).coerceIn(0, lines.size)
            val count = if (limit > 0) limit.coerceIn(1, 2000) else lines.size - start
            text = lines.subList(start, minOf(lines.size, start + count)).joinToString("\n")
        }
        return trimResult(result(true, "path" to args.optString("path"), "text" to text))
    }

    private fun writeFile(context: Context, args: JSONObject): String {
        val rel = args.optString("path")
        val f = resolveWorkspace(context, rel) ?: return err("路径不合法或越出工作区")
        val content = args.optString("content")
        if (content.length > MAX_WRITE_CHARS) return err("内容超过写入上限")
        if (f.isDirectory) return err("目标是目录")
        f.parentFile?.mkdirs()
        f.writeText(content, Charsets.UTF_8)
        return result(true, "path" to rel, "bytes" to f.length())
    }

    private fun editFile(context: Context, args: JSONObject): String {
        val rel = args.optString("path")
        val f = resolveWorkspace(context, rel) ?: return err("路径不合法或越出工作区")
        if (!f.exists() || !f.isFile) return err("文件不存在")
        if (f.length() > MAX_READ_BYTES) return err("文件超过 1MB 上限")
        val old = args.optString("old_string")
        val newStr = args.optString("new_string")
        if (old.isEmpty()) return err("old_string 不能为空")
        val replaceAll = args.optBoolean("replace_all", false)
        var text = f.readText(Charsets.UTF_8)
        val count = Regex(Regex.escape(old)).findAll(text).count()
        if (count == 0) return err("未找到要替换的原文")
        if (count > 1 && !replaceAll) return err("原文匹配到 $count 处，请提供更精确的 old_string 或设置 replace_all=true")
        text = if (replaceAll) text.replace(old, newStr) else text.replaceFirst(old, newStr)
        f.writeText(text, Charsets.UTF_8)
        return result(true, "path" to rel, "replaced" to count)
    }

    private fun grepWorkspace(context: Context, rawQuery: String): String {
        val query = rawQuery.trim()
        if (query.isEmpty()) return err("关键词为空")
        val root = workspaceDir(context)
        val hits = JSONArray()
        root.walkTopDown().maxDepth(4).filter { it.isFile && !it.name.startsWith(".") && it.length() <= 512 * 1024 }
            .take(200)
            .forEach { f ->
                if (hits.length() >= 30) return@forEach
                val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                if (text.contains('\u0000')) return@forEach
                text.lineSequence().forEachIndexed { idx, line ->
                    if (hits.length() < 30 && line.contains(query, ignoreCase = true)) {
                        hits.put(JSONObject().apply {
                            put("file", f.relativeTo(root).path.replace('\\', '/'))
                            put("line", idx + 1)
                            put("text", line.trim().take(300))
                        })
                    }
                }
            }
        return result(true, "query" to query, "hits" to hits)
    }

    // ---------------- 联网搜索 ----------------
    private fun stripHtml(s: String): String = s
        .replace(Regex("<[^>]*>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'")
        .replace(Regex("\\s+"), " ").trim()

    private fun searchWeb(rawQuery: String): String {
        val q = rawQuery.trim()
        if (q.isEmpty()) return err("搜索词为空")
        val url = "https://www.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8") + "&setlang=zh-Hans"
        val conn = ProxyConfig.open(url).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) return err("搜索失败：HTTP $code")
            val html = conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 900 * 1024) break
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
            val results = JSONArray()
            // Bing 结果块
            val blockRe = Regex("<li[^>]*class=\"[^\"]*b_algo[^\"]*\"[\\s\\S]*?</li>", RegexOption.IGNORE_CASE)
            val linkRe = Regex("<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
            val snipRe = Regex("<p[^>]*>([\\s\\S]*?)</p>", RegexOption.IGNORE_CASE)
            var count = 0
            for (m in blockRe.findAll(html)) {
                if (count >= 5) break
                val block = m.value
                val lm = linkRe.find(block) ?: continue
                val link = lm.groupValues[1].replace("&amp;", "&")
                val title = stripHtml(lm.groupValues[2])
                val snippet = snipRe.find(block)?.let { stripHtml(it.groupValues[1]) } ?: ""
                if (link.startsWith("http") && title.isNotEmpty()) {
                    results.put(JSONObject().apply {
                        put("title", title); put("url", link); put("snippet", snippet.take(300))
                    })
                    count++
                }
            }
            if (count == 0) {
                // 退化解析：任意结果链接
                val anyRe = Regex("<h2[^>]*>\\s*<a[^>]*href=\"(https?://[^\"]+)\"[^>]*>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
                for (m in anyRe.findAll(html)) {
                    if (results.length() >= 5) break
                    results.put(JSONObject().apply {
                        put("title", stripHtml(m.groupValues[2]))
                        put("url", m.groupValues[1].replace("&amp;", "&"))
                        put("snippet", "")
                    })
                }
            }
            return result(true, "query" to q, "results" to results)
        } catch (e: Exception) {
            return err("搜索失败：${e.message}")
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
