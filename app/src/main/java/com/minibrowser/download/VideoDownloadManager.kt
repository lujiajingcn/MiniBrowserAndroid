package com.minibrowser.download

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * 视频下载编排（对应 Electron 版 video-download.js 的 startVideoDownload / runFfmpeg）。
 *
 * 与桌面端一一对应的行为：
 *  - **产物恒为 .mp4**：HLS 分段下载后转封装（≈ `-c copy`），装不下时重编码（≈ `libx264+aac`）；
 *  - **请求头**：Referer / Origin / UA / Cookie（等价 ffmpeg 的输入侧选项，防盗链关键）；
 *  - **进度与取消**：下载占 0..80、转封装/转码占 80..100，取消即中断并清理半成品；
 *  - **任务面板**：任务以 [VideoTask] 快照暴露，由 DownloadsSheet 轮询展示（对应 added/updated/done）；
 *  - **失败不留残档**：任何失败路径都会删掉目标文件，避免留下 0 字节的假 mp4。
 *
 * 与桌面端的两处必要差异：
 *  1) 没有 ffmpeg，转封装/转码由 MediaExtractor/MediaMuxer/MediaCodec 承担；
 *     **HLS 的分离音轨（`#EXT-X-MEDIA:TYPE=AUDIO`）也得自己下**——ffmpeg 会自动挑音轨，
 *     端上不处理就会下出无声的 MP4（详见 [downloadHls]）；
 *  2) 落盘分两段：先在应用私有 `Movies` 里出成品（scoped storage 下无需存储权限），
 *     再交给 [VideoOutputStore] 发布到公共 `Movies/MiniBrowser`（相册可见）；
 *     发布失败就保留私有副本作为回退。
 */
object VideoDownloadManager {

    private const val PREFS = "mb_video_downloads"
    private const val KEY_ITEMS = "items"
    private const val MAX_PERSISTED = 50
    private const val ID_PREFIX = "vid-"
    private const val TAG = "VideoDownloadManager"

    /** 单个分片的下载+校验尝试次数。链路偶发成片截断时靠它自愈（配合退避熬过坏窗口）。 */
    private const val SEGMENT_ATTEMPTS = 4

    /** MPEG-TS 包长与同步字节（结构校验用）。 */
    private const val TS_PACKET_SIZE = 188L
    private const val TS_SYNC_BYTE: Byte = 0x47

    /** 独立音轨转 AAC 的中间文件名（放在 cache/video-tmp 下，收尾统一清理）。 */
    private const val AUDIO_AAC_TEMP = "audio-aac.m4a"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = ConcurrentHashMap<String, VideoTask>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    /**
     * 暂停标志：与取消分开。命中后管线抛 [DownloadPausedException]，
     * **已下载的分片保留在盘上**，恢复时按 [resumes] 里的断点继续。
     */
    private val pauseFlags = ConcurrentHashMap<String, AtomicBoolean>()

    /**
     * 断点：id -> 该任务「已完成到哪儿」的记录。暂停/失败时写下来，
     * 恢复/重试时读出来决定从哪继续（HLS 记录已完成的分片下标，直链记录已落盘字节数）。
     *
     * 存在内存里即可——进程被杀后任务本身也会被 [restore] 判为中断，用户重新下载更简单。
     */
    private class ResumePoint(
        /** HLS：已完整下载并追加进临时文件的分片数量（下一片从 [nextSegment] 开始）。 */
        val nextSegment: Int = 0,
        /** 直链：临时文件里已经落盘的字节数（续传时发 Range: bytes=<该值>-）。 */
        val downloadedBytes: Long = 0L
    )

    private val resumes = ConcurrentHashMap<String, ResumePoint>()

    /**
     * id -> 原始请求。恢复/重试要靠它重新起一次管线（请求体不可序列化，
     * 所以只放内存；进程重启后 [restore] 会把未完成任务标为 FAILED，用户重新下载即可）。
     */
    private val requests = ConcurrentHashMap<String, VideoRequest>()

    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null

    /** 恢复完成闩：[restore] 结束前的 [persist] 一律跳过（见 [init] 与 [persist] 的注释）。 */
    private val restoreFinished = AtomicBoolean(false)

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // restore() 含 prefs 磁盘读 + MediaStore 批量校验（binder 调用），放主线程会拖慢启动。
        // 异步化后由 restoreFinished 闩与 persist 互斥：恢复完成前的 persist 一律跳过——
        // 此时 tasks 里只可能有刚 enqueue 的新任务（恢复合并后的下一次 persist 会把它
        // 一并写入，不丢），而历史条目在面板上尚不可见、不可能被 forget，跳过不损失任何用户操作。
        scope.launch {
            restore()
            restoreFinished.set(true)
        }
    }

    /** 该 id 是否属于视频任务（下载面板据此分流到本模块）。 */
    fun isVideoTask(id: String): Boolean = id.startsWith(ID_PREFIX)

    /**
     * 入队一次视频下载，立即返回任务 id（不等下载完成）。
     * 失败的原因通过任务快照的 [VideoTask.message] 回显。
     */
    fun enqueue(request: VideoRequest): String {
        require(appContext != null) { "VideoDownloadManager 未初始化" }
        val id = ID_PREFIX + System.currentTimeMillis().toString(36) + "-" +
            Random.nextInt(0x10000).toString(16)
        val safe = safeBaseName(request.title, "video") + ".mp4"
        tasks[id] = VideoTask(
            id = id,
            filename = safe,
            url = request.url,
            stage = VideoStage.QUEUED,
            progress = 0,
            message = "",
            outputPath = null,
            contentUri = null,
            createdAt = System.currentTimeMillis()
        )
        cancelFlags[id] = AtomicBoolean(false)
        pauseFlags[id] = AtomicBoolean(false)
        requests[id] = request
        scope.launch { runPipeline(id, request) }
        return id
    }

    /** 当前全部视频任务（含已完成的历史记录），按时间倒序。 */
    fun snapshot(): List<VideoTask> = tasks.values.sortedByDescending { it.createdAt }

    /**
     * 探测 HLS 主播放列表的清晰度变体（用于下载前让用户选清晰度）。
     * 非 master 播放列表 / 请求失败时返回空列表，调用方按「自动」处理。
     * 阻塞网络调用，必须在后台线程执行。
     */
    fun probeHlsVariants(request: VideoRequest): List<M3u8Variant> {
        return runCatching {
            // 只探一次（不重试）：失败就直接走「自动」下载，不让用户长时间干等
            val text = HttpFetcher.getText(request.url, request, attempts = 1)
            if (!M3u8Parser.isMasterPlaylist(text)) return emptyList()
            M3u8Parser.parseVariants(text, request.url)
                .sortedByDescending { it.bandwidth }
        }.getOrElse { emptyList() }
    }

    /** 探测 DASH MPD 的视频 Representation（清晰度选择用）；失败返回空列表。阻塞调用。 */
    fun probeDashVariants(request: VideoRequest): List<DashRep> {
        return runCatching {
            val text = HttpFetcher.getText(request.url, request, attempts = 1)
            DashParser.parse(text, request.url).reps
                .filter { it.contentType == "video" || it.mimeType.startsWith("video/") }
                .sortedByDescending { it.bandwidth }
        }.getOrElse { emptyList() }
    }

    /**
     * 取消任务。进行中的任务置取消标志，由管线在下一个检查点自行中止；
     * [VideoStage.PAUSED] 的任务协程已经退出、没人在轮询标志，必须就地清理。
     * 已完成/失败/已取消的任务取消无效。
     */
    fun cancel(id: String) {
        cancelFlags[id]?.set(true)
        val task = tasks[id] ?: return
        if (task.stage != VideoStage.PAUSED) return
        // ★ 暂停态管线的协程早已随 DownloadPausedException 退出，置标志没人消费：
        // 面板上的「取消」会是死按钮，临时文件还一直占着磁盘。就地清理：
        // 删掉按任务 id 命名的临时文件、清断点、标 CANCELLED。
        // （不带 id 的共享临时文件 segment.part / audio-aac.m4a 等不能删——别的任务可能正在用。）
        appContext?.let { ctx ->
            val workDir = File(ctx.cacheDir, "video-tmp")
            for (prefix in listOf("hls-v", "hls-a", "direct")) {
                for (ext in listOf("mp4", "ts", "part")) {
                    runCatching { File(workDir, "$prefix-$id.$ext").delete() }
                }
            }
        }
        pauseFlags.remove(id)
        resumes.remove(id)
        update(id) { it.copy(stage = VideoStage.CANCELLED, message = "已取消") }
    }

    /**
     * 暂停进行中的任务：管线会在下一个检查点中止，**已下载的数据保留**。
     * 已完成/失败/已暂停的任务忽略（面板此时也不显示暂停按钮）。
     */
    fun pause(id: String) {
        val task = tasks[id] ?: return
        if (!task.running) return
        pauseFlags[id]?.set(true)
    }

    /**
     * 从断点继续（仅 [VideoStage.PAUSED]）。
     *
     * 与重试的区别：重试允许从 [VideoStage.FAILED] 出发，且失败原因可能被网络抖动
     * 造成，继续时同样不该从头再来——两者都用同一个断点，只是允许的起始状态不同。
     */
    fun resume(id: String) {
        val task = tasks[id] ?: return
        if (task.stage != VideoStage.PAUSED) return
        val resumeAt = resumes[id]
        val request = requests[id] ?: return
        if (resumeAt == null) {
            // 没有断点（暂停发生在任何字节落盘之前）→ 等价于重新下载
            restart(id, request)
            return
        }
        pauseFlags[id]?.set(false)
        cancelFlags[id]?.set(false)
        update(id) { it.copy(stage = VideoStage.QUEUED, message = "继续下载", progress = it.progress) }
        scope.launch { runPipeline(id, request, resumeAt) }
    }

    /**
     * 重试失败的任务：从断点继续。
     *
     * 与「重新下载」的区别是**已下载的分片不重下**——弱网/大文件下这个差别很关键。
     * 若失败发生在任何字节落盘之前（[resumes] 里没记录），退化为重新下载。
     */
    fun retry(id: String) {
        val task = tasks[id] ?: return
        if (task.stage != VideoStage.FAILED) return
        // 请求体只在内存里（进程重启后丢失）。能从 URL 重建就重建——少了页面 UA /
        // Referer 可能被防盗链拦，但总比点「重试」毫无反应要好。
        val request = requests[id] ?: run {
            if (task.url.isEmpty()) return
            VideoRequest(
                url = task.url,
                kind = SourceKind.classify(task.url),
                title = task.filename,
                referer = null,
                userAgent = null
            )
        }
        requests[id] = request
        val resumeAt = resumes[id]
        if (resumeAt == null) {
            restart(id, request)
            return
        }
        pauseFlags[id]?.set(false)
        cancelFlags[id]?.set(false)
        update(id) { it.copy(stage = VideoStage.QUEUED, message = "重试中", progress = it.progress) }
        scope.launch { runPipeline(id, request, resumeAt) }
    }

    /** 从头重跑：清掉断点与半成品，等价于用户重新点了一次下载。 */
    private fun restart(id: String, request: VideoRequest) {
        pauseFlags[id]?.set(false)
        cancelFlags[id]?.set(false)
        resumes.remove(id)
        update(id) { it.copy(stage = VideoStage.QUEUED, message = "重新下载", progress = 0) }
        scope.launch { runPipeline(id, request, null) }
    }

    /** 仅从面板列表移除（**保留已下载的文件**），与 AppDownloadManager.forget 语义一致。 */
    fun forget(id: String) {
        // ★ 先置取消标志，且标志条目留给管线退出的 finally 自行清理：进行中的管线
        // 靠轮询 cancelFlags[id] 决定是否中止；这里若直接把条目 remove，isCancelled
        // 永远取不到标志而恒为 false——「忘记」一个下载中的任务停不下它，
        // 它还会继续下载并把成品发布到公共目录。非运行中的任务没有协程要清，直接删。
        cancelFlags[id]?.set(true)
        val wasRunning = tasks[id]?.running == true
        tasks.remove(id)
        if (!wasRunning) cancelFlags.remove(id)
        pauseFlags.remove(id)
        resumes.remove(id)
        requests.remove(id)
        persist()
    }

    /**
     * 打开已下载的 MP4。
     *  - 已进公共目录（有 contentUri）：直接用 MediaStore URI 交给播放器/图库；
     *  - 私有回退（或 API 28 及以下直写公共目录）：经 FileProvider，Android 7+ 不会抛
     *    FileUriExposedException。
     */
    fun open(context: Context, id: String): Boolean {
        val task = tasks[id] ?: return false

        val uri = task.contentUri?.let { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
        if (uri != null) {
            val launched = runCatching {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(intent, "打开"))
            }.isSuccess
            if (launched) return true
        }

        val path = task.outputPath ?: return false
        val file = File(path)
        if (!file.exists() || file.length() <= 0L) return false
        return runCatching {
            val fileUri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, "video/mp4")
                addCategory(Intent.CATEGORY_DEFAULT)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "打开"))
            true
        }.getOrDefault(false)
    }

    /**
     * 「打开文件夹」。
     *  - 公共目录：用 document URI 让系统「文件」应用直接定位到 `Movies/MiniBrowser`，
     *    这条路径用户在相册/文件管理器里也能自己找到；
     *  - 私有回退目录：第三方文件管理器无法直达，只能拉起系统「下载」应用（旧行为）。
     */
    fun openFolder(context: Context, id: String) {
        val task = tasks[id] ?: return
        if (task.outputPath == null) return
        if (task.contentUri != null) {
            val opened = runCatching {
                val doc = DocumentsContract.buildDocumentUri(
                    VideoOutputStore.EXTERNAL_STORAGE_AUTHORITY,
                    "primary:${Environment.DIRECTORY_MOVIES}/${VideoOutputStore.PUBLIC_SUBDIR}"
                )
                context.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(doc, DocumentsContract.Document.MIME_TYPE_DIR)
                        .addCategory(Intent.CATEGORY_DEFAULT)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            if (opened) return
        }
        runCatching {
            context.startActivity(
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                    .addCategory(Intent.CATEGORY_DEFAULT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    // ---------------- 管线 ----------------

    /**
     * 跑一次管线。
     *
     * @param resumeAt 断点（null = 从头开始）。恢复/重试时传入，
     *   让 HLS 从第 [ResumePoint.nextSegment] 片继续、直链用 Range 从
     *   [ResumePoint.downloadedBytes] 继续，已下载的部分不重下。
     */
    private suspend fun runPipeline(id: String, request: VideoRequest, resumeAt: ResumePoint? = null) {
        val context = appContext ?: return
        val isCancelled = { cancelFlags[id]?.get() == true }
        val isPaused = { pauseFlags[id]?.get() == true }
        val workDir = File(context.cacheDir, "video-tmp").apply { mkdirs() }
        // 暂存目录 = 应用私有 Movies：转封装/转码只认文件路径，写私有目录最稳；
        // 它同时是「发布到公共目录失败」时的回退位置（见 VideoOutputStore.publish）。
        val stageDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        stageDir.mkdirs()
        val staged = uniqueFile(stageDir, safeBaseName(request.title, "video") + ".mp4")
        update(id) { it.copy(filename = staged.name) }

        var temp: File? = null
        var audioTemp: File? = null
        try {
            val video: File = when (request.kind) {
                SourceKind.HLS -> {
                    // HLS 可能返回两路：视频 playlist + 独立音轨 playlist（EXT-X-MEDIA）
                    val downloads = downloadHls(request, workDir, id, isCancelled, isPaused, resumeAt)
                    audioTemp = downloads.audio
                    downloads.video
                }
                SourceKind.DASH -> {
                    val downloads = downloadDash(request, workDir, id, isCancelled, isPaused)
                    audioTemp = downloads.audio
                    downloads.video
                }
                SourceKind.MP4, SourceKind.OTHER ->
                    downloadDirect(request, workDir, id, isCancelled, isPaused, resumeAt)
            }
            // 记下来供 finally 清理：无论成功/失败/取消都不留临时文件
            // （「已是 MP4」分支走 rename，原路径已不存在，再删一次也无害）
            temp = video
            if (isCancelled()) throw DownloadCancelledException()

            val probe = Mp4Remuxer.probe(video)
            // 音轨优先级：变体自带音轨时就用它（原始 A/V 时序最可靠，也不必多一次合并），
            // 确实没有音轨时才回落到独立音轨
            if (probe.audioMime != null && audioTemp != null) {
                Log.i(TAG, "变体已自带音轨，忽略 EXT-X-MEDIA 的独立音轨")
            }
            val separateAudio = if (probe.audioMime == null) {
                prepareSeparateAudio(audioTemp, workDir, id, isCancelled)
            } else {
                null
            }

            when {
                // 有独立音轨：必须走「两路合并」——「已是 MP4 就直接落盘」的快路径在这里不成立
                // （那正是产出无声文件的路径）
                separateAudio != null && Mp4Remuxer.isVideoMp4Compatible(probe.videoMime) -> {
                    update(id) { it.copy(stage = VideoStage.REMUXING, progress = 80, message = "合并音轨") }
                    val ok = Mp4Remuxer.remuxPair(
                        video, separateAudio, staged,
                        onProgress = { p -> mapProgress(id, 80, 95, p) },
                        isCancelled = isCancelled
                    )
                    if (!ok) {
                        if (isCancelled()) throw DownloadCancelledException()
                        // 合并失败不硬失败：至少保住画面，别让用户白下一次；失败原因进 logcat
                        Log.w(TAG, "音轨合并失败，降级为仅视频")
                        if (!Mp4Remuxer.remux(
                                video, staged,
                                onProgress = { p -> mapProgress(id, 80, 95, p) },
                                isCancelled = isCancelled
                            )
                        ) throw IOException("转封装失败")
                    }
                    update(id) { it.copy(message = "") }
                }

                // 源本身就是标准 MP4：无需重写，直接落盘（等价桌面端「直链也过 ffmpeg 但结果相同」）
                probe.hasVideo && probe.mp4Compatible && Mp4Remuxer.isAlreadyMp4(video) -> {
                    update(id) { it.copy(stage = VideoStage.REMUXING, progress = 85, message = "") }
                    moveTo(video, staged)
                    temp = null
                }

                // 编码装得进 MP4（H.264/H.265 + AAC 等）：无损转封装
                probe.hasVideo && probe.mp4Compatible -> {
                    update(id) { it.copy(stage = VideoStage.REMUXING, progress = 80, message = "") }
                    val ok = Mp4Remuxer.remux(
                        video, staged,
                        onProgress = { p -> mapProgress(id, 80, 95, p) },
                        isCancelled = isCancelled
                    )
                    if (!ok) {
                        if (isCancelled()) throw DownloadCancelledException()
                        // 与桌面端一致：转封装失败就降级重编码，保证最终仍是 MP4
                        update(id) { it.copy(stage = VideoStage.TRANSCODING, progress = 85, message = "正在重编码") }
                        if (!MediaTranscoder.transcode(
                                video, staged,
                                audioSource = separateAudio,
                                onProgress = { p -> mapProgress(id, 85, 95, p) },
                                isCancelled = isCancelled
                            )
                        ) throw IOException("转封装与重编码均失败")
                    }
                }

                // MP4 装不下的源（webm/VP9+Opus、Vorbis 等）：直接重编码（独立音轨一并带上）
                else -> {
                    update(id) { it.copy(stage = VideoStage.TRANSCODING, progress = 85, message = "") }
                    if (!MediaTranscoder.transcode(
                            video, staged,
                            audioSource = separateAudio,
                            onProgress = { p -> mapProgress(id, 85, 95, p) },
                            isCancelled = isCancelled
                        )
                    ) throw IOException("该视频源无法转换为 MP4")
                }
            }

            // 成品已在私有目录暂存，最后一步：发布到公共 Movies（相册可见），失败即私有回退
            update(id) { it.copy(stage = VideoStage.PUBLISHING, progress = 95, message = "") }
            val published = VideoOutputStore.publish(context, staged, staged.name)
            update(id) {
                it.copy(
                    stage = VideoStage.DONE,
                    progress = 100,
                    message = if (published.public) "" else "公共目录不可用，已存到应用私有副目录",
                    filename = File(published.path).name,
                    outputPath = published.path,
                    contentUri = published.contentUri
                )
            }
            persist()
        } catch (_: DownloadPausedException) {
            // ★ 暂停的关键：半成品与断点都**保留**在盘上/内存里，用户点「继续」即可接着下。
            // 这里绝不能像取消那样删文件——那会把已下的分片白白丢掉。
            // （断点由各下载函数在暂停发生前写入 resumes）
            update(id) { it.copy(stage = VideoStage.PAUSED, message = "已暂停") }
        } catch (_: DownloadCancelledException) {
            runCatching { staged.delete() }
            resumes.remove(id)
            update(id) { it.copy(stage = VideoStage.CANCELLED, message = "已取消") }
        } catch (e: Exception) {
            // 面板只展示一行原因，完整堆栈进 logcat，便于定位（自研管线没有 ffmpeg 的 stderr 可看）
            Log.w(TAG, "视频下载失败：" + request.url, e)
            runCatching { staged.delete() }
            // 失败同样**保留断点**：重试时从断点继续，不必从头再下一遍
            update(id) {
                it.copy(stage = VideoStage.FAILED, message = e.message ?: "下载失败")
            }
            persist()
        } finally {
            // 暂停时不能清 temp——它就是续传要接着写/接着读的那个文件
            if (!isPaused()) {
                temp?.let { runCatching { it.delete() } }
                audioTemp?.let { runCatching { it.delete() } }
                // 独立音轨转出的 AAC 中间文件（prepareSeparateAudio 的产物）
                runCatching { File(workDir, AUDIO_AAC_TEMP).delete() }
            }
            if (!isPaused()) cancelFlags.remove(id)
        }
    }

    /**
     * 把独立音轨文件整理成「MP4 装得下」的形式：
     *  - 编码装得进 MP4（AAC）→ 原样返回，无损；
     *  - 装不进（AC-3 / E-AC-3 等）→ 先单独转成 AAC；
     *  - 拿不到可用音轨（文件里没音轨、设备没有解码器）→ 返回 null，上层降级为无声视频。
     */
    private fun prepareSeparateAudio(
        audio: File?,
        workDir: File,
        id: String,
        isCancelled: () -> Boolean
    ): File? {
        if (audio == null) return null
        val mime = Mp4Remuxer.probe(audio).audioMime
        if (mime == null) {
            Log.w(TAG, "独立音轨文件里没有音轨，降级为仅视频")
            return null
        }
        if (Mp4Remuxer.isAudioMp4Compatible(mime)) return audio
        update(id) { it.copy(stage = VideoStage.TRANSCODING, progress = 80, message = "音轨转 AAC") }
        val aac = File(workDir, AUDIO_AAC_TEMP)
        // 音轨转不出来只降级为「仅视频」，不整单失败（MediaTranscoder 的既定语义）；
        // 但取消必须原样上抛——降级路径随后还会跑视频转码，那里的取消检查才是正主。
        val ok = try {
            MediaTranscoder.transcodeAudioToAac(audio, aac, isCancelled)
        } catch (e: DownloadCancelledException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "音轨转 AAC 出错，降级为仅视频：${e.message}")
            false
        }
        update(id) { it.copy(message = "") }
        if (!ok) Log.w(TAG, "音轨转 AAC 失败，降级为仅视频")
        return if (ok) aac else null
    }

    /** 一次 HLS 下载的产物：视频流，以及（可能存在的）独立音轨流。 */
    private data class HlsDownloads(val video: File, val audio: File?)

    /**
     * HLS：解析播放列表（master → 选码率最高 variant）→ 顺序下载分片（支持 AES-128 与 fMP4
     * 的 EXT-X-MAP）→ 合并为一个临时文件，交给转封装/转码。
     *
     * master 用 `#EXT-X-MEDIA:TYPE=AUDIO` 把音轨挂在**独立 playlist** 上时（Apple / CMAF
     * 的常见形态），那个 variant 自己的 playlist 里只有视频，**音轨必须单独下回来再合并**——
     * 只下一路就会产出无声的 MP4。桌面端这一步由 ffmpeg 的 hls demuxer 自动挑音轨完成，
     * 端上没有 ffmpeg，所以这条规则要显式实现。
     */
    private fun downloadHls(
        request: VideoRequest,
        workDir: File,
        id: String,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        resumeAt: ResumePoint?
    ): HlsDownloads {
        update(id) { it.copy(stage = VideoStage.PLAYLIST, progress = 2, message = "") }

        val text = HttpFetcher.getText(request.url, request)
        var audioUri: String? = null
        val videoPlaylistUri: String
        if (M3u8Parser.isMasterPlaylist(text)) {
            val variants = M3u8Parser.parseVariants(text, request.url)
            // 用户在主界面选了清晰度时优先用该变体；找不到（列表变化/刷新失败）回退最高码率
            val chosen = request.variantUri
                ?.let { uri -> variants.firstOrNull { it.uri == uri } }
                ?: M3u8Parser.pickBestVariant(variants)
                ?: throw IOException("播放列表没有可用码率")
            if (!chosen.audioGroupId.isNullOrEmpty()) {
                audioUri = M3u8Parser.pickAudioRendition(
                    M3u8Parser.parseRenditions(text, request.url), chosen.audioGroupId
                )?.uri
                if (audioUri == null) {
                    Log.w(TAG, "variant 声明了 AUDIO 组但找不到带 URI 的音轨 playlist")
                }
            }
            videoPlaylistUri = chosen.uri
        } else {
            videoPlaylistUri = request.url
        }

        // 有独立音轨时把下载区间切成两段（5..45 视频 / 45..70 音轨），
        // 否则下完视频进度会跳回去，看着像重来了一遍
        val videoTo = if (audioUri != null) 45.0 else 70.0
        // 断点只在**视频路**生效：音频路的分片体量小，从头再下代价可以忽略，
        // 而正确处理它的分片下标需要额外记账，收益不抵复杂度
        val video = downloadPlaylist(
            videoPlaylistUri, request, workDir, id, isCancelled, isPaused,
            5.0, videoTo, "hls-v", resumeAt?.nextSegment ?: 0
        )
        var audio: File? = null
        if (audioUri != null) {
            update(id) { it.copy(stage = VideoStage.DOWNLOADING, message = "下载音轨") }
            audio = downloadPlaylist(
                audioUri, request, workDir, id, isCancelled, isPaused, 45.0, 70.0, "hls-a", 0
            )
            update(id) { it.copy(message = "") }
        }
        update(id) { it.copy(progress = 78) }
        return HlsDownloads(video, audio)
    }

    /**
     * DASH：解析 MPD → 选视频 Representation（用户指定或最高码率）+ 最佳音轨 →
     * 分别下载 init + 分段并拼接成两个 fMP4/媒体文件，后续交给现有探测/转封装/重编码流程。
     */
    private fun downloadDash(
        request: VideoRequest,
        workDir: File,
        id: String,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean
    ): HlsDownloads {
        update(id) { it.copy(stage = VideoStage.PLAYLIST, progress = 2, message = "解析 DASH") }
        val text = HttpFetcher.getText(request.url, request)
        val manifest = DashParser.parse(text, request.url)
        val videoReps = manifest.reps.filter { it.contentType == "video" || it.mimeType.startsWith("video/") }
        val audioReps = manifest.reps.filter { it.contentType == "audio" || it.mimeType.startsWith("audio/") }
        val videoRep = request.dashVideoId?.let { vid -> videoReps.firstOrNull { it.id == vid } }
            ?: videoReps.maxByOrNull { it.bandwidth }
            ?: throw IOException("DASH 清单里没有可用视频流")
        val audioRep = audioReps.maxByOrNull { it.bandwidth }
        val videoTo = if (audioRep != null) 48.0 else 78.0
        val video = downloadDashTrack(
            videoRep, request, workDir, id, isCancelled, isPaused, 4.0, videoTo, "dash-v"
        )
        var audio: File? = null
        if (audioRep != null) {
            update(id) { it.copy(stage = VideoStage.DOWNLOADING, message = "下载 DASH 音轨") }
            audio = downloadDashTrack(
                audioRep, request, workDir, id, isCancelled, isPaused, 48.0, 78.0, "dash-a"
            )
            update(id) { it.copy(message = "") }
        }
        update(id) { it.copy(progress = 80) }
        return HlsDownloads(video, audio)
    }

    private fun downloadDashTrack(
        rep: DashRep,
        request: VideoRequest,
        workDir: File,
        id: String,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        fractionFrom: Double,
        fractionTo: Double,
        namePrefix: String
    ): File {
        val temp = File(workDir, "$namePrefix-$id.bin")
        runCatching { temp.delete() }
        val part = File(workDir, "$namePrefix-segment.part")
        val all = listOfNotNull(rep.initUrl) + rep.segmentUrls
        val total = all.size.coerceAtLeast(1)
        val span = fractionTo - fractionFrom
        try {
            all.forEachIndexed { index, url ->
                if (isCancelled()) throw DownloadCancelledException()
                if (isPaused()) throw DownloadPausedException()
                var lastError: Exception? = null
                var ok = false
                for (attempt in 1..SEGMENT_ATTEMPTS) {
                    if (isCancelled()) throw DownloadCancelledException()
                    try {
                        HttpFetcher.downloadTo(
                            url, part, request,
                            onProgress = { read, segTotal ->
                                val within = if (segTotal > 0) (read.toDouble() / segTotal).coerceIn(0.0, 1.0) else 0.0
                                val pct = fractionFrom + ((index + within) / total) * span
                                update(id) { it.copy(stage = VideoStage.DOWNLOADING, progress = pct.toInt()) }
                            },
                            isCancelled = isCancelled,
                            isPaused = isPaused
                        )
                        // 分段结构校验：MP4/fMP4 片段必须 box 链完整，拦住「传输丢字节」
                        if (Mp4Remuxer.looksLikeMp4(part) && !verifyIsoBoxes(part)) {
                            throw IOException("DASH 分段结构校验失败（疑似传输丢字节）")
                        }
                        appendFile(part, temp)
                        ok = true
                        break
                    } catch (e: DownloadCancelledException) {
                        throw e
                    } catch (e: DownloadPausedException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        Log.w(TAG, "DASH 分段 $index 第 $attempt/$SEGMENT_ATTEMPTS 次失败：${e.message}")
                        if (attempt < SEGMENT_ATTEMPTS) {
                            HttpFetcher.sleepBackoff(attempt, baseMs = 600L, capMs = 4_000L)
                        }
                    }
                }
                if (!ok) throw IOException("DASH 分段 $index 下载失败：${lastError?.message ?: "未知错误"}", lastError)
            }
        } finally {
            runCatching { part.delete() }
        }
        if (!temp.exists() || temp.length() <= 0L) throw IOException("DASH 轨道下载为空")
        return temp
    }

    /**
     * 下载一个 media playlist 的全部分片并合并成一个临时文件。
     *
     * [fractionFrom]..[fractionTo] 是这段下载在整体进度里占的区间——有独立音轨时本方法会被
     * 调用两次（视频一次、音轨一次），所以进度基数不能写死在函数里。
     * [namePrefix] 用于区分两路的临时文件名，避免互相覆盖。
     */
    private fun downloadPlaylist(
        playlistUri: String,
        request: VideoRequest,
        workDir: File,
        id: String,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        fractionFrom: Double,
        fractionTo: Double,
        namePrefix: String,
        startSegment: Int
    ): File {
        val text = HttpFetcher.getText(playlistUri, request)
        // 容错：个别站点把音轨 playlist 也写成 master（多语言再分变体），这里再选一次
        val media: M3u8Media = if (M3u8Parser.isMasterPlaylist(text)) {
            val best = M3u8Parser.pickBestVariant(M3u8Parser.parseVariants(text, playlistUri))
                ?: throw IOException("播放列表没有可用码率")
            M3u8Parser.parseMedia(HttpFetcher.getText(best.uri, request), best.uri)
        } else {
            M3u8Parser.parseMedia(text, playlistUri)
        }
        if (media.segments.isEmpty()) throw IOException("播放列表没有分片")

        // fMP4（有 EXT-X-MAP）用 .mp4 承接，TS 用 .ts；扩展名只影响临时文件，不影响最终产物
        val container = if (media.segments.any { it.initSegmentUri != null }) "mp4" else "ts"
        // ★ 文件名**不能带时间戳**：暂停/恢复是同一任务续传，必须接着写同一个文件，
        // 否则每次都新建 temp，之前已下载并追加进去的分片就全丢了（续传形同虚设）。
        // 名字里带上任务 id，保证不同任务的临时文件互不干扰。
        val temp = File(workDir, "$namePrefix-$id.$container")
        if (startSegment <= 0) runCatching { temp.delete() }

        val count = media.segments.size
        val fractionSpan = fractionTo - fractionFrom

        fun onSegmentProgress(index: Int, read: Long, total: Long) {
            val within = if (total > 0) (read.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
            val pct = fractionFrom + ((index + within) / count) * fractionSpan
            update(id) { it.copy(stage = VideoStage.DOWNLOADING, progress = pct.toInt()) }
        }

        // 分片先下到这里，再追加（或解密追加）到目标文件
        val part = File(workDir, "$namePrefix-segment.part")
        // 加密分片的解密结果先落到这里，校验通过后才追加到目标文件
        val plain = File(workDir, "$namePrefix-segment.plain")

        // fMP4 需要先写 init 段（EXT-X-MAP），否则后续分片无法被解析。
        // ★ 只在全新开始时写：续传（startSegment>0）时 temp 里已含 init 段与已下载分片，
        // 再追加一遍 init 会在文件中部插入重复的 moov box，后续解析/转封装失败或产出损坏 MP4。
        val initUri = media.segments.firstNotNullOfOrNull { it.initSegmentUri }
        if (initUri != null && startSegment <= 0) {
            if (isCancelled()) throw DownloadCancelledException()
            if (isPaused()) throw DownloadPausedException()
            fetchVerified(initUri, part, request, null, null, container, isCancelled)
            appendFile(part, temp)
        }

        val keyCache = HashMap<String, ByteArray>()
        media.segments.forEachIndexed { index, segment ->
            if (isCancelled()) throw DownloadCancelledException()
            if (isPaused()) throw DownloadPausedException()
            // ★ 续传：断点之前的分片已经完整落盘并追加进 temp，直接跳过不重下
            if (index < startSegment) return@forEachIndexed
            val key = segment.key
            val rangeStart = segment.byteRangeOffset.takeIf { segment.byteRangeLength != null }
            val rangeEnd = segment.byteRangeLength?.let { length ->
                (rangeStart ?: 0L) + length - 1L
            }

            var lastError: Exception? = null
            var done = false
            for (attempt in 1..SEGMENT_ATTEMPTS) {
                if (isCancelled()) throw DownloadCancelledException()
                try {
                    // 每个分片先落到独立的 part 文件（覆盖写），再追加到目标文件：
                    // 这样任何一次重试都不会把同一段数据追加两遍。
                    HttpFetcher.downloadTo(
                        segment.uri, part, request,
                        rangeStart = rangeStart, rangeEnd = rangeEnd,
                        onProgress = { read, total -> onSegmentProgress(index, read, total) },
                        isCancelled = isCancelled
                    )
                    val source = if (key == null) {
                        part
                    } else {
                        if (!key.method.equals("AES-128", ignoreCase = true)) {
                            throw IOException("暂不支持 ${key.method} 加密的 HLS")
                        }
                        val keyUri = key.uri ?: throw IOException("加密分片缺少密钥地址")
                        val keyBytes = keyCache.getOrPut(keyUri) {
                            HttpFetcher.getBytes(keyUri, request).also {
                                if (it.size != 16) throw IOException("HLS 密钥长度异常（${it.size} 字节）")
                            }
                        }
                        decryptTo(part, plain, keyBytes, segment)
                        plain
                    }
                    // 结构校验：传输链路可能出现「中途丢字节但长度看着还对」的坏数据，
                    // 必须在这里拦住，否则会一路带到解密/转封装阶段才以难懂的形态爆出来。
                    if (!verifySegment(source, container)) {
                        throw IOException("分片内容结构校验失败（疑似传输丢字节或截断）")
                    }
                    appendFile(source, temp)
                    done = true
                    // ★ 断点只记「视频路」：index+1 是下一片的下标。
                    // 必须在 appendFile **之后**写——只有真正追加进 temp 的分片才算数，
                    // 否则暂停后会从一个没写进去的位置续，temp 里就少了一段内容。
                    if (namePrefix == "hls-v") {
                        resumes[id] = ResumePoint(nextSegment = index + 1)
                    }
                    break
                } catch (e: DownloadCancelledException) {
                    throw e
                } catch (e: DownloadPausedException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "分片 $index 第 $attempt/$SEGMENT_ATTEMPTS 次失败：${e.message}")
                    if (attempt < SEGMENT_ATTEMPTS) {
                        // 分片级退避比 http 级更长：链路截断是成片的，要多给几个呼吸
                        HttpFetcher.sleepBackoff(attempt, baseMs = 600L, capMs = 4_000L)
                    }
                }
            }
            if (!done) {
                throw IOException("分片 $index 下载/校验失败：${lastError?.message ?: "未知错误"}", lastError)
            }
        }
        // 视频/音轨两路各用各的 part/plain（见 namePrefix），收尾统一清掉不留垃圾
        runCatching { part.delete() }
        runCatching { plain.delete() }
        return temp
    }

    /** 下载 + 结构校验，失败即整段重下（用于 fMP4 的 init 段）。 */
    private fun fetchVerified(
        url: String,
        dest: File,
        request: VideoRequest,
        rangeStart: Long?,
        rangeEnd: Long?,
        container: String,
        isCancelled: () -> Boolean
    ) {
        var lastError: Exception? = null
        for (attempt in 1..SEGMENT_ATTEMPTS) {
            if (isCancelled()) throw DownloadCancelledException()
            try {
                HttpFetcher.downloadTo(url, dest, request, rangeStart, rangeEnd, isCancelled = isCancelled)
                if (!verifySegment(dest, container)) {
                    throw IOException("init 段结构校验失败（疑似传输丢字节或截断）")
                }
                return
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "init 段第 $attempt/$SEGMENT_ATTEMPTS 次失败：${e.message}")
                if (attempt < SEGMENT_ATTEMPTS) {
                    HttpFetcher.sleepBackoff(attempt, baseMs = 600L, capMs = 4_000L)
                }
            }
        }
        throw IOException("init 段下载/校验失败：${lastError?.message ?: "未知错误"}", lastError)
    }

    /**
     * 分片结构校验（只依赖容器自身的结构性约束，不依赖任何校验和）：
     *  - `ts`：MPEG-TS 每个包 188 字节且以同步字节 `0x47` 开头——丢 1 个字节就会立刻破坏对齐，
     *    所以这个检查对「中途丢字节」极其灵敏（误判概率可忽略）。
     *  - `mp4`：ISO-BMFF 的 box 链可以严丝合缝走到文件末尾（`styp`/`moof`/`mdat`…）。
     */
    private fun verifySegment(file: File, container: String): Boolean =
        if (container == "ts") verifyTs(file) else verifyIsoBoxes(file)

    /** TS：长度是 188 的倍数，且每个包首字节都是 0x47。 */
    private fun verifyTs(file: File): Boolean {
        val length = file.length()
        if (length <= 0L || length % TS_PACKET_SIZE != 0L) return false
        FileInputStream(file).use { input ->
            val packet = ByteArray(TS_PACKET_SIZE.toInt())
            while (true) {
                var filled = 0
                while (filled < packet.size) {
                    val n = input.read(packet, filled, packet.size - filled)
                    if (n < 0) return filled == 0
                    filled += n
                }
                if (packet[0] != TS_SYNC_BYTE) return false
            }
        }
    }

    /** ISO-BMFF：按 box 长度逐级跳过，必须刚好停在文件末尾。 */
    private fun verifyIsoBoxes(file: File): Boolean {
        val length = file.length()
        if (length < 8L) return false
        java.io.RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(8)
            var pos = 0L
            var boxes = 0
            while (pos + 8L <= length) {
                raf.seek(pos)
                raf.readFully(header)
                val size = ((header[0].toLong() and 0xFF) shl 24) or
                    ((header[1].toLong() and 0xFF) shl 16) or
                    ((header[2].toLong() and 0xFF) shl 8) or
                    (header[3].toLong() and 0xFF)
                when {
                    size == 0L -> { pos = length; boxes++ }        // size=0：延伸到文件末尾
                    size == 1L -> return false                      // 64 位 largesize：不支持校验
                    size < 8L || pos + size > length -> return false
                    else -> { pos += size; boxes++ }
                }
            }
            return boxes > 0 && pos == length
        }
    }

    /** 把已下载好的分片原样追加到目标文件（明文分片路径）。 */
    private fun appendFile(from: File, target: File) {
        FileInputStream(from).use { input ->
            FileOutputStream(target, true).use { output -> input.copyTo(output) }
        }
    }

    /**
     * 直链（mp4 / webm / 其它）：整段下载到临时文件，后续由探测定去向。
     *
     * 断点续传：文件先落在**固定名**的 part 文件里（名字带任务 id），
     * 暂停/失败时把它留在盘上并把「已落盘字节数」记进断点；恢复时从该字节发
     * `Range: bytes=<n>-` 接着下，已下的字节不重下。
     *
     * 为什么不用「短包就补尾」那套（HttpFetcher 明确禁止）：链路可能**中途丢字节**，
     * 此时已收部分不是合法前缀，补尾只会把长度凑齐而内容依旧错位。
     * 续传只在**分片完整落盘**这个安全的边界上做——分片短了整个重下（原有的
     * SEGMENT_ATTEMPTS 逻辑），已完整的分片才计入断点。
     */
    private fun downloadDirect(
        request: VideoRequest,
        workDir: File,
        id: String,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        resumeAt: ResumePoint?
    ): File {
        update(id) { it.copy(stage = VideoStage.DOWNLOADING, progress = 3, message = "") }
        // 固定文件名：续传要接着写同一个文件（见上方说明）
        val temp = File(workDir, "direct-$id.part")
        val already = resumeAt?.downloadedBytes ?: 0L
        // 断点指向的字节数必须真实落在盘上，否则从头重下（避免拼接出损坏文件）
        val canResume = already > 0L && temp.exists() && temp.length() == already
        if (!canResume && temp.exists()) runCatching { temp.delete() }

        val onProgress = HttpFetcher.ProgressListener { read, total ->
            val done = (if (canResume) already else 0L) + read
            val pct = if (total > 0) (3 + done.toDouble() / total * 77).toInt() else 40
            update(id) { it.copy(stage = VideoStage.DOWNLOADING, progress = pct) }
        }
        HttpFetcher.downloadTo(
            request.url, temp, request,
            rangeStart = if (canResume) already else null,
            append = canResume,
            onProgress = onProgress,
            isCancelled = isCancelled,
            isPaused = isPaused,
            // 每落一段就更新断点，暂停/失败时才知道从哪续
            onCheckpoint = { written -> resumes[id] = ResumePoint(downloadedBytes = written) }
        )
        // MP4 的 box 链恰好覆盖整个文件，所以「中途丢字节」一定会破坏 box 边界、被校验抓到。
        // 抓到就整段重下；但**不因此判失败**——个别真实文件尾部带附加数据会被误报，
        // 最终仍以 probe / 转封装的判定为准（宁可多用一次流量，也不要误杀正常文件）。
        var check = 1
        while (Mp4Remuxer.looksLikeMp4(temp) && !verifyIsoBoxes(temp) && check <= SEGMENT_ATTEMPTS) {
            if (isCancelled()) throw DownloadCancelledException()
            if (isPaused()) throw DownloadPausedException()
            Log.w(TAG, "直链 MP4 结构校验未通过，第 $check/$SEGMENT_ATTEMPTS 次整段重下")
            // 整段重下 → 断点作废
            resumes.remove(id)
            try {
                HttpFetcher.downloadTo(
                    request.url, temp, request,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                    isPaused = isPaused,
                    onCheckpoint = { written -> resumes[id] = ResumePoint(downloadedBytes = written) }
                )
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: DownloadPausedException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "直链重下失败：${e.message}")
            }
            check++
        }
        if (Mp4Remuxer.looksLikeMp4(temp) && !verifyIsoBoxes(temp)) {
            Log.w(TAG, "直链 MP4 结构校验始终未通过，交给后续探测/转封装判定")
        }
        // 整个文件下完 → 断点作废（下次从头就是从头，没有"再续"的余地）
        resumes.remove(id)
        update(id) { it.copy(progress = 80) }
        return temp
    }

    /**
     * AES-128-CBC 解密一个分片到 [out]（覆盖写）。HLS 规范逐片加密，IV 缺省取媒体序号。
     *
     * 这里刻意**不用 `CipherInputStream`**：它把「读到流尾声」与「`doFinal()` 校验 PKCS7 填充」
     * 绑在一起，一旦填充不对就只在 `getMoreData()` 里抛一个信息量极低的
     * `IOException: BadPaddingException`，既拿不到已解出的字节数，也没法区分
     * 「密钥/IV 不对」「密文被截断」「填充不合法」。改成显式的 `update`/`doFinal` 流式写法后，
     * 我们能在出错前就把真正的原因（分片长度不是 16 的倍数、密钥长度、IV 等）报出来。
     *
     * 每个分片**各自独立**带 PKCS7 填充，所以必须逐片 `doFinal`，不能把多段拼起来一起解。
     */
    private fun decryptTo(encrypted: File, out: File, key: ByteArray, segment: M3u8Segment) {
        if (key.size != 16) throw IOException("HLS 密钥长度异常（${key.size} 字节）")
        val size = encrypted.length()
        if (size == 0L) throw IOException("加密分片为空")
        if (size % 16L != 0L) {
            throw IOException("加密分片长度不是 16 的整数倍（$size 字节），疑似下载不完整")
        }
        val iv = M3u8Parser.parseIv(segment.key?.ivHex) ?: M3u8Parser.ivFromSequence(segment.sequence)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        try {
            FileInputStream(encrypted).use { input ->
                FileOutputStream(out, false).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        val m = cipher.update(buf, 0, n)
                        if (m != null && m.isNotEmpty()) output.write(m)
                    }
                    val tail = cipher.doFinal()
                    if (tail != null && tail.isNotEmpty()) output.write(tail)
                    output.flush()
                }
            }
        } catch (e: javax.crypto.BadPaddingException) {
            throw IOException(
                "分片解密失败：PKCS7 填充不合法（分片 $size 字节，密钥 ${key.size} 字节，" +
                    "IV=${iv.joinToString("") { "%02x".format(it) }}，序号 ${segment.sequence}）",
                e
            )
        }
    }

    // ---------------- 任务快照 / 持久化 ----------------

    private fun update(id: String, transform: (VideoTask) -> VideoTask) {
        tasks.computeIfPresent(id) { _, old -> transform(old) }
    }

    /** 把子阶段的 0..100 映射到整体进度的 [from, to] 区间。 */
    private fun mapProgress(id: String, from: Int, to: Int, value: Int) {
        val pct = from + ((to - from) * value.coerceIn(0, 100)) / 100
        update(id) { it.copy(progress = pct.coerceIn(0, 100)) }
    }

    private fun persist() {
        val p = prefs ?: return
        // 恢复未完成：跳过写入（见 init 注释——此时 tasks 不含历史条目，写进去会把
        // KEY_ITEMS 里的历史清单冲掉；恢复结束后的下一次 persist 会带上全量）
        if (!restoreFinished.get()) return
        val list = snapshot().filter { it.stage == VideoStage.DONE || it.stage == VideoStage.FAILED }
            .take(MAX_PERSISTED)
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("name", t.filename)
                    put("url", t.url)
                    put("path", t.outputPath ?: "")
                    put("uri", t.contentUri ?: "")
                    put("time", t.createdAt)
                    put("done", t.stage == VideoStage.DONE)
                }
            )
        }
        p.edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    /**
     * 恢复上次已完成/失败的任务（进行中的任务不跨进程恢复，与桌面端面板行为一致）。
     *
     * 存活校验分两类：公共条目做**一次**批量 media query（用户可能在相册里删了），
     * 私有条目直接看文件。
     *
     * 由 [init] 异步调用（含磁盘读与 binder 查询，不能阻塞主线程）；与 [persist]
     * 的 prefs 竞争由 restoreFinished 闩挡住——恢复完成前的 persist 一律跳过，
     * 彼时 tasks 里只可能有新入队的任务，恢复合并后随下一次 persist 一并写入。
     */
    private fun restore() {
        val context = appContext ?: return
        val p = prefs ?: return

        /** 反序列化的中间结构：先全部解析出来，才能对公共条目做批量校验。 */
        data class Restored(
            val id: String,
            val name: String,
            val url: String,
            val path: String?,
            val uri: String?,
            val createdAt: Long,
            val done: Boolean
        )

        runCatching {
            val raw = p.getString(KEY_ITEMS, null) ?: return
            val arr = JSONArray(raw)
            val items = ArrayList<Restored>(arr.length())
            val publicUris = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                // 注意：不能写成 optString("id").ifEmpty { continue }——ifEmpty 是内联函数，
                // 在内联 lambda 里用 continue 属实验特性（Kotlin 会直接报错）
                val id = o.optString("id")
                if (id.isEmpty()) continue
                val uri = o.optString("uri").ifEmpty { null }
                if (uri != null) publicUris += uri
                items += Restored(
                    id = id,
                    name = o.optString("name", "video.mp4"),
                    url = o.optString("url"),
                    path = o.optString("path").ifEmpty { null },
                    uri = uri,
                    createdAt = o.optLong("time", System.currentTimeMillis()),
                    done = o.optBoolean("done", true)
                )
            }
            val alive = VideoOutputStore.aliveEntryIds(context, publicUris)
            items.forEach { r ->
                if (r.done) {
                    val exists = if (r.uri != null) {
                        // alive == null：校验不可用，保守保留，别凭空吞掉历史记录
                        alive == null || alive.contains(r.uri.substringAfterLast('/').toLongOrNull())
                    } else {
                        r.path != null && File(r.path).exists()
                    }
                    // 文件已被用户删除的记录不再展示
                    if (!exists) return@forEach
                }
                tasks[r.id] = VideoTask(
                    id = r.id,
                    filename = r.name,
                    url = r.url,
                    stage = if (r.done) VideoStage.DONE else VideoStage.FAILED,
                    progress = if (r.done) 100 else 0,
                    // 进程被杀时未完成的任务会被 restore 成 FAILED，但**断点与原始请求
                    // 都在内存里、已随进程消失**，无法真正续传。明确告知用户「需重新下载」，
                    // 免得点「重试」后什么都没发生（retry 会因缺 request 直接返回）。
                    message = if (r.done) "" else "应用已重启，需重新下载",
                    outputPath = r.path,
                    contentUri = r.uri,
                    createdAt = r.createdAt
                )
            }
        }
    }

    // ---------------- 文件工具（对齐桌面端 safeBaseName / uniquePath）----------------

    /** 文件名安全化：去掉文件系统不允许的字符并截断，与桌面端 video-ffmpeg.js 行为一致。 */
    fun safeBaseName(title: String?, fallback: String): String {
        val base = (title ?: "").replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().take(80)
        return base.ifEmpty { fallback }
    }

    /** 同名文件自动加 (1)(2)… 后缀，避免覆盖（对应桌面端 uniquePath）。 */
    fun uniqueFile(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($i)$ext")
            i++
        }
        return candidate
    }

    /** 临时文件搬到最终位置（同分区优先 rename，失败退化为复制）。 */
    private fun moveTo(from: File, to: File) {
        if (from.renameTo(to)) return
        FileInputStream(from).use { input ->
            FileOutputStream(to).use { output -> input.copyTo(output) }
        }
        runCatching { from.delete() }
    }
}
