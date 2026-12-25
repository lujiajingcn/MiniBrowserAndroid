package com.minibrowser.download

/**
 * 视频下载的数据模型（对应 Electron 版 video-download.js 里 descender / 面板条目的字段）。
 *
 * 设计原则与桌面端一致：**不论源是 HLS 还是直链 mp4/webm，最终产物统一为 .mp4**。
 * 因此这里的模型只描述「一次下载请求」与「任务在管线中的阶段」，不描述产物格式——
 * 产物格式恒为 MP4。
 */

/**
 * 用户取消下载时抛出：在管线各阶段（下载/转封装/转码）的循环里检查取消标志，
 * 一路冒泡到 [VideoDownloadManager] 记为「已取消」，而不是「失败」。
 */
class DownloadCancelledException : java.io.IOException("已取消")

/**
 * 用户暂停下载时抛出：与取消的区别是**保留已下载的字节**，恢复后从断点继续。
 *
 * 管线各阶段的循环里检查暂停标志，一旦命中就抛这个，已下的分片留在盘上不清。
 */
class DownloadPausedException : java.io.IOException("已暂停")

/** 视频源类型（与 Electron 版 video-detect.js 的 classifyVideoUrl 同一套判定）。 */
enum class SourceKind {
    /** HLS 流（.m3u8）。桌面端交给 ffmpeg 转封装，端上用自研管线下载分段后转封装。 */
    HLS,

    /** DASH 流（.mpd）：下载视频/音频 Representation 分段后合并转封装为 MP4。 */
    DASH,

    /** 直链 MP4 / M4V。 */
    MP4,

    /** 其它（webm / blob 之外的未知直链）。 */
    OTHER;

    companion object {
        fun classify(url: String?): SourceKind {
            if (url.isNullOrEmpty()) return OTHER
            if (url.contains("m3u8", ignoreCase = true)) return HLS
            if (url.contains("mpd", ignoreCase = true) && Regex("\\.mpd(\\?|#|\$)", RegexOption.IGNORE_CASE).containsMatchIn(url)) return DASH
            if (Regex("\\.(mp4|m4v)(\\?|#|\$)", RegexOption.IGNORE_CASE).containsMatchIn(url)) return MP4
            return OTHER
        }
    }
}

/**
 * 一次视频下载请求。
 *
 * @param url      视频源地址（HLS 的 .m3u8 或直链）
 * @param kind     源类型（决定走哪条管线）
 * @param title    页面标题，用于生成文件名（安全化后截断）
 * @param referer  页面地址。桌面端会把它归一到 origin 作为 Referer/Origin 发送（防盗链关键）
 * @param userAgent 页面 UA，缺省时用 WebView 的移动 UA
 */
data class VideoRequest(
    val url: String,
    val kind: SourceKind,
    val title: String,
    val referer: String?,
    val userAgent: String?,
    /** HLS 主播放列表里用户选中的变体地址；null 表示自动（最高码率）。 */
    val variantUri: String? = null,
    /** DASH 用户选中的视频 Representation ID；null 表示自动（最高码率）。 */
    val dashVideoId: String? = null
)

/** 管线阶段（对应桌面端从 ffmpeg 启动到 close 的各个可观察状态）。 */
enum class VideoStage {
    /** 已入队，等待执行 */
    QUEUED,

    /** 解析 HLS 播放列表（master → variant） */
    PLAYLIST,

    /** 拉取数据（HLS 分段 / 直链整体） */
    DOWNLOADING,

    /** 转封装为 MP4（无损，对应 ffmpeg -c copy） */
    REMUXING,

    /** 重编码为 MP4（兜底，对应 ffmpeg libx264 + aac） */
    TRANSCODING,

    /** 写入公共 Movies 目录（相册可见）；失败则回退应用私有目录 */
    PUBLISHING,

    DONE,
    FAILED,
    CANCELLED,

    /** 已暂停：已下载的数据保留，点「继续」从断点续传 */
    PAUSED
}

/**
 * 任务快照（不可变，供 UI 轮询；更新时整体替换，避免 UI 线程读到中间态）。
 *
 * @param progress 0..100 的整体进度：下载占 0..80、转封装/转码占 80..95、写入相册占 95..100，
 *   与桌面端「下载阶段按 ffmpeg stderr 推算百分比」的体验对齐。
 * @param message  阶段明细（失败时为错误原因）
 * @param outputPath 绝对路径（公共目录或私有回退目录），用于展示与 FileProvider 打开
 * @param contentUri 公共 Movies 条目的 content URI；为 null 表示产物在应用私有目录
 *   （API 28 及以下直写公共目录时也为 null，那条路径靠媒体扫描入库）
 */
data class VideoTask(
    val id: String,
    val filename: String,
    val url: String,
    val stage: VideoStage,
    val progress: Int,
    val message: String,
    val outputPath: String?,
    val contentUri: String?,
    val createdAt: Long
) {
    /** 是否仍在进行（面板据此决定展示「暂停/取消」还是「打开」）。 */
    val running: Boolean
        get() = stage == VideoStage.QUEUED || stage == VideoStage.PLAYLIST ||
            stage == VideoStage.DOWNLOADING || stage == VideoStage.REMUXING ||
            stage == VideoStage.TRANSCODING || stage == VideoStage.PUBLISHING

    /**
     * 是否处于「已停下、但可以接着来」的状态（面板据此把「取消」换成「继续」/「重试」）。
     *
     * - [VideoStage.PAUSED]：用户主动暂停，已下的数据都在，继续即可；
     * - [VideoStage.FAILED]：失败，已下的分片同样保留，重试会从断点继续而非从头再来。
     */
    val resumable: Boolean
        get() = stage == VideoStage.PAUSED || stage == VideoStage.FAILED
}
