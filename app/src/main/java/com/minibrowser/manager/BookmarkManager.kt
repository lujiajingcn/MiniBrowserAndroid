package com.minibrowser.manager

import android.content.Context
import android.content.SharedPreferences
import com.minibrowser.model.BmNode
import com.minibrowser.model.Bookmark
import com.minibrowser.model.Folder
import com.minibrowser.model.newRoot
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 收藏夹管理（树形：文件夹 + 书签）。对应 Electron 版的 bookmarks-io.js + 渲染进程收藏夹逻辑。
 * 持久化到 SharedPreferences（JSON 树）。首启动写入默认书签。
 * 同时实现 Netscape 书签 HTML 的解析与生成（导入/导出，可与 Chrome/Edge/Firefox 互通）。
 */
class BookmarkManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("mb_settings", Context.MODE_PRIVATE)

    private var root: Folder = load()

    // 同步写回本地书签树时置 true：只落盘不反向触发云端同步，避免自触发循环
    @Volatile
    private var suppressSyncNotify = false

    // ---- 持久化 ----
    private fun load(): Folder {
        val raw = prefs.getString(KEY_BOOKMARKS, null)
        if (!raw.isNullOrEmpty()) {
            runCatching { return fromJson(JSONObject(raw)) }.onFailure { /* 损坏则回落默认 */ }
        }
        return defaultRoot()
    }

    private fun defaultRoot(): Folder {
        val r = newRoot()
        DEFAULT_BOOKMARKS.forEach { (title, url) ->
            r.children.add(Bookmark(id = uuid(), title = title, url = url))
        }
        return r
    }

    fun save() {
        persist()
        if (!suppressSyncNotify) WebdavSyncManager.peek()?.onLocalBookmarksChanged()
    }

    private fun persist() {
        prefs.edit().putString(KEY_BOOKMARKS, toJson(root).toString()).apply()
    }

    /** 导出当前书签树 JSON（同步用）。 */
    fun exportRootJson(): JSONObject = toJson(root)

    /** 用云端合并结果替换本地书签树（静默落盘，不触发同步）。 */
    fun replaceFromSync(rootJson: JSONObject) {
        root = fromJson(rootJson)
        suppressSyncNotify = true
        try {
            persist()
        } finally {
            suppressSyncNotify = false
        }
    }

    // ---- JSON 序列化（与 Electron 版结构一致：folder/bookmark）----
    private fun toJson(node: BmNode): JSONObject = when (node) {
        is Folder -> JSONObject().apply {
            put("type", "folder")
            put("id", node.id)          // 持久化 id，避免每次重载都生成新 id
            put("title", node.title)
            put("children", JSONArray().also { arr ->
                node.children.forEach { arr.put(toJson(it)) }
            })
        }
        is Bookmark -> JSONObject().apply {
            put("type", "bookmark")
            put("id", node.id)
            put("title", node.title)
            put("url", node.url)
        }
    }

    private fun fromJson(obj: JSONObject): Folder {
        val type = obj.optString("type", "folder")
        if (type != "folder") return newRoot() // 旧 flat 数组等异常结构回落空根
        val f = Folder(id = obj.optString("id").ifEmpty { uuid() }, title = obj.optString("title", ""))
        val children = obj.optJSONArray("children") ?: return f
        for (i in 0 until children.length()) {
            val c = children.getJSONObject(i)
            if (c.optString("type") == "folder") f.children.add(fromJson(c))
            else f.children.add(
                Bookmark(
                    id = c.optString("id").ifEmpty { uuid() },
                    title = c.optString("title", c.optString("url")),
                    url = c.optString("url")
                )
            )
        }
        return f
    }

    // ---- 树操作 ----
    fun getRoot(): Folder = root

    fun findParentFolder(current: Folder, target: BmNode): Folder? {
        for (c in current.children) {
            if (c === target) return current
            if (c is Folder) {
                val found = findParentFolder(c, target)
                if (found != null) return found
            }
        }
        return null
    }

    fun findBookmarkByUrl(url: String): Bookmark? {
        if (url.isEmpty()) return null
        return findBookmark(root, url)
    }

    private fun findBookmark(node: Folder, url: String): Bookmark? {
        for (c in node.children) {
            if (c is Bookmark && c.url == url) return c
            if (c is Folder) {
                val f = findBookmark(c, url)
                if (f != null) return f
            }
        }
        return null
    }

    fun removeBookmarkByUrl(url: String): Boolean {
        if (url.isEmpty()) return false
        if (removeRecursive(root, url)) {
            save()
            return true
        }
        return false
    }

    private fun removeRecursive(node: Folder, url: String): Boolean {
        val it = node.children.iterator()
        while (it.hasNext()) {
            val c = it.next()
            if (c is Bookmark && c.url == url) {
                it.remove()
                return true
            }
            if (c is Folder && removeRecursive(c, url)) return true
        }
        return false
    }

    fun addBookmark(folder: Folder, title: String, url: String): Boolean {
        if (url.isEmpty() || findBookmarkByUrl(url) != null) return false
        folder.children.add(0, Bookmark(id = uuid(), title = title.ifEmpty { url }, url = url))
        save()
        return true
    }

    fun addFolder(parent: Folder, name: String): Folder {
        val f = Folder(id = uuid(), title = name.ifEmpty { "新建文件夹" })
        parent.children.add(f)
        save()
        return f
    }

    fun renameFolder(folder: Folder, name: String) {
        folder.title = name
        save()
    }

    /** 重命名书签（对应桌面端书签弹出层的行内编辑）。 */
    fun renameBookmark(bookmark: Bookmark, title: String) {
        bookmark.title = title.ifEmpty { bookmark.url }
        save()
    }

    /** 编辑书签的标题与地址；新地址与其它书签重复时返回 false。 */
    fun updateBookmark(bookmark: Bookmark, title: String, url: String): Boolean {
        val newUrl = url.trim()
        if (newUrl.isEmpty()) return false
        val existing = findBookmarkByUrl(newUrl)
        if (existing != null && existing !== bookmark) return false
        bookmark.title = title.trim().ifEmpty { newUrl }
        bookmark.url = newUrl
        save()
        return true
    }

    fun deleteFolder(folder: Folder): Boolean {
        val parent = findParentFolder(root, folder) ?: return false
        parent.children.remove(folder)
        save()
        return true
    }

    /** 清空全部收藏夹（对应设置里的「清除收藏」）。 */
    fun clearBookmarks() {
        root = newRoot()
        save()
    }

    fun countBookmarks(): Int = flatten(root).size
    fun countFolders(): Int {
        var n = 0
        fun walk(f: Folder) { f.children.forEach { if (it is Folder) { n++; walk(it) } } }
        walk(root)
        return n
    }

    fun flatten(node: Folder = root): List<Bookmark> {
        val out = mutableListOf<Bookmark>()
        node.children.forEach {
            if (it is Bookmark) out.add(it)
            else if (it is Folder) out.addAll(flatten(it))
        }
        return out
    }

    // ---- Netscape 导入/导出（对应 Electron 版 BookmarksIO）----
    fun importFromNetscape(html: String): Int {
        val imported = parseNetscape(html)
        val added = mergeInto(root, imported)
        save()
        return added
    }

    private fun mergeInto(target: Folder, src: Folder): Int {
        var added = 0
        // seen 必须随添加更新：导入文件**自身**含重复 URL 时（同一书签被导出工具写了两遍、
        // 或两份清单合并导入），不更新就会每一条重复都导进去一次
        val seen = flatten(target).map { it.url }.toMutableSet()
        for (sc in src.children) {
            if (sc is Bookmark) {
                if (!seen.contains(sc.url)) {
                    target.children.add(Bookmark(id = uuid(), title = sc.title, url = sc.url))
                    seen.add(sc.url)
                    added++
                }
            } else if (sc is Folder) {
                var f = target.children.firstOrNull { it is Folder && it.title == sc.title } as? Folder
                if (f == null) {
                    f = Folder(id = uuid(), title = sc.title)
                    target.children.add(f)
                    added++
                }
                added += mergeInto(f, sc)
            }
        }
        return added
    }

    fun exportToNetscape(): String = buildNetscape(root)

    // ---- Netscape 解析（移植自 bookmarks-io.js）----
    private fun parseNetscape(html: String): Folder {
        val rootFolder = newRoot()
        if (html.isEmpty()) return rootFolder
        val stack = ArrayDeque<Folder>().apply { add(rootFolder) }
        val re = Regex(
            """<A\b[^>]*\bHREF\s*=\s*"([^"]*)"[^>]*>([\s\S]*?)</A>|<H3\b([^>]*)>([\s\S]*?)</H3>|</DL>|<DL\b[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        for (m in re.findAll(html)) {
            val url = m.groupValues[1]
            val aTitle = m.groupValues[2]
            val h3Attrs = m.groupValues[3]
            val h3Title = m.groupValues[4]
            when {
                url.isNotEmpty() -> {
                    val u = decodeEntities(url).trim()
                    val t = decodeEntities(stripTags(aTitle)).replace(Regex("\\s+"), " ").trim()
                    if (u.isNotEmpty() && KEEP_PROTOCOL.containsMatchIn(u)) {
                        val parent = stack.last()
                        if (parent.children.none { it is Bookmark && it.url == u }) {
                            parent.children.add(Bookmark(id = uuid(), title = t.ifEmpty { u }, url = u))
                        }
                    }
                }
                h3Attrs.isNotEmpty() || h3Title.isNotEmpty() -> {
                    val t = decodeEntities(stripTags(h3Title)).replace(Regex("\\s+"), " ").trim()
                        .ifEmpty { "未命名文件夹" }
                    val f = Folder(id = uuid(), title = t)
                    stack.last().children.add(f)
                    stack.addLast(f)
                }
                m.value.equals("</DL>", ignoreCase = true) -> {
                    if (stack.size > 1) stack.removeLast()
                }
                // <DL> 打开标签：文件夹已在 <H3> 时入栈，忽略
            }
        }
        return rootFolder
    }

    private fun buildNetscape(rootFolder: Folder): String {
        val addDate = (System.currentTimeMillis() / 1000).toString()
        fun emit(indent: String, node: Folder): String {
            val lines = mutableListOf<String>()
            for (c in node.children) {
                if (c is Bookmark) {
                    val url = escapeHtml(c.url)
                    val title = escapeHtml(c.title.ifEmpty { c.url })
                    lines.add("""$indent<DT><A HREF="$url" ADD_DATE="$addDate">$title</A>""")
                } else if (c is Folder) {
                    val title = escapeHtml(c.title.ifEmpty { "未命名文件夹" })
                    lines.add("""$indent<DT><H3 ADD_DATE="$addDate" LAST_MODIFIED="$addDate">$title</H3>""")
                    lines.add("$indent    <DL><p>")
                    lines.add(emit("$indent        ", c))
                    lines.add("$indent    </DL><p>")
                }
            }
            return lines.joinToString("\n")
        }
        return buildString {
            appendLine("<!DOCTYPE NETSCAPE-Bookmark-file-1>")
            appendLine("""<META HTTP-EQUIV="Content-Type" CONTENT="text/html; charset=UTF-8">""")
            appendLine("<TITLE>Bookmarks</TITLE>")
            appendLine("<H1>MiniBrowser 收藏夹</H1>")
            appendLine("<DL><p>")
            val body = emit("    ", rootFolder)
            if (body.isNotEmpty()) appendLine(body)
            appendLine("</DL><p>")
        }
    }

    // ---- HTML 实体工具（移植自 bookmarks-io.js）----
    private fun decodeEntities(s: String): String {
        if (s.isEmpty()) return ""
        return s.replace(Regex("&(#x?[0-9a-fA-F]+|amp|lt|gt|quot|apos|nbsp);")) { m ->
            when (m.groupValues[1].lowercase()) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> {
                    val p = m.groupValues[1]
                    if (p.startsWith("#")) {
                        val hex = p[1] == 'x' || p[1] == 'X'
                        val code = p.slice(2 until p.length).toIntOrNull(radix = if (hex) 16 else 10)
                        code?.let { String(Character.toChars(it)) } ?: m.value
                    } else m.value
                }
            }
        }
    }

    private fun stripTags(s: String): String = s.replace(Regex("<[^>]*>"), "")
    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")

    companion object {
        private const val KEY_BOOKMARKS = "mb_bookmarks"

        private val KEEP_PROTOCOL = Regex("^(https?:|ftps?://|//)", RegexOption.IGNORE_CASE)

        private val DEFAULT_BOOKMARKS = listOf(
            "Example" to "https://www.example.com",
            "Electron" to "https://www.electronjs.org",
            "GitHub" to "https://github.com",
            "Bing" to "https://www.bing.com"
        )

        @Volatile
        private var instance: BookmarkManager? = null

        fun getInstance(context: Context): BookmarkManager =
            instance ?: synchronized(this) {
                instance ?: BookmarkManager(context.applicationContext).also { instance = it }
            }
    }
}

private fun uuid(): String = UUID.randomUUID().toString()
