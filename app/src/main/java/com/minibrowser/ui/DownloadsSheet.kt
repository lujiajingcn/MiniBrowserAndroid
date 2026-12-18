package com.minibrowser.ui

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.minibrowser.R
import com.minibrowser.download.VideoDownloadManager
import com.minibrowser.download.VideoStage
import com.minibrowser.download.VideoTask
import com.minibrowser.manager.AppDownloadManager

/**
 * 「下载」面板（对应 Electron 版 downloads-panel）。
 * 通过轮询回显进度（added/updated/done），同时汇总两类任务：
 *  1) 普通文件下载 —— 系统 DownloadManager（[AppDownloadManager]）；
 *  2) 视频下载 —— 端上 MP4 管线（[VideoDownloadManager]，HLS/直链统一产出 .mp4）。
 */
class DownloadsSheet(private val activity: androidx.fragment.app.FragmentActivity) :
    BottomSheetDialog(activity) {

    private val handler = Handler(Looper.getMainLooper())
    private var adapter: Adapter? = null
    private var closed = false

    override fun show() {
        closed = false
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.bottom_sheet_downloads, null, false)
        setContentView(view)
        super.show()

        val list = view.findViewById<RecyclerView>(R.id.downloadsList)
        val empty = view.findViewById<TextView>(R.id.downloadsEmpty)
        adapter = Adapter(activity)
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter

        view.findViewById<Button>(R.id.clearDone).setOnClickListener {
            // 仅把已完成项从面板列表移除，文件保留
            adapter?.filterDone()
        }

        poll(list, empty)
    }

    override fun dismiss() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        super.dismiss()
    }

    private fun poll(list: RecyclerView, empty: TextView) {
        if (closed) return
        handler.postDelayed({
            // Activity 已 finishing/destroyed（旋转、被 finish 等）时立即停止轮询：
            // 续跑不仅让自排期闭包一直持有视图树与 Activity（泄漏），
            // refresh() 还会去更新已销毁 Activity 的视图
            if (closed || activity.isFinishing || activity.isDestroyed) return@postDelayed
            adapter?.refresh()
            val has = (adapter?.itemCount ?: 0) > 0
            empty.visibility = if (has) View.GONE else View.VISIBLE
            list.visibility = if (has) View.VISIBLE else View.GONE
            poll(list, empty)
        }, 600)
    }

    /** 面板中的一行：要么是系统文件下载，要么是端上视频任务。 */
    private sealed class Row {
        abstract val order: Long

        class File(val item: AppDownloadManager.Item, override val order: Long) : Row()
        class Video(val task: VideoTask, override val order: Long) : Row()
    }

    class Adapter(private val activity: androidx.fragment.app.FragmentActivity) :
        RecyclerView.Adapter<Adapter.VH>() {

        private val mainHandler = Handler(Looper.getMainLooper())

        private var rows = listOf<Row>()

        /** 刷新序号：多轮后台采集乱序返回时，只认最后一轮的数据。 */
        @Volatile
        private var refreshSeq = 0

        init {
            refresh()
        }

        fun refresh() {
            // recentIds/query 走系统 DownloadManager（逐条 binder 查询），快照还要排序；
            // 面板 600ms 轮询一次，全放主线程是慢性卡顿源——数据采集挪到后台线程，
            // 主线程只做赋值与通知。
            val seq = ++refreshSeq
            Thread {
                val fresh = runCatching {
                    val files = AppDownloadManager.recentIds().map { Row.File(AppDownloadManager.query(it), it) }
                    val videos = VideoDownloadManager.snapshot().map {
                        Row.Video(it, it.createdAt)
                    }
                    (files + videos).sortedByDescending { it.order }
                }.getOrNull()
                mainHandler.post {
                    if (seq != refreshSeq) return@post
                    if (fresh != null) rows = fresh
                    notifyDataSetChanged()
                }
            }.start()
        }

        fun filterDone() {
            // 已完成项从列表移除展示，文件保留：
            // 这里必须用 forget 而非 remove —— 系统 DownloadManager.remove 会连带删除已落盘的文件。
            rows.filterIsInstance<Row.File>()
                .filter { it.item.status == AppDownloadManager.STATUS_SUCCESSFUL }
                .forEach { AppDownloadManager.forget(it.item.id) }
            rows.filterIsInstance<Row.Video>()
                .filter { it.task.stage == VideoStage.DONE }
                .forEach { VideoDownloadManager.forget(it.task.id) }
            // 先同步裁剪当前列表（立即可见的反馈），再触发后台刷新做全量核对
            rows = rows.filterNot { row ->
                (row is Row.File && row.item.status == AppDownloadManager.STATUS_SUCCESSFUL) ||
                    (row is Row.Video && row.task.stage == VideoStage.DONE)
            }
            notifyDataSetChanged()
            refresh()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_download, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            when (val row = rows[position]) {
                is Row.File -> bindFile(holder, row.item)
                is Row.Video -> bindVideo(holder, row.task)
            }
        }

        private fun bindFile(holder: VH, it: AppDownloadManager.Item) {
            holder.name.text = it.filename
            holder.meta.text = when (it.status) {
                AppDownloadManager.STATUS_PENDING -> "等待中…"
                AppDownloadManager.STATUS_RUNNING -> "下载中 ${it.progress}%"
                AppDownloadManager.STATUS_PAUSED -> "已暂停 ${it.progress}%"
                AppDownloadManager.STATUS_SUCCESSFUL -> "已完成"
                AppDownloadManager.STATUS_FAILED -> "失败（点击打开文件夹定位）"
                else -> "未知"
            }
            holder.bar.progress = it.progress

            holder.actions.removeAllViews()
            when (it.status) {
                AppDownloadManager.STATUS_RUNNING, AppDownloadManager.STATUS_PENDING -> {
                    addBtn(holder.actions, "取消") { AppDownloadManager.remove(it.id); refresh() }
                }
                AppDownloadManager.STATUS_SUCCESSFUL -> {
                    addBtn(holder.actions, activity.getString(R.string.dl_open)) {
                        if (!AppDownloadManager.openFile(activity, it.id)) {
                            AppDownloadManager.openFolder(activity, it.id)
                        }
                    }
                    addBtn(holder.actions, activity.getString(R.string.dl_folder)) {
                        AppDownloadManager.openFolder(activity, it.id)
                    }
                }
                AppDownloadManager.STATUS_FAILED -> {
                    addBtn(holder.actions, activity.getString(R.string.dl_folder)) {
                        AppDownloadManager.openFolder(activity, it.id)
                    }
                }
            }
        }

        private fun bindVideo(holder: VH, task: VideoTask) {
            holder.name.text = task.filename
            holder.meta.text = videoStatusText(task)
            holder.bar.progress = task.progress

            holder.actions.removeAllViews()
            when (task.stage) {
                VideoStage.DONE -> {
                    addBtn(holder.actions, activity.getString(R.string.dl_open)) {
                        VideoDownloadManager.open(activity, task.id)
                    }
                    addBtn(holder.actions, activity.getString(R.string.dl_folder)) {
                        VideoDownloadManager.openFolder(activity, task.id)
                    }
                }
                VideoStage.PAUSED -> {
                    // 已下的分片/字节都保留着，「继续」从断点接着下，不从头再来
                    addBtn(holder.actions, "继续") {
                        VideoDownloadManager.resume(task.id)
                        refresh()
                    }
                    addBtn(holder.actions, "取消") {
                        VideoDownloadManager.cancel(task.id)
                        refresh()
                    }
                }
                VideoStage.FAILED -> {
                    addBtn(holder.actions, "重试") {
                        VideoDownloadManager.retry(task.id)
                        refresh()
                    }
                    addBtn(holder.actions, activity.getString(R.string.dl_folder)) {
                        VideoDownloadManager.openFolder(activity, task.id)
                    }
                    // 失败原因较长，单独一行展示，不挤在按钮里
                    holder.actions.addView(
                        TextView(holder.actions.context).apply {
                            text = task.message
                            textSize = 12f
                        }
                    )
                }
                VideoStage.CANCELLED -> Unit
                // 已经把成品往公共目录搬了，这一步不响应取消/暂停（搬完才算数）
                VideoStage.PUBLISHING -> Unit
                VideoStage.DOWNLOADING -> {
                    // 暂停只在下载阶段提供：暂停标志仅在下载循环的检查点被消费
                    // （转封装/转码/发布阶段不看它），其它阶段给暂停按钮就是死按钮
                    addBtn(holder.actions, "暂停") {
                        VideoDownloadManager.pause(task.id)
                        refresh()
                    }
                    addBtn(holder.actions, "取消") {
                        VideoDownloadManager.cancel(task.id)
                        refresh()
                    }
                }
                else -> {
                    // QUEUED / PLAYLIST / REMUXING / TRANSCODING：没有暂停检查点，只提供取消
                    addBtn(holder.actions, "取消") {
                        VideoDownloadManager.cancel(task.id)
                        refresh()
                    }
                }
            }
        }

        private fun videoStatusText(task: VideoTask): String = when (task.stage) {
            VideoStage.QUEUED -> if (task.message.isNotEmpty()) "${task.message}…" else "等待中…"
            VideoStage.PLAYLIST -> "解析播放列表…"
            // message 非空表示这一趟在做什么（如「下载音轨」）：HLS 的分离音轨要下两路，
            // 都显示成「下载中」会让人以为进度回退了
            VideoStage.DOWNLOADING ->
                if (task.message.isNotEmpty()) "${task.message} ${task.progress}%"
                else "下载中 ${task.progress}%"
            VideoStage.REMUXING -> "转封装为 MP4 ${task.progress}%"
            VideoStage.TRANSCODING ->
                if (task.progress >= 95) "转码完成，正在收尾…" else "转码为 MP4 ${task.progress}%"
            VideoStage.PUBLISHING -> "写入相册 Movies…"
            // 公共目录成功后相册可见；回退到私有目录时明确告知，避免用户到处找不到文件
            VideoStage.DONE ->
                if (task.contentUri != null) "已完成（MP4 · 相册 Movies/MiniBrowser）"
                else "已完成（MP4 · 应用私有目录）"
            // 暂停/失败都明确告诉用户「已下的内容还在」，否则会担心白下了而手动删掉重来
            VideoStage.PAUSED -> "已暂停 ${task.progress}%（已下载内容保留，可继续）"
            VideoStage.FAILED -> if (task.message.isNotEmpty()) "失败：${task.message}"
            else "失败（已下载内容保留，可重试）"
            VideoStage.CANCELLED -> "已取消"
        }

        private fun addBtn(container: ViewGroup, label: String, onClick: () -> Unit) {
            val b = Button(container.context, null, 0, R.style.ToolbarButton).apply {
                text = label
                setOnClickListener { onClick() }
            }
            container.addView(b)
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.dlName)
            val meta: TextView = v.findViewById(R.id.dlMeta)
            val bar: ProgressBar = v.findViewById(R.id.dlBar)
            val actions: ViewGroup = v.findViewById(R.id.dlActions)
        }
    }
}
