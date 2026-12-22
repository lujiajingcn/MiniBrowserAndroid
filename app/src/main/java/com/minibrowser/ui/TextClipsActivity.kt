package com.minibrowser.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.minibrowser.R
import com.minibrowser.manager.TextClipManager

/**
 * 文字收藏（移植自 Electron 版 text-clips 面板）：
 * 列表展示选中文字的预览/来源/时间，点击查看全文，支持复制、打开来源与删除。
 */
class TextClipsActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private var items: List<TextClipManager.ClipSummary> = emptyList()
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_text_clips)
        list = findViewById(R.id.tcList)
        empty = findViewById(R.id.tcEmpty)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        findViewById<Button>(R.id.tcBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.tcRefresh).setOnClickListener { refresh() }
        refresh()
    }

    private fun refresh() {
        Thread {
            val fresh = TextClipManager.list(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                items = fresh
                adapter.notifyDataSetChanged()
                val none = fresh.isEmpty()
                empty.visibility = if (none) View.VISIBLE else View.GONE
                list.visibility = if (none) View.GONE else View.VISIBLE
                if (none) empty.text = "还没有文字收藏。在网页中选中文字后，点「收藏」即可保存到这里。"
            }
        }.start()
    }

    private fun showDetail(summary: TextClipManager.ClipSummary) {
        Thread {
            val detail = TextClipManager.read(this, summary.file)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (detail == null) {
                    toast("读取失败：文件损坏或不存在")
                    return@runOnUiThread
                }
                val tv = TextView(this).apply {
                    text = detail.text
                    setTextIsSelectable(true)
                    setPadding(48, 24, 48, 24)
                    textSize = 14f
                }
                val scroll = ScrollView(this).apply { addView(tv) }
                val builder = MaterialAlertDialogBuilder(this)
                    .setTitle(detail.title.ifEmpty { detail.name })
                    .setView(scroll)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton("复制") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("text-clip", detail.text))
                        toast("已复制到剪贴板")
                    }
                if (detail.url.isNotEmpty()) {
                    builder.setNeutralButton("打开来源") { _, _ ->
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .setAction(Intent.ACTION_VIEW)
                                .setData(Uri.parse(detail.url))
                        )
                    }
                }
                builder.show()
            }
        }.start()
    }

    private fun deleteClip(summary: TextClipManager.ClipSummary) {
        MaterialAlertDialogBuilder(this)
            .setMessage("删除这条文字收藏？")
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (TextClipManager.delete(this, summary.file)) {
                    toast("已删除")
                    refresh()
                } else {
                    toast("删除失败")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_text_clip, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title.ifEmpty { "（无标题）" }
            holder.preview.text = item.preview
            holder.meta.text = listOf(
                TextClipManager.formatTime(item.mtime),
                item.url
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            holder.itemView.setOnClickListener { showDetail(item) }
            holder.delete.setOnClickListener { deleteClip(item) }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.tcTitle)
            val preview: TextView = v.findViewById(R.id.tcPreview)
            val meta: TextView = v.findViewById(R.id.tcMeta)
            val delete: Button = v.findViewById(R.id.tcDelete)
        }
    }
}
