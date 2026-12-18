package com.minibrowser.download

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * 重编码兜底：把 MP4 容器装不下的源（webm 的 VP9/Opus、Vorbis、MP3 音轨等）重编码为
 * H.264 + AAC 的标准 MP4。
 *
 * 对应 Electron 端的第二条 ffmpeg 命令（`-c:v libx264 -preset veryfast -c:a aac -b:a 192k
 * -sn -dn`）：那次重试的唯一目标就是「必定产出 MP4」。端上用 MediaCodec 实现同一件事：
 *  - 视频：解码到 Surface（`MediaCodec.createInputSurface`）再编码为 H.264，不做 YUV 搬运，
 *    兼容性最好、也不额外吃 CPU；
 *  - 音频：先单独转成 AAC（临时 m4a），再在视频编码结束时并入同一个 MP4。
 *    这样避免了两路编码在同一个循环里互相等待缓冲区的复杂度；
 *  - 音频转不出来（设备无对应解码器）时降级为「仅视频」的 MP4，而不是整单失败。
 */
object MediaTranscoder {

    private const val AAC_MIME = "audio/mp4a-latm"
    private const val AVC_MIME = "video/avc"
    private const val AAC_BITRATE = 128_000
    private const val TIMEOUT_US = 10_000L

    /**
     * dequeueOutputBuffer 错误返回值的门槛：ERROR_INVALID_STATE(-4) / ERROR_UNSUPPORTED(-5) /
     * ERROR_INSUFFICIENT_RESOURCE(-6)。这三个常量 SDK 并未公开，但数值由 MediaCodec
     * 协议固定；正常的负返回值只有 INFO_TRY_AGAIN_LATER(-1) / INFO_OUTPUT_FORMAT_CHANGED(-2) /
     * INFO_OUTPUT_BUFFERS_CHANGED(-3)，所以返回值 ≤ -4 必然是终态错误。
     */
    private const val DEQUEUE_ERROR = -4

    /** 视频重编码目标码率的兜底值（源未声明码率时按分辨率估算）。 */
    private const val MIN_VIDEO_BITRATE = 1_500_000
    private const val MAX_VIDEO_BITRATE = 12_000_000

    /**
     * 重编码 [input] 为 MP4（写出 [output]）。
     *
     * @param audioSource 音轨的来源文件。为 null 时从 [input] 自身取音轨；HLS 的
     *   `EXT-X-MEDIA:TYPE=AUDIO`（音轨挂在独立 playlist 上）会传入单独下载的音轨文件。
     * @return 成功（产物能被解析出视频轨道）返回 true
     */
    fun transcode(
        input: File,
        output: File,
        audioSource: File? = null,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val audioTemp = File(output.parentFile, output.nameWithoutExtension + ".audio.m4a")
        var audioUsable: File? = null
        try {
            // 1) 先决定音轨：能直接搬就搬，装不进 MP4 才重编码。
            //    失败也不致命——产物降级为无声视频，总比整单失败好。
            val from = audioSource ?: input
            audioUsable = when (val audioMime = Mp4Remuxer.probe(from).audioMime) {
                null -> null                                        // 本来就没有音轨
                AAC_MIME -> from                                    // 已是 AAC：直接搬，不必重编码
                else -> runCatching { transcodeAudio(from, audioTemp, isCancelled) }
                    .getOrDefault(false)
                    .let { if (it) audioTemp.takeIf { f -> f.length() > 0L } else null }
            }
            // 2) 视频重编码，并把音轨并入
            val ok = transcodeVideo(input, output, audioUsable, onProgress, isCancelled)
            val result = if (output.length() > 0L) {
                Mp4Remuxer.probe(output)
            } else {
                Mp4Remuxer.Probe(false, null, null, 0L, false)
            }
            // 音轨能拿到时，产物就必须真的有音轨：只校验「有视频」会静默放过无声文件
            val audioExpected = audioUsable != null
            val valid = ok && result.hasVideo && (!audioExpected || result.audioMime != null)
            if (!valid) runCatching { output.delete() }
            return valid
        } catch (e: DownloadCancelledException) {
            runCatching { output.delete() }
            throw e
        } catch (_: Exception) {
            runCatching { output.delete() }
            return false
        } finally {
            runCatching { audioTemp.delete() }
        }
    }

    /**
     * 把独立音轨文件转成 AAC（分离音轨编码装不进 MP4 时用，例如 AC-3 / E-AC-3）。
     * 源已经是 AAC 时返回 false——那种情况该走无损转封装，不该重编码。
     */
    fun transcodeAudioToAac(
        input: File,
        output: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean = transcodeAudio(input, output, isCancelled)

    // ---------------- 视频：解码到 Surface → H.264 编码 → MP4 ----------------

    private fun transcodeVideo(
        input: File,
        output: File,
        audioAac: File?,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var started = false
        var completed = false
        try {
            videoExtractor.setDataSource(input.absolutePath)
            var vIndex = -1
            var vFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val f = videoExtractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    vIndex = i
                    vFormat = f
                    break
                }
            }
            val source = vFormat ?: return false
            val vMime = source.getString(MediaFormat.KEY_MIME) ?: return false
            if (vIndex < 0) return false

            // 音频轨（来自上一步的 AAC 临时文件）
            var aFormat: MediaFormat? = null
            if (audioAac != null) {
                audioExtractor.setDataSource(audioAac.absolutePath)
                for (i in 0 until audioExtractor.trackCount) {
                    val f = audioExtractor.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioExtractor.selectTrack(i)
                        aFormat = f
                        break
                    }
                }
            }

            val width = (numberOr(source, MediaFormat.KEY_WIDTH, 640) / 2) * 2
            val height = (numberOr(source, MediaFormat.KEY_HEIGHT, 360) / 2) * 2
            val frameRate = numberOr(source, MediaFormat.KEY_FRAME_RATE, 30).coerceIn(10, 60)
            val durationUs = if (source.containsKey(MediaFormat.KEY_DURATION)) {
                source.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            val encFormat = MediaFormat.createVideoFormat(AVC_MIME, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate(source, width, height, frameRate))
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(AVC_MIME)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            decoder = MediaCodec.createDecoderByType(vMime)
            decoder.configure(source, surface, null, 0)
            decoder.start()

            videoExtractor.selectTrack(vIndex)

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            var videoTrack = -1
            var audioTrack = -1

            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (isCancelled()) throw DownloadCancelledException()

                // 1) 喂解码器
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buf = decoder.getInputBuffer(inIndex)
                        val size = if (buf == null) -1 else videoExtractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, videoExtractor.sampleTime, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2) 解码输出必须渲染到 surface，编码器才能拿到帧
                val decStatus = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (decStatus >= 0) {
                    decoder.releaseOutputBuffer(decStatus, info.size > 0)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        if (isCancelled()) throw DownloadCancelledException()
                        encoder.signalEndOfInputStream()
                    }
                } else if (decStatus <= DEQUEUE_ERROR) {
                    // ERROR_INVALID_STATE / ERROR_UNSUPPORTED / ERROR_INSUFFICIENT_RESOURCE（≤ -4）：
                    // 解码器已入终态错误，再转下去既不会有输出也不会有 EOS——不在此退出，
                    // 循环的唯一出口就是取消标志，任务会永远挂住。立即失败交由上层处置。
                    throw IOException("解码器出错（code=$decStatus），放弃本次转码")
                }

                // 3) 收编码输出
                while (true) {
                    val encStatus = encoder.dequeueOutputBuffer(info, 0)
                    when {
                        encStatus == MediaCodec.INFO_TRY_AGAIN_LATER -> break

                        encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // 视频格式就绪时一次性把音频轨也加上（addTrack 必须在 start 之前）
                            videoTrack = muxer.addTrack(encoder.outputFormat)
                            if (aFormat != null) audioTrack = muxer.addTrack(aFormat)
                            muxer.start()
                            started = true
                        }

                        encStatus >= 0 -> {
                            val encoded = encoder.getOutputBuffer(encStatus)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0 && started && encoded != null && videoTrack >= 0) {
                                encoded.position(info.offset)
                                encoded.limit(info.offset + info.size)
                                muxer.writeSampleData(videoTrack, encoded, info)
                                if (durationUs > 0) {
                                    val pct = ((info.presentationTimeUs * 100) / durationUs).toInt()
                                    onProgress(pct.coerceIn(0, 98))
                                }
                            }
                            encoder.releaseOutputBuffer(encStatus, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                        }

                        encStatus <= DEQUEUE_ERROR ->
                            // 编码器终态错误：内层循环以 timeout=0 空转，不退出就是纯忙等死循环
                            throw IOException("编码器出错（code=$encStatus），放弃本次转码")
                    }
                    if (outputDone) break
                }
            }

            if (!started) return false

            // 4) 视频写完后并入音频（MediaMuxer 允许分轨顺序写入，只要每轨时间戳单调）
            if (audioTrack >= 0) {
                if (!copyAllSamples(audioExtractor, muxer, audioTrack, isCancelled)) return false
            }

            completed = true
            return true
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            if (!completed) runCatching { output.delete() }
        }
    }

    // ---------------- 音频：解码 → PCM → AAC ----------------

    private fun transcodeAudio(input: File, output: File, isCancelled: () -> Boolean): Boolean {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var started = false
        var completed = false
        try {
            extractor.setDataSource(input.absolutePath)
            var aIndex = -1
            var aFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    aIndex = i
                    aFormat = f
                    break
                }
            }
            val source = aFormat ?: return false
            if (aIndex < 0) return false
            val srcMime = source.getString(MediaFormat.KEY_MIME) ?: return false
            if (srcMime == AAC_MIME) return false // 已是 AAC，上层应走去重封装路径

            val sampleRate = numberOr(source, MediaFormat.KEY_SAMPLE_RATE, 44_100)
            val channels = numberOr(source, MediaFormat.KEY_CHANNEL_COUNT, 2).coerceIn(1, 2)

            decoder = MediaCodec.createDecoderByType(srcMime)
            decoder.configure(source, null, null, 0)
            decoder.start()

            encoder = MediaCodec.createEncoderByType(AAC_MIME)
            val encFormat = MediaFormat.createAudioFormat(AAC_MIME, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            extractor.selectTrack(aIndex)

            val info = MediaCodec.BufferInfo()
            val bytesPerSecond = sampleRate.toLong() * channels * 2L // PCM 16bit
            var pcmPtsUs = 0L
            var inputDone = false
            var eosSent = false
            var outputDone = false
            var encoderTrack = -1

            var pending: ByteArray? = null
            var pendingOffset = 0

            while (!outputDone) {
                if (isCancelled()) throw DownloadCancelledException()

                // 1) 喂解码器
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buf = decoder.getInputBuffer(inIndex)
                        val size = if (buf == null) -1 else extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // 2) 取解码出的 PCM（先整块拷出，避免编码器缓冲区不足时丢帧）
                if (pending == null) {
                    val decStatus = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (decStatus >= 0) {
                        if (info.size > 0) {
                            val buf = decoder.getOutputBuffer(decStatus)
                            if (buf != null) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val copy = ByteArray(info.size)
                                buf.get(copy)
                                pending = copy
                                pendingOffset = 0
                            }
                        }
                        decoder.releaseOutputBuffer(decStatus, false)
                    } else if (decStatus <= DEQUEUE_ERROR) {
                        // 解码器终态错误（≤ -4）：不再会有 PCM 输出，编码器也就永远等不到 EOS。
                        // 不立即失败的话循环唯一出口是取消标志——任务挂死。
                        throw IOException("解码器出错（code=$decStatus），放弃本次转码")
                    }
                }

                // 3) PCM → 编码器
                if (pending != null) {
                    val inIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val pcm = pending!!
                        val buf = encoder.getInputBuffer(inIndex)
                        if (buf == null) {
                            encoder.queueInputBuffer(inIndex, 0, 0, 0, 0)
                        } else {
                            buf.clear()
                            val remain = pcm.size - pendingOffset
                            val take = minOf(remain, buf.remaining())
                            buf.put(pcm, pendingOffset, take)
                            encoder.queueInputBuffer(inIndex, 0, take, pcmPtsUs, 0)
                            pcmPtsUs += take * 1_000_000L / bytesPerSecond
                            pendingOffset += take
                            if (pendingOffset >= pcm.size) pending = null
                        }
                    }
                } else if (inputDone && !eosSent) {
                    // 4) PCM 已喂完 → 给编码器送 EOS
                    val inIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        encoder.queueInputBuffer(inIndex, 0, 0, pcmPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }

                // 5) 收编码输出
                while (true) {
                    val encStatus = encoder.dequeueOutputBuffer(info, 0)
                    when {
                        encStatus == MediaCodec.INFO_TRY_AGAIN_LATER -> break

                        encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            encoderTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            started = true
                        }

                        encStatus >= 0 -> {
                            val buf = encoder.getOutputBuffer(encStatus)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0 && started && buf != null && encoderTrack >= 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer.writeSampleData(encoderTrack, buf, info)
                            }
                            encoder.releaseOutputBuffer(encStatus, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                        }

                        encStatus <= DEQUEUE_ERROR ->
                            // 编码器终态错误：内层循环以 timeout=0 空转，不退出就是纯忙等死循环
                            throw IOException("编码器出错（code=$encStatus），放弃本次转码")
                    }
                    if (outputDone) break
                }
            }

            completed = started
            return started
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
            if (!completed) runCatching { output.delete() }
        }
    }

    // ---------------- 工具 ----------------

    /** 把某个 extractor 的全部样本写入 muxer 指定轨道（用于把转好的 AAC 并入视频）。 */
    private fun copyAllSamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        trackIndex: Int,
        isCancelled: () -> Boolean
    ): Boolean {
        return try {
            val buffer = ByteBuffer.allocateDirect(SAMPLE_BUFFER)
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (isCancelled()) return false
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                buffer.position(0)
                buffer.limit(size)
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(trackIndex, buffer, info)
                extractor.advance()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun numberOr(format: MediaFormat, key: String, default: Int): Int {
        if (!format.containsKey(key)) return default
        return runCatching { format.getInteger(key) }.getOrElse {
            runCatching { format.getFloat(key).toInt() }.getOrDefault(default)
        }
    }

    private fun videoBitrate(source: MediaFormat, width: Int, height: Int, frameRate: Int): Int {
        val declared = runCatching { source.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
        if (declared in 1..MAX_VIDEO_BITRATE) return declared
        val estimate = (width.toLong() * height * frameRate * 0.09).toInt()
        return estimate.coerceIn(MIN_VIDEO_BITRATE, MAX_VIDEO_BITRATE)
    }

    private const val SAMPLE_BUFFER = 256 * 1024
}
