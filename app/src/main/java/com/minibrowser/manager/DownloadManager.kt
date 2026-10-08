package com.minibrowser.manager

import android.app.DownloadManager as AndroidDm
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 下载管理（对应 Electron 版 downloads.js / save-page.js 的下载部分）。
 * 使用系统 DownloadManager 落盘（自动处理 cookie / 重定向 / 断点），
 * 并通过轮询 Query 把进度回显到应用内「下载」面板（对应 Electron 的 added/updated/done 事件）。
 *
 * 注意：**只负责普通文件下载**。视频（HLS / 直链）统一交给
 * `com.minibrowser.download.VideoDownloadManager`，由它保证产物恒为 .mp4
 * （系统 DownloadManager 只会按 URL 后缀命名，无法把 m3u8/webm 变成 mp4）。
 */
object AppDownloadManager {

    /** 下载状态常量（与系统 DownloadManager 的 STATUS_* 对齐，供 UI 层引用）。 */
    const val STATUS_PENDING = AndroidDm.STATUS_PENDING
    const val STATUS_RUNNING = AndroidDm.STATUS_RUNNING
    const val STATUS_PAUSED = AndroidDm.STATUS_PAUSED
    const val STATUS_SUCCESSFUL = AndroidDm.STATUS_SUCCESSFUL
    const val STATUS_FAILED = AndroidDm.STATUS_FAILED

    private const val PREFS = "mb_downloads"
    private const val KEY_NAMES = "names"

    private lateinit var dm: AndroidDm
    private var prefs: SharedPreferences? = null

    /** id -> 展示名。DownloadManager 在查询返回前就要知道文件名，故本地留存一份。 */
    private val names = ConcurrentHashMap<Long, String>()

    fun init(context: Context) {
        val app = context.applicationContext
        dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as AndroidDm
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        restoreNames()
    }

    private fun restoreNames() {
        runCatching {
            val raw = prefs?.getString(KEY_NAMES, null) ?: return
            val obj = JSONObject(raw)
            obj.keys().forEach { key ->
                val id = key.toLongOrNull() ?: return@forEach
                names[id] = obj.optString(key)
            }
        }
    }

    private fun persistNames() {
        val p = prefs ?: return
        val obj = JSONObject()
        names.forEach { (k, v) -> obj.put(k.toString(), v) }
        p.edit().putString(KEY_NAMES, obj.toString()).apply()
    }

    /**
     * 由 WebView 的 DownloadListener 触发（普通文件下载）。
     * @param contentDisposition / mimeType 用于推断文件名，与浏览器一致。
     */
    fun enqueue(
        context: Context,
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String
    ): Long {
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val req = AndroidDm.Request(Uri.parse(url)).apply {
            setMimeType(mimeType.takeIf { it.isNotEmpty() })
            addRequestHeader("User-Agent", userAgent)
            setTitle(name)
            setNotificationVisibility(AndroidDm.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            applyDestination(context, name)
            allowScanningByMediaScanner()
        }
        val id = dm.enqueue(req)
        remember(id, name)
        return id
    }

    /**
     * 设置落盘位置。
     * 注意：setDestinationInExternalFilesDir 的 subPath **不能为 null**（系统实现会直接抛 NPE），
     * 且外部存储未挂载时 getExternalFilesDir 返回 null 会抛 IllegalStateException；
     * 这里统一兜底，失败则退回系统公共 Download 目录，再失败就用 DownloadManager 默认位置。
     */
    private fun AndroidDm.Request.applyDestination(context: Context, name: String) {
        val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "download" }
        runCatching { setDestinationInExternalFilesDir(context, null, safeName) }
            .onFailure {
                runCatching { setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName) }
            }
    }

    private fun remember(id: Long, name: String) {
        names[id] = name
        persistNames()
    }

    /**
     * 取消下载：停止任务并删除已下载的部分文件（系统 remove 的语义）。
     * 用于面板上的「取消」。
     */
    fun remove(id: Long) {
        runCatching { dm.remove(id) }
        names.remove(id)
        persistNames()
    }

    /**
     * 仅从应用内的下载列表移除（**保留文件**）。用于「清除已完成」。
     * 注意不能复用 [remove]——系统 DownloadManager.remove 会连带删除已完成的落盘文件。
     */
    fun forget(id: Long) {
        names.remove(id)
        persistNames()
    }

    data class Item(
        val id: Long,
        val filename: String,
        val status: Int,          // AndroidDm STATUS_*
        val progress: Int,        // 0..100
        val bytes: Long,
        val total: Long,
        val localUri: String?,
        val reason: Int
    )

    fun query(id: Long): Item {
        val q = AndroidDm.Query().setFilterById(id)
        runCatching {
            dm.query(q).use { c ->
                if (c != null && c.moveToFirst()) return cursorToItem(id, c)
            }
        }
        return Item(id, names[id] ?: "?", AndroidDm.STATUS_PENDING, 0, 0, 0, null, 0)
    }

    fun recentIds(): List<Long> = names.keys().toList()

    private fun cursorToItem(id: Long, c: Cursor): Item {
        val colStatus = c.getColumnIndex(AndroidDm.COLUMN_STATUS)
        val colBytes = c.getColumnIndex(AndroidDm.COLUMN_BYTES_DOWNLOADED_SO_FAR)
        val colTotal = c.getColumnIndex(AndroidDm.COLUMN_TOTAL_SIZE_BYTES)
        val colUri = c.getColumnIndex(AndroidDm.COLUMN_LOCAL_URI)
        val colReason = c.getColumnIndex(AndroidDm.COLUMN_REASON)
        val status = if (colStatus >= 0) c.getInt(colStatus) else AndroidDm.STATUS_PENDING
        val bytes = if (colBytes >= 0) c.getLong(colBytes) else 0L
        val total = if (colTotal >= 0) c.getLong(colTotal) else 0L
        val uri = if (colUri >= 0) c.getString(colUri) else null
        val reason = if (colReason >= 0) c.getInt(colReason) else 0
        val pct = if (total > 0) ((bytes * 100) / total).toInt() else 0
        return Item(
            id = id,
            filename = names[id] ?: "?",
            status = status,
            progress = pct,
            bytes = bytes,
            total = total,
            localUri = uri,
            reason = reason
        )
    }

    /** 打开已下载文件。 */
    fun openFile(context: Context, id: Long): Boolean {
        val item = query(id)
        val raw = item.localUri ?: return false
        return try {
            val uri = shareableUri(context, raw)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, guessMime(item.filename))
                addCategory(Intent.CATEGORY_DEFAULT)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "打开"))
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 「打开文件夹」：DownloadManager 落盘在应用专属目录，第三方文件管理器无法通过
     * DocumentsContract 直达（原实现对 file:// URI 调 buildDocumentUriUsingTree 必然失败）。
     * 改为拉起系统「下载」应用，这是最可靠且无需存储权限的做法。
     */
    fun openFolder(context: Context, id: Long) {
        val item = query(id)
        if (item.localUri == null) return
        try {
            context.startActivity(
                Intent(AndroidDm.ACTION_VIEW_DOWNLOADS).addCategory(Intent.CATEGORY_DEFAULT)
            )
        } catch (_: Exception) {
            runCatching { openFile(context, id) }
        }
    }

    /**
     * DownloadManager 的 COLUMN_LOCAL_URI 在写入应用专属目录时返回 file:// URI，
     * Android 7.0+ 直接把它交给其它应用会抛 FileUriExposedException，故统一经 FileProvider 转换。
     */
    private fun shareableUri(context: Context, raw: String): Uri {
        val u = Uri.parse(raw)
        if (u.scheme != "file") return u
        val file = u.path?.let { File(it) } ?: return u
        if (!file.exists()) return u
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrDefault(u)
    }

    private fun guessMime(name: String): String = when {
        name.endsWith(".mp4", ignoreCase = true) -> "video/mp4"
        name.endsWith(".webm", ignoreCase = true) -> "video/webm"
        name.endsWith(".m3u8", ignoreCase = true) -> "application/vnd.apple.mpegurl"
        name.endsWith(".pdf", ignoreCase = true) -> "application/pdf"
        name.endsWith(".html", ignoreCase = true) || name.endsWith(".htm", ignoreCase = true) -> "text/html"
        else -> "*/*"
    }
}
