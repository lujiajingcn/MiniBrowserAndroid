package com.minibrowser.manager

import android.app.DownloadManager as AndroidDm
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 下载管理（对应 Electron 版 downloads.js / save-page.js 的下载部分）。
 *
 * 两条落盘链路：
 *  1) 默认：系统 DownloadManager（自动处理 cookie / 重定向 / 断点），
 *     通过轮询 Query 把进度回显到应用内「下载」面板；
 *  2) 指定目录 / 下载前询问：应用自己下载到 SAF 返回的 Uri（[enqueueToUri]）。
 *     DownloadManager 不支持任意 SAF 目录，所以这条链路由 `HttpURLConnection` 自己拉取，
 *     同样带 Cookie/UA，并复用面板的进度回显。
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

    // ---------------- 自研下载（SAF 指定 Uri） ----------------
    private class CustomTask(
        val id: Long,
        val filename: String,
        @Volatile var item: Item,
        val cancel: AtomicBoolean = AtomicBoolean(false)
    )

    private val customTasks = ConcurrentHashMap<Long, CustomTask>()
    private val customSeq = AtomicLong(-1L)
    private val customLock = Any()

    private class CancelledException : IOException("已取消")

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

    /** 安全化文件名（去掉文件系统不允许的字符）。 */
    fun safeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "download" }

    /**
     * 由 WebView 的 DownloadListener 触发（默认落盘：系统 DownloadManager）。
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
     * 下载到指定 Uri（SAF 创建的文档 Uri，或 file:// Uri）：
     * 用于「下载前询问保存位置」与「设置里指定下载目录」两条链路。
     * 进度与完成状态通过 [query]/[recentIds] 回显到下载面板，与系统下载条目统一展示。
     */
    fun enqueueToUri(
        context: Context,
        url: String,
        userAgent: String,
        mimeType: String,
        filename: String,
        destUri: Uri
    ): Long {
        val app = context.applicationContext
        val name = safeName(filename)
        val id = synchronized(customLock) { customSeq.getAndDecrement() }
        val task = CustomTask(
            id = id,
            filename = name,
            item = Item(id, name, STATUS_PENDING, 0, 0, 0, null, 0)
        )
        customTasks[id] = task
        // CookieManager 须在主线程取（调用方是 UI 线程）；后台线程拿 Cookie 可能触发 WebView 线程校验
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        Thread {
            runCustomDownload(app, task, url, userAgent, cookie, destUri)
        }.start()
        return id
    }

    private fun updateCustom(task: CustomTask, transform: (Item) -> Item) {
        synchronized(task) {
            if (customTasks[task.id] !== task) return
            task.item = transform(task.item)
        }
    }

    private fun deleteDestination(context: Context, uri: Uri) {
        runCatching {
            if (uri.scheme == "file") {
                uri.path?.let { File(it).delete() }
            } else {
                context.contentResolver.delete(uri, null, null)
            }
        }
    }

    private fun runCustomDownload(
        context: Context,
        task: CustomTask,
        url: String,
        userAgent: String,
        cookie: String?,
        destUri: Uri
    ) {
        if (task.cancel.get()) {
            customTasks.remove(task.id, task)
            return
        }
        updateCustom(task) { it.copy(status = STATUS_RUNNING) }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                useCaches = false
                setRequestProperty("User-Agent", userAgent.ifEmpty { DEFAULT_UA })
                setRequestProperty("Accept-Encoding", "identity")
                cookie?.takeIf { it.isNotEmpty() }?.let { setRequestProperty("Cookie", it) }
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val input = conn.inputStream ?: throw IOException("响应为空")
            val output = if (destUri.scheme == "file") {
                val path = destUri.path ?: throw IOException("无效的保存路径")
                File(path).parentFile?.mkdirs()
                FileOutputStream(File(path), false)
            } else {
                context.contentResolver.openOutputStream(destUri, "w") ?: throw IOException("无法写入所选位置")
            }
            var written = 0L
            var lastReport = 0L
            input.use { ins ->
                output.use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (task.cancel.get()) throw CancelledException()
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 200L || (total > 0 && written >= total)) {
                            lastReport = now
                            val pct = if (total > 0) ((written * 100) / total).toInt().coerceIn(0, 100) else 0
                            updateCustom(task) {
                                it.copy(status = STATUS_RUNNING, progress = pct, bytes = written, total = total)
                            }
                        }
                    }
                    out.flush()
                }
            }
            if (task.cancel.get()) throw CancelledException()
            updateCustom(task) {
                it.copy(
                    status = STATUS_SUCCESSFUL,
                    progress = 100,
                    bytes = written,
                    total = if (total > 0) total else written,
                    localUri = destUri.toString()
                )
            }
        } catch (_: CancelledException) {
            deleteDestination(context, destUri)
            customTasks.remove(task.id, task)
        } catch (e: Exception) {
            deleteDestination(context, destUri)
            updateCustom(task) {
                it.copy(status = STATUS_FAILED, reason = e.message?.hashCode() ?: 0, progress = it.progress)
            }
            // 失败条目保留在面板里，用户可点「打开文件夹」或重新下载
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 设置落盘位置。
     * 注意：setDestinationInExternalFilesDir 的 subPath **不能为 null**（系统实现会直接抛 NPE），
     * 且外部存储未挂载时 getExternalFilesDir 返回 null 会抛 IllegalStateException；
     * 这里统一兜底，失败则退回系统公共 Download 目录，再失败就用 DownloadManager 默认位置。
     */
    private fun AndroidDm.Request.applyDestination(context: Context, name: String) {
        val safe = safeName(name)
        runCatching { setDestinationInExternalFilesDir(context, null, safe) }
            .onFailure {
                runCatching { setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safe) }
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
        if (id < 0L) {
            customTasks[id]?.cancel?.set(true)
            customTasks.remove(id)
            return
        }
        runCatching { dm.remove(id) }
        names.remove(id)
        persistNames()
    }

    /**
     * 仅从应用内的下载列表移除（**保留文件**）。用于「清除已完成」。
     * 注意不能复用 [remove]——系统 DownloadManager.remove 会连带删除已完成的落盘文件。
     */
    fun forget(id: Long) {
        if (id < 0L) {
            customTasks.remove(id)
            return
        }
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
        if (id < 0L) {
            val task = customTasks[id]
            return task?.let { synchronized(it) { it.item } }
                ?: Item(id, "?", AndroidDm.STATUS_FAILED, 0, 0, 0, null, 0)
        }
        val q = AndroidDm.Query().setFilterById(id)
        runCatching {
            dm.query(q).use { c ->
                if (c != null && c.moveToFirst()) return cursorToItem(id, c)
            }
        }
        return Item(id, names[id] ?: "?", AndroidDm.STATUS_PENDING, 0, 0, 0, null, 0)
    }

    fun recentIds(): List<Long> = names.keys.toList() + customTasks.keys.toList()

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

    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
}
