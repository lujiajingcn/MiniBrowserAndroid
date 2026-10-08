package com.minibrowser.model

/**
 * 收藏夹树模型（与 Electron 版 MiniBrowser 的 Netscape 树结构对齐）：
 *  - [Folder] 节点：含子节点列表
 *  - [Bookmark] 叶子：含标题与 url
 * 每个节点带稳定 id，便于在 RecyclerView 中定位与选择。
 */
sealed interface BmNode {
    val id: String
    val title: String
}

data class Folder(
    override val id: String,
    override var title: String,
    val children: MutableList<BmNode> = mutableListOf()
) : BmNode

data class Bookmark(
    override val id: String,
    override val title: String,
    val url: String
) : BmNode

/** 根收藏夹（始终是一个 Folder）。 */
fun newRoot(): Folder = Folder(id = "root", title = "")
