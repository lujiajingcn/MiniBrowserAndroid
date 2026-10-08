package com.minibrowser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.minibrowser.R
import com.minibrowser.manager.HistoryManager
import com.minibrowser.model.HistoryEntry

/**
 * 历史记录（对应 Electron 版 history-panel）。列表查看、点击打开、清空。
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var history: HistoryManager
    private lateinit var list: RecyclerView
    private lateinit var adapter: Adapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        history = HistoryManager.getInstance(this)

        list = findViewById(R.id.histList)
        list.layoutManager = LinearLayoutManager(this)
        adapter = Adapter(emptyList())
        list.adapter = adapter

        findViewById<View>(R.id.histBack).setOnClickListener { finish() }
        findViewById<View>(R.id.histClear).setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage("确定清空全部历史记录？")
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    history.clear()
                    refresh()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        refresh()
    }

    private fun refresh() {
        adapter.update(history.getAll())
    }

    private fun openInBrowser(url: String) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(url))
        )
    }

    inner class Adapter(private var items: List<HistoryEntry>) :
        RecyclerView.Adapter<Adapter.VH>() {

        fun update(list: List<HistoryEntry>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val entry = items[position]
            holder.title.text = entry.title.ifEmpty { entry.url }
            holder.url.text = entry.url
            holder.itemView.setOnClickListener { openInBrowser(entry.url) }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.hTitle)
            val url: TextView = v.findViewById(R.id.hUrl)
        }
    }
}
