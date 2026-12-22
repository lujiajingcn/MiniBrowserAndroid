package com.minibrowser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.minibrowser.R
import com.minibrowser.manager.SavedPagesManager

/**
 * 已保存页面（离线存档）管理面板（移植自 Electron 版 saved-pages-panel）：
 * 扫描存档目录，列出 .mhtml/.html，支持打开（新标签）与删除。
 */
class SavedPagesActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private var items: List<SavedPagesManager.SavedPage> = emptyList()
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_saved_pages)
        list = findViewById(R.id.spList)
        empty = findViewById(R.id.spEmpty)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        findViewById<Button>(R.id.spBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.spRefresh).setOnClickListener { refresh() }
        refresh()
    }

    private fun refresh() {
        Thread {
            val fresh = SavedPagesManager.list(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                items = fresh
                adapter.notifyDataSetChanged()
                val none = fresh.isEmpty()
                empty.visibility = if (none) View.VISIBLE else View.GONE
                list.visibility = if (none) View.GONE else View.VISIBLE
                if (none) empty.text = "还没有已保存的页面。用菜单里的「保存页面（离线查看）」存档后，会出现在这里。"
            }
        }.start()
    }

    private fun open(page: SavedPagesManager.SavedPage) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(SavedPagesManager.fileUri(page.file)))
        )
    }

    private fun delete(page: SavedPagesManager.SavedPage) {
        MaterialAlertDialogBuilder(this)
            .setMessage("删除存档「${page.name}」？")
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (SavedPagesManager.delete(this, page.file)) {
                    Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_saved_page, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.name.text = item.name
            holder.meta.text = listOf(
                item.type,
                SavedPagesManager.formatSize(item.size),
                SavedPagesManager.formatTime(item.mtime)
            ).joinToString(" · ")
            holder.itemView.setOnClickListener { open(item) }
            holder.delete.setOnClickListener { delete(item) }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.spName)
            val meta: TextView = v.findViewById(R.id.spMeta)
            val delete: Button = v.findViewById(R.id.spDelete)
        }
    }
}
