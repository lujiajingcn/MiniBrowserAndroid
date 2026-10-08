package com.minibrowser.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * 无损转封装：把任意「MP4 容器能装得下」的源写成标准 MP4，只搬运压缩样本、不重新编码。
 *
 * 对应 Electron 端的 `ffmpeg -c copy -bsf:a aac_adtstoasc -strict -2 -movflags +faststart`：
 *  - HLS 的 TS 分片合并后 → 转封装为 MP4（秒级完成、无损）；
 *  - 直链 mp4 → 校验后可直接使用；
 *  - 源编码 MP4 装不下（webm 的 VP9/Opus、MP3 音轨等）→ **返回 false**，由上层降级到
 *    [MediaTranscoder] 重编码。这与桌面端「首次 -c copy 失败 → 重编码再试一次」的行为一致，
 *    区别是端上能提前判定，不做无谓的一次失败尝试。
 */
object Mp4Remuxer {

    /** MPEG4Writer（MediaMuxer 的 MP4 实现）支持的视频编码。 */
    private val MP4_VIDEO_MIMES = setOf(
        "video/avc",          // H.264
        "video/hevc",         // H.265
        "video/mp4v-es",      // MPEG-4 Part 2
        "video/3gpp"          // H.263
    )

    /** MPEG4Writer 支持的音频编码。 */
    private val MP4_AUDIO_MIMES = setOf(
        "audio/mp4a-latm",    // AAC
        "audio/amr-nb",
        "audio/amr-wb"
    )

    /** 源的探测结果（是否需要转码、能否直接当 MP4 使用）。 */
    data class Probe(
        val hasVideo: Boolean,
        val videoMime: String?,
        val audioMime: String?,
        val durationUs: Long,
        val mp4Compatible: Boolean
    )

    /** 探测源文件的轨道与编码，供上层决定「直接用 / 转封装 / 转码」。 */
    fun probe(file: File): Probe {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoMime: String? = null
            var audioMime: String? = null
            var duration = 0L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoMime == null) {
                    videoMime = mime
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        duration = fmt.getLong(MediaFormat.KEY_DURATION)
                    }
                } else if (mime.startsWith("audio/") && audioMime == null) {
                    audioMime = mime
                }
            }
            val compatible = videoMime != null && videoMime in MP4_VIDEO_MIMES &&
                (audioMime == null || audioMime in MP4_AUDIO_MIMES)
            return Probe(videoMime != null, videoMime, audioMime, duration, compatible)
        } catch (_: Exception) {
            return Probe(false, null, null, 0L, false)
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * 源是否已经是「可直接使用的 MP4」：容器是 ISO-BMFF、有视频轨道、编码都能装进 MP4。
     * 满足时无需任何重写，直接落盘即可（直链 mp4 的最快路径）。
     */
    fun isAlreadyMp4(file: File): Boolean =
        looksLikeMp4(file) && probe(file).let { it.hasVideo && it.mp4Compatible }

    /** 视频编码能否无损装进 MP4（不能则只能重编码）。 */
    fun isVideoMp4Compatible(mime: String?): Boolean = mime != null && mime in MP4_VIDEO_MIMES

    /** 音频编码能否无损装进 MP4；`null`（这段里根本没有音轨）按「无需处理」对待。 */
    fun isAudioMp4Compatible(mime: String?): Boolean = mime == null || mime in MP4_AUDIO_MIMES

    /**
     * 把「视频文件 + 独立音轨文件」合并成一个 MP4。
     *
     * HLS 的 `#EXT-X-MEDIA:TYPE=AUDIO` 会把音轨挂在独立 playlist 上（Apple / CMAF 常见形态），
     * 此时视频与音频是两份互不相关的流，必须先各自下回来再按时间轴合到一起。
     *
     * 与 [remux] 的唯一实质差别是**时间基线**：两路的 PTS 起点互不相干，必须减同一个值才能保住
     * 相对偏移，所以这里取两路首帧时间戳的较小者。如果各减各的，音画就会错位——那正是
     * 「有声音但对不上口型」的典型成因。
     *
     * @return 成功（产物同时含视频轨与音频轨）返回 true
     */
    fun remuxPair(
        videoFile: File,
        audioFile: File,
        output: File,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val videoEx = MediaExtractor()
        val audioEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        // 同 remux：try / catch 都必然赋值，不需要初值
        var copied: Boolean
        try {
            videoEx.setDataSource(videoFile.absolutePath)
            val (vIndex, vFormat) = firstTrack(videoEx, "video/")
                ?: return false
            if (!isVideoMp4Compatible(vFormat.getString(MediaFormat.KEY_MIME))) return false

            audioEx.setDataSource(audioFile.absolutePath)
            val (aIndex, aFormat) = firstTrack(audioEx, "audio/")
                ?: return false
            if (!isAudioMp4Compatible(aFormat.getString(MediaFormat.KEY_MIME))) return false

            val durationUs = if (vFormat.containsKey(MediaFormat.KEY_DURATION)) {
                vFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            // 公共基线：两路首帧时间戳取较小者（见上文注释，减不同的值会让音画错位）
            val baseline = minOf(
                peekFirstTimestamp(videoEx, vIndex),
                peekFirstTimestamp(audioEx, aIndex)
            )

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            rotationOf(videoFile)?.let { if (it != 0) muxer.setOrientationHint(it) }
            val vTrack = muxer.addTrack(vFormat)
            val aTrack = muxer.addTrack(aFormat)
            muxer.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(
                maxOf(MIN_BUFFER, maxInputSize(vFormat), maxInputSize(aFormat))
            )
            val info = MediaCodec.BufferInfo()
            copied = copyTrack(
                videoEx, muxer, vTrack, buffer, info, baseline, durationUs, 0, 80, onProgress, isCancelled
            )
            if (copied) {
                copied = copyTrack(
                    audioEx, muxer, aTrack, buffer, info, baseline, durationUs, 80, 100, onProgress, isCancelled
                )
            }
        } catch (_: Exception) {
            copied = false
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoEx.release() }
            runCatching { audioEx.release() }
        }

        // 两轨都要在才算成功：只校验视频的话，「音轨为空」会静默产出无声 MP4
        val result = if (output.length() > 0L) probe(output) else Probe(false, null, null, 0L, false)
        val valid = copied && result.hasVideo && result.audioMime != null
        if (valid) {
            onProgress(100)
        } else {
            runCatching { output.delete() }
        }
        return valid
    }

    /**
     * 转封装。成功返回 true；源不适配（编码装不进 MP4 / 无视频轨道）或用户取消返回 false。
     * 任何失败路径都不留下半成品。
     */
    fun remux(
        input: File,
        output: File,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        // 无初值：try / catch 两条路径都必然赋值，由编译器做「明确赋值」检查
        var copied: Boolean
        // 源里是否有音轨：在 try 内确定，出了 try 还要拿它做产物校验（见方法末尾）
        var audioExpected = false
        try {
            extractor.setDataSource(input.absolutePath)

            var vIndex = -1
            var aIndex = -1
            var vFormat: MediaFormat? = null
            var aFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") && vIndex < 0 -> { vIndex = i; vFormat = fmt }
                    mime.startsWith("audio/") && aIndex < 0 -> { aIndex = i; aFormat = fmt }
                }
            }
            val video = vFormat ?: return false
            val videoMime = video.getString(MediaFormat.KEY_MIME) ?: return false
            if (videoMime !in MP4_VIDEO_MIMES) return false
            if (aFormat != null) {
                val audioMime = aFormat.getString(MediaFormat.KEY_MIME) ?: ""
                if (audioMime !in MP4_AUDIO_MIMES) return false
                audioExpected = true
            }

            val durationUs = if (video.containsKey(MediaFormat.KEY_DURATION)) {
                video.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            // 时间基线：TS 流首个 PTS 可能不是 0，两轨统一减同一基线，保证非负且 A/V 同步。
            // 取两轨首帧的较小者：copyTrack 里对负值会 coerceAtLeast(0)，减多了就等于把先到的
            // 那一轨整体前移，表现为音画错位。
            val baseline = if (aIndex >= 0) {
                minOf(peekFirstTimestamp(extractor, vIndex), peekFirstTimestamp(extractor, aIndex))
            } else {
                peekFirstTimestamp(extractor, vIndex)
            }

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            rotationOf(input)?.let { if (it != 0) muxer.setOrientationHint(it) }
            val vTrack = muxer.addTrack(video)
            val aTrack = aFormat?.let { muxer.addTrack(it) } ?: -1
            muxer.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(
                maxOf(MIN_BUFFER, maxInputSize(video), aFormat?.let { maxInputSize(it) } ?: 0)
            )
            val info = MediaCodec.BufferInfo()

            // 先视频后音频：MediaMuxer 允许分轨顺序写入，只要求每轨时间戳单调递增
            extractor.selectTrack(vIndex)
            copied = copyTrack(extractor, muxer, vTrack, buffer, info, baseline, durationUs, 0, 90, onProgress, isCancelled)
            if (copied && aTrack >= 0 && aFormat != null) {
                extractor.selectTrack(aIndex)
                copied = copyTrack(extractor, muxer, aTrack, buffer, info, baseline, durationUs, 90, 100, onProgress, isCancelled)
            }
        } catch (_: Exception) {
            copied = false
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }

        // 以「产物能否被解析出视频轨道」作为最终判据：stop() 异常等情况下不会误报成功。
        // 另有硬性附加条件：源里有音轨时产物也必须有音轨——否则就是「静默产出无声 MP4」，
        // 必须让它失败，好让上层降级到重编码，而不是把没声音的文件交给用户。
        val result = if (output.length() > 0L) probe(output) else Probe(false, null, null, 0L, false)
        val valid = copied && result.hasVideo && (!audioExpected || result.audioMime != null)
        if (valid) {
            onProgress(100)
        } else {
            runCatching { output.delete() }
        }
        return valid
    }

    /** 找第一条指定前缀（`video/`、`audio/`）的轨道，返回「轨道下标 to 格式」。 */
    private fun firstTrack(extractor: MediaExtractor, prefix: String): Pair<Int, MediaFormat>? {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i to fmt
        }
        return null
    }

    /** 顺序搬运一轨的所有样本。取消或异常一律返回 false。 */
    private fun copyTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        trackIndex: Int,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        baselineUs: Long,
        durationUs: Long,
        progressFrom: Int,
        progressTo: Int,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        try {
            while (true) {
                if (isCancelled()) return false
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val time = extractor.sampleTime
                if (time < 0) {
                    extractor.advance()
                    continue
                }
                buffer.position(0)
                buffer.limit(size)
                info.offset = 0
                info.size = size
                info.presentationTimeUs = (time - baselineUs).coerceAtLeast(0L)
                // MediaExtractor.SAMPLE_FLAG_SYNC(1) 与 MediaCodec.BUFFER_FLAG_KEY_FRAME(1) 数值一致
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(trackIndex, buffer, info)
                extractor.advance()

                if (durationUs > 0) {
                    val ratio = (time.toDouble() / durationUs).coerceIn(0.0, 1.0)
                    val pct = progressFrom + ((progressTo - progressFrom) * ratio).toInt()
                    onProgress(pct.coerceIn(progressFrom, progressTo))
                }
            }
        } catch (_: Exception) {
            return false
        }
        return true
    }

    /** 读一次样本拿到首个时间戳后复位（不消费数据）。 */
    private fun peekFirstTimestamp(extractor: MediaExtractor, trackIndex: Int): Long {
        val peekBuf = ByteBuffer.allocateDirect(PEEK_BUFFER)
        return try {
            extractor.selectTrack(trackIndex)
            val size = extractor.readSampleData(peekBuf, 0)
            val ts = if (size < 0) 0L else extractor.sampleTime
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            if (ts > 0) ts else 0L
        } catch (_: Exception) {
            0L
        }
    }

    /** 视频旋转角度（部分源带旋转标记，转封装必须带上，否则播放方向错误）。 */
    private fun rotationOf(file: File): Int? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun maxInputSize(format: MediaFormat): Int =
        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
        } else 0

    /** 文件头是否为 ISO-BMFF（偏移 4 起是 `ftyp`）。 */
    internal fun looksLikeMp4(file: File): Boolean {
        return try {
            val head = ByteArray(12)
            java.io.FileInputStream(file).use { it.read(head) }
            String(head, 4, 4, Charsets.US_ASCII) == "ftyp"
        } catch (_: Exception) {
            false
        }
    }

    private const val MIN_BUFFER = 1024 * 1024
    private const val PEEK_BUFFER = 64 * 1024
}
