package com.minibrowser.manager

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 书签树三路合并（与桌面端 webdav-core.js 的 mergeBookmarks 保持同一口径）。
 *
 * 远端/本地/上次同步基准（base）三份书签树：
 *  - 书签键 = url（两端都按 url 去重）
 *  - 文件夹键 = 标题路径（同级同名用 #序号 区分），parent 指向父文件夹键
 *  - 只有一端相对 base 变化 → 取变化的一端（新增/删除/重命名/移动可传播）
 *  - 两端都变 → 本地优先
 *  - 无 base（首次同步）→ 两端并集
 * 比较时忽略节点 id（桌面端写回远端时不带 id，Android 读入会重新生成），
 * 输出时为缺失 id 的节点沿用本地旧 id，避免界面列表的稳定 id 每次同步都变。
 */
object BookmarkMerge {

    data class Flat(
        val key: String,
        val kind: String, // "folder" | "bookmark"
        val parent: String,
        val title: String,
        val url: String,
        val id: String
    ) {
        val semantic: String get() = if (kind == "bookmark") title + "\u0000" + url else title
    }

    fun normalizeRoot(data: JSONObject?): JSONObject? {
        if (data == null) return null
        return if (data.optString("type") == "folder") data else null
    }

    fun flatten(rootIn: JSONObject?): List<Flat> {
        val root = normalizeRoot(rootIn) ?: return emptyList()
        val out = ArrayList<Flat>()
        val pathCount = HashMap<String, Int>()
        val seen = HashSet<String>()

        fun walk(folder: JSONObject, parentKey: String, parentPath: String) {
            val children = folder.optJSONArray("children") ?: return
            for (i in 0 until children.length()) {
                val c = children.optJSONObject(i) ?: continue
                when (c.optString("type")) {
                    "folder" -> {
                        val title = c.optString("title", "")
                        val p = if (parentPath.isNotEmpty()) parentPath + "/" + title else title
                        val occ = (pathCount[p] ?: 0) + 1
                        pathCount[p] = occ
                        val key = "f:" + p + if (occ > 1) "#" + occ else ""
                        out.add(Flat(key, "folder", parentKey, title, "", c.optString("id", "")))
                        walk(c, key, p)
                    }
                    "bookmark" -> {
                        val url = c.optString("url", "")
                        if (url.isEmpty()) continue
                        val key = "b:" + url
                        if (!seen.add(key)) continue
                        out.add(Flat(key, "bookmark", parentKey, c.optString("title", ""), url, c.optString("id", "")))
                    }
                }
            }
        }
        walk(root, "root", "")
        return out
    }

    private fun toMap(list: List<Flat>): LinkedHashMap<String, Flat> {
        val m = LinkedHashMap<String, Flat>()
        for (x in list) if (!m.containsKey(x.key)) m[x.key] = x
        return m
    }

    private fun eq(a: Flat, b: Flat): Boolean =
        a.parent == b.parent && a.kind == b.kind && a.semantic == b.semantic

    /** 两棵书签树语义是否一致（忽略 id，含顺序）。 */
    fun sameTree(a: JSONObject?, b: JSONObject?): Boolean {
        val fa = flatten(a)
        val fb = flatten(b)
        if (fa.size != fb.size) return false
        for (i in fa.indices) {
            val x = fa[i]
            val y = fb[i]
            if (x.key != y.key || x.parent != y.parent || x.kind != y.kind || x.semantic != y.semantic) return false
        }
        return true
    }

    /**
     * 合并三份书签树，返回新的根节点；三份都为空返回 null。
     * @param baseIn 上次同步成功的基准快照（可为 null）
     * @param localIn 本地当前书签树（可为 null）
     * @param remoteIn 远端当前书签树（可为 null）
     */
    fun merge(baseIn: JSONObject?, localIn: JSONObject?, remoteIn: JSONObject?): JSONObject? {
        val base = normalizeRoot(baseIn)
        val local = normalizeRoot(localIn)
        val remote = normalizeRoot(remoteIn)
        if (base == null && local == null && remote == null) return null

        val localFlat = flatten(local)
        val remoteFlat = flatten(remote)
        val bm = toMap(flatten(base))
        val lm = toMap(localFlat)
        val rm = toMap(remoteFlat)

        val order = LinkedHashSet<String>()
        for (x in localFlat) order.add(x.key)
        for (x in remoteFlat) order.add(x.key)
        for (k in bm.keys) order.add(k)

        val chosen = ArrayList<Flat>()
        for (k in order) {
            val b = bm[k]
            val l = lm[k]
            val r = rm[k]
            val rec: Flat? = when {
                l != null && r != null -> when {
                    eq(l, r) -> l
                    b != null && eq(l, b) -> r
                    b != null && eq(r, b) -> l
                    else -> l
                }
                l != null -> if (b == null || !eq(l, b)) l else null
                r != null -> if (b == null || !eq(r, b)) r else null
                else -> null
            }
            if (rec != null) chosen.add(rec)
        }

        val root = JSONObject()
        root.put("type", "folder")
        root.put("id", nonEmpty(local?.optString("id", "")).ifEmpty { nonEmpty(remote?.optString("id", "")).ifEmpty { "root" } })
        val title = nonEmpty(local?.optString("title", "")).ifEmpty { remote?.optString("title", "") ?: "" }
        root.put("title", title)
        val rootChildren = JSONArray()
        root.put("children", rootChildren)

        val folders = HashMap<String, JSONObject>()
        for (rec in chosen) {
            val parent = if (rec.parent == "root") root else (folders[rec.parent] ?: root)
            val children = parent.getJSONArray("children")
            val id = nonEmpty(rec.id).ifEmpty { nonEmpty(lm[rec.key]?.id).ifEmpty { UUID.randomUUID().toString() } }
            val node = JSONObject()
            if (rec.kind == "folder") {
                node.put("type", "folder")
                node.put("id", id)
                node.put("title", rec.title)
                node.put("children", JSONArray())
                folders[rec.key] = node
            } else {
                node.put("type", "bookmark")
                node.put("id", id)
                node.put("title", rec.title)
                node.put("url", rec.url)
            }
            children.put(node)
        }
        return root
    }

    private fun nonEmpty(s: String?): String = if (s == null) "" else s
}
