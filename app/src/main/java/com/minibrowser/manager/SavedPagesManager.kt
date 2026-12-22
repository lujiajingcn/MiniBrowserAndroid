package com.minibrowser.manager

import android.content.Context
import android.net.Uri
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 已保存页面（离线存档）扫描（移植自 Electron 版 saved-pages.js 的列表/删除部分）。
 * 存档目录与 MainActivity.saveCurrentPage 的写入位置一致：
 * getExternalFilesDir("saved_pages")（不可用时回退 filesDir/saved_pages）。
 */
object SavedPagesManager {

    data class SavedPage(
        val file: File,
        val name: String,
        val size: Long,
        val mtime: Long,
        val type: String
    )

    fun dir(context: Context): File {
        val base = context.getExternalFilesDir("saved_pages") ?: File(context.filesDir, "saved_pages")
        base.mkdirs()
        return base
    }

    fun list(context: Context): List<SavedPage> {
        val d = dir(context)
        val files = d.listFiles { f ->
            f.isFile && (f.name.endsWith(".mhtml", true) || f.name.endsWith(".html", true) || f.name.endsWith(".htm", true))
        } ?: return emptyList()
        return files.map { f ->
            val type = when {
                f.name.endsWith(".mhtml", true) -> "MHTML"
                else -> "HTML"
            }
            SavedPage(f, f.name, f.length(), f.lastModified(), type)
        }.sortedByDescending { it.mtime }
    }

    fun fileUri(file: File): String = Uri.fromFile(file).toString()

    fun delete(context: Context, file: File): Boolean {
        // 只允许删除存档目录内的文件
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val base = runCatching { dir(context).canonicalFile }.getOrNull() ?: return false
        if (target.parentFile != base) return false
        return target.delete()
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    fun formatTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
}
