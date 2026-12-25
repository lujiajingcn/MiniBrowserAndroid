package com.minibrowser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.minibrowser.R
import com.minibrowser.manager.BookmarkManager
import com.minibrowser.manager.SettingsManager
import com.minibrowser.model.BmNode
import com.minibrowser.model.Bookmark
import com.minibrowser.model.Folder
import com.minibrowser.util.FaviconLoader

/**
 * 收藏夹管理（对应 Electron 版书签弹出层 + 管理入口）。
 * 文件夹树逐层进入，支持新建文件夹 / 重命名 / 删除 / 收藏当前页；
 * 书签支持编辑标题与地址、显示站点 favicon，点击在浏览器中打开。
 */
class BookmarksActivity : AppCompatActivity() {

    private lateinit var bm: BookmarkManager
    private lateinit var settings: SettingsManager
    private lateinit var crumbs: TextView
    private lateinit var list: RecyclerView
    private lateinit var adapter: Adapter

    /** 进入的文件夹栈，用于面包屑返回 */
    private val stack = mutableListOf<Folder>()

    private val currentFolder: Folder
        get() = stack.last()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bookmarks)
        bm = BookmarkManager.getInstance(this)
        settings = SettingsManager.getInstance(this)

        crumbs = findViewById(R.id.bmCrumbs)
        list = findViewById(R.id.bmList)
        list.layoutManager = LinearLayoutManager(this)
        adapter = Adapter()
        list.adapter = adapter

        stack.add(bm.getRoot())

        findViewById<Button>(R.id.bmBack).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        findViewById<Button>(R.id.bmNewFolder).setOnClickListener { newFolder() }
        findViewById<Button>(R.id.bmAddCurrent).setOnClickListener { addCurrent() }

        // 未退出文件夹时，返回键先出栈一层
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (stack.size > 1) {
                    stack.removeAt(stack.lastIndex)
                    render()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        render()
    }

    private fun render() {
        adapter.notifyDataSetChanged()
        val sb = StringBuilder(getString(R.string.bm_all))
        for (i in 1 until stack.size) {
            sb.append(" › ").append(stack[i].title.ifEmpty { "未命名文件夹" })
        }
        crumbs.text = sb.toString()
    }

    private fun newFolder() {
        val input = TextView(this).apply { hint = getString(R.string.bm_folder_name); setPadding(40, 20, 40, 20) }
        AlertDialog.Builder(this)
            .setTitle(R.string.bm_new_folder)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                bm.addFolder(currentFolder, input.text.toString().ifEmpty { "新建文件夹" })
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addCurrent() {
        val url = intent.getStringExtra(EXTRA_URL) ?: settings.homeUrl
        val title = intent.getStringExtra(EXTRA_TITLE) ?: url
        if (bm.addBookmark(currentFolder, title, url)) {
            render()
            toast(getString(R.string.toast_bookmarked))
        } else {
            toast(getString(R.string.toast_already_bookmarked))
        }
    }

    private fun editBookmark(bookmark: Bookmark) {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val titleEdit = EditText(this).apply {
            hint = "标题"
            setText(bookmark.title)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val urlEdit = EditText(this).apply {
            hint = "网址"
            setText(bookmark.url)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleEdit)
            addView(urlEdit)
        }
        AlertDialog.Builder(this)
            .setTitle("编辑书签")
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (bm.updateBookmark(bookmark, titleEdit.text.toString(), urlEdit.text.toString())) {
                    render()
                } else {
                    toast("网址为空或已存在")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openInBrowser(url: String) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(url))
        )
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        override fun getItemCount(): Int = currentFolder.children.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_bookmark, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val node = currentFolder.children[position]
            holder.icon.visibility = View.VISIBLE
            holder.title.visibility = View.VISIBLE
            holder.favicon.visibility = View.GONE
            holder.favicon.tag = null
            when (node) {
                is Folder -> {
                    holder.icon.text = "📁"
                    holder.title.text = node.title.ifEmpty { "未命名文件夹" }
                    holder.url.text = "${node.children.size} 项"
                    holder.rename.visibility = View.VISIBLE
                    holder.rename.setOnClickListener {
                        val input = TextView(this@BookmarksActivity).apply {
                            setText(node.title); setPadding(40, 20, 40, 20)
                        }
                        AlertDialog.Builder(this@BookmarksActivity)
                            .setTitle(R.string.bm_rename)
                            .setView(input)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                bm.renameFolder(node, input.text.toString())
                                render()
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    holder.delete.setOnClickListener {
                        AlertDialog.Builder(this@BookmarksActivity)
                            .setMessage(R.string.bm_delete_confirm)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                bm.deleteFolder(node)
                                if (stack.contains(node)) stack.remove(node)
                                render()
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    holder.itemView.setOnClickListener {
                        stack.add(node)
                        render()
                    }
                }
                is Bookmark -> {
                    holder.icon.text = "🔗"
                    holder.title.text = node.title
                    holder.url.text = node.url
                    FaviconLoader.load(this@BookmarksActivity, node.url, holder.favicon) { ok ->
                        if (ok) holder.icon.visibility = View.GONE
                    }
                    holder.rename.visibility = View.VISIBLE
                    holder.rename.setOnClickListener { editBookmark(node) }
                    holder.delete.setOnClickListener {
                        AlertDialog.Builder(this@BookmarksActivity)
                            .setMessage("删除书签「${node.title.ifEmpty { node.url }}」？")
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                bm.removeBookmarkByUrl(node.url)
                                render()
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    holder.itemView.setOnClickListener { openInBrowser(node.url) }
                }
            }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val favicon: ImageView = v.findViewById(R.id.bmFavicon)
            val icon: TextView = v.findViewById(R.id.bmIcon)
            val title: TextView = v.findViewById(R.id.bmTitle)
            val url: TextView = v.findViewById(R.id.bmUrl)
            val rename: Button = v.findViewById(R.id.bmRename)
            val delete: Button = v.findViewById(R.id.bmDelete)
        }
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
    }
}
