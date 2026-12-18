package com.minibrowser.download

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 视频产物的落盘策略：**优先公共 Movies（相册可见），失败回退应用私有 Movies**。
 *
 * 为什么要做成「两段式」而不是「一开始就写公共目录」：
 *  - API 29+ 的 scoped storage 下应用无法用 File API 往公共目录写（即便有权限也只给读媒体），
 *    唯一合法路径是 MediaStore 插入 → 流式写入 → `IS_PENDING` 收尾；
 *  - API 24..28 需要 `WRITE_EXTERNAL_STORAGE` 才能直写公共目录，运行时拿不到就得回退。
 *
 * 而转封装/转码（[Mp4Remuxer] / [MediaTranscoder]）只认**文件路径**，所以管线仍然是
 * 「先在应用私有 Movies 暂存 → 再发布到公共目录 → 删掉暂存」：
 * 代价是发布阶段多一次全量拷贝（峰值占用约为成品的 2 倍），换来的是
 * 「公共目录失败不留残档」「私有回退永远可用」「公共目录里不会出现半成品」。
 */
object VideoOutputStore {

    private const val TAG = "VideoOutputStore"

    /** 公共 Movies 下的子目录：不与用户自己的视频混在一起（相册里表现为 Movies/MiniBrowser）。 */
    const val PUBLIC_SUBDIR = "MiniBrowser"

    /** 系统「文件」应用的 provider authority，用于「打开文件夹」定位到公共目录。 */
    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    private const val MIME_MP4 = "video/mp4"

    /** 文件名去重时最多尝试的序号，防呆（正常一两次就能定名）。 */
    private const val MAX_NAME_TRIES = 200

    private const val COPY_BUFFER = 256 * 1024

    /**
     * 发布结果。
     *
     * @param contentUri 公共条目的 content URI；为 null 表示「没进公共目录」
     *   （要么回退了私有目录，要么是 API 28 及以下直写文件、靠媒体扫描入库）
     * @param path 绝对路径，仅用于展示与私有回退时的 FileProvider 打开
     * @param public 是否已落到公共 Movies 目录
     */
    data class Published(val contentUri: String?, val path: String, val public: Boolean)

    /**
     * 把暂存件 [source] 发布到公共 Movies。
     *
     * 成功时删除 [source]（内容已进公共目录，留着就是占两份空间）；
     * 失败时**保留** [source] 并把它当作最终产物返回（私有回退），调用方无需再处理。
     */
    fun publish(context: Context, source: File, displayName: String): Published {
        val name = uniquePublicName(context, displayName)
        val published = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishViaMediaStore(context, source, name)
        } else {
            publishLegacy(context, source, name)
        }
        if (published != null) {
            runCatching { source.delete() }
            return published
        }
        Log.w(TAG, "公共 Movies 发布不可用，回退应用私有目录：${source.absolutePath}")
        return Published(contentUri = null, path = source.absolutePath, public = false)
    }

    /**
     * 批量校验公共条目是否还在（用户可能在相册里把视频删了）。
     *
     * @return null 表示校验本身不可用（provider 异常 / 无结果集）；调用方此时应保守地全部保留，
     *   以免一次异常把历史记录全吞掉。
     */
    fun aliveEntryIds(context: Context, uris: List<String>): Set<Long>? {
        val ids = uris.mapNotNull { it.substringAfterLast('/').toLongOrNull() }
        if (ids.isEmpty()) return emptySet()
        val placeholders = ids.joinToString(",") { "?" }
        return runCatching {
            val alive = HashSet<Long>()
            // 游标为 null = 校验本身不可用（provider 拒绝/内部错误），必须返回 null
            // 让调用方保守保留全部；若当成空集，会被解读为「所有条目都已死」，
            // 一次查询异常就能吞掉全部历史记录。
            val cursor = context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns._ID} IN ($placeholders)",
                ids.map { it.toString() }.toTypedArray(),
                null
            ) ?: return@runCatching null
            cursor.use { c ->
                while (c.moveToNext()) alive.add(c.getLong(0))
            }
            alive
        }.getOrNull()
    }

    /** 公共 Movies 目录（API 29+ 只用于拼展示路径，不能直接往里写文件）。 */
    @Suppress("DEPRECATION", "SENSELESS_COMPARISON")
    private fun publicMoviesDir(): File {
        // 平台签名在部分 SDK 上标注为非空，这里的 null 兜底是为了外部存储未挂载的情形，
        // 不必为「恒真/恒假」的告警改逻辑
        val dir: File? = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return dir ?: File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_MOVIES)
    }

    // ---------------- API 29+：MediaStore ----------------

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishViaMediaStore(context: Context, source: File, name: String): Published? {
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_MP4)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$PUBLIC_SUBDIR")
            // 写完之前置 pending：相册/其它应用看不到半成品，失败时直接 delete 也不会留残档
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return null

        var written = false
        try {
            val out = resolver.openOutputStream(uri, "w")
            if (out != null) {
                out.use { o ->
                    FileInputStream(source).use { input -> input.copyTo(o, COPY_BUFFER) }
                    o.flush()
                }
                written = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "写入公共 Movies 失败：${e.message}")
        } finally {
            if (written) {
                val clear = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                runCatching { resolver.update(uri, clear, null, null) }
            } else {
                runCatching { resolver.delete(uri, null, null) }
            }
        }
        if (!written) return null

        // 时长/宽高等元数据由 MediaProvider 异步补齐；这里把实际采用的 DISPLAY_NAME 读回来，
        // 保证面板显示的名字与相册里的一致（同名冲突时 provider 可能自行改名）
        val actual = queryDisplayName(context, uri) ?: name
        return Published(
            // 落库前把 URI 归一成 media/external 形式：external_primary 虽是合法卷名，
            // 但播放器/工具链对 content://media/external/video/media/<id> 的兼容性最好
            contentUri = canonicalUri(uri),
            path = File(publicMoviesDir(), "$PUBLIC_SUBDIR/$actual").absolutePath,
            public = true
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun canonicalUri(uri: android.net.Uri): String = runCatching {
        ContentUris.withAppendedId(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentUris.parseId(uri)
        ).toString()
    }.getOrDefault(uri.toString())

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun queryDisplayName(context: Context, uri: android.net.Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    // ---------------- API 24..28：直写公共目录 + 媒体扫描 ----------------

    @Suppress("DEPRECATION")
    private fun publishLegacy(context: Context, source: File, name: String): Published? {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return null

        val dir = File(publicMoviesDir(), PUBLIC_SUBDIR)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val target = File(dir, name)

        // 暂存目录与公共目录同在 /storage/emulated/0，优先 rename（等价移动，不做全量拷贝）
        if (!source.renameTo(target)) {
            val copied = runCatching {
                FileInputStream(source).use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output, COPY_BUFFER) }
                }
            }.isSuccess
            if (!copied) {
                runCatching { target.delete() }
                return null
            }
            runCatching { source.delete() }
        }
        // 让媒体库收录，相册才看得见（旧机器没有 MediaStore 写入路径，必须走扫描）
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(MIME_MP4), null)
        return Published(contentUri = null, path = target.absolutePath, public = true)
    }

    // ---------------- 定名 ----------------

    /** 公共目录里已有同名视频时加 (1)(2)… 后缀，与私有侧的 uniqueFile 语义一致。 */
    private fun uniquePublicName(context: Context, name: String): String {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = name
        var i = 1
        while (i <= MAX_NAME_TRIES && existsInPublic(context, candidate)) {
            candidate = "$stem ($i)$ext"
            i++
        }
        return candidate
    }

    private fun existsInPublic(context: Context, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            // 只比 DISPLAY_NAME，不拼 RELATIVE_PATH：多跳一个序号无副作用，
            // 漏判却会盖掉用户已有视频，宁可保守。
            return runCatching {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(name),
                    null
                )?.use { it.count > 0 } ?: false
            }.getOrDefault(false)
        }
        return File(File(publicMoviesDir(), PUBLIC_SUBDIR), name).exists()
    }
}
