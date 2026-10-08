package com.minibrowser.download

import java.net.URI
import java.util.Locale

/**
 * HLS 播放列表解析（纯逻辑，不依赖 Android SDK，便于用 JVM 单测覆盖）。
 *
 * 桌面端这一步由 ffmpeg 的 hls demuxer 完成：自动选码率最高的 variant、按 EXT-X-KEY
 * 解密、按 EXT-X-MAP 处理 fMP4。Android 端没有 ffmpeg，因此把这一段显式实现出来，
 * 让「HLS → MP4」的转封装在端上成立。
 */

/**
 * EXT-X-KEY 描述。
 *
 * @param method  "NONE" / "AES-128" / "SAMPLE-AES"（后者端上不支持，会明确报错而不是写出坏文件）
 * @param uri     密钥地址（METHOD=NONE 时为 null）
 * @param ivHex   显式 IV（形如 0x…）；缺失时按 HLS 规范用「媒体序号」当 IV
 */
data class M3u8Key(
    val method: String,
    val uri: String?,
    val ivHex: String?
)

/**
 * 一个媒体分片。
 *
 * @param byteRangeLength 非空表示 EXIT-X-BYTERANGE 指定了长度（需发 Range 请求）
 * @param byteRangeOffset 偏移；BYTERANGE 只写长度时按规范紧接着上一段
 * @param sequence        媒体序号（= EXT-X-MEDIA-SEQUENCE + 下标），用于推导缺省 IV
 */
data class M3u8Segment(
    val uri: String,
    val durationMs: Long,
    val key: M3u8Key?,
    val initSegmentUri: String?,
    val byteRangeLength: Long?,
    val byteRangeOffset: Long?,
    val sequence: Long
)

/** 媒体播放列表（可直接下载分片）。 */
data class M3u8Media(
    val segments: List<M3u8Segment>,
    val targetDurationSec: Double,
    val complete: Boolean
)

/**
 * 主播放列表中的一个码率变体。
 *
 * @param audioGroupId `#EXT-X-STREAM-INF` 的 `AUDIO="group-id"`：指向
 *   `#EXT-X-MEDIA:TYPE=AUDIO` 声明的音轨组。**非空意味着这个变体自己的 playlist 里只有视频**
 *   （或至少音轨被单独挂在别处），必须把该组的音轨一并下载，否则产物无声。
 */
data class M3u8Variant(
    val uri: String,
    val bandwidth: Long,
    val resolution: String?,
    val audioGroupId: String? = null
)

/**
 * 主播放列表里的一个 rendition（`#EXT-X-MEDIA`）：音轨 / 备用画面 / 字幕。
 *
 * 对应 ffmpeg 的 hls demuxer 自动挑选音频 rendition 的行为——端上没有 ffmpeg，
 * 必须自己把这条规则实现出来，否则 Apple / CMAF 这类「视频与音轨分开」的流会下成无声视频。
 *
 * @param type       AUDIO / VIDEO / SUBTITLES / CLOSED-CAPTIONS
 * @param groupId    所属组，与 `#EXT-X-STREAM-INF` 的 AUDIO/SUBTITLES 属性对应
 * @param isDefault  `DEFAULT=YES`：播放器默认应该选这条（选音轨时优先它）
 * @param uri        独立的 playlist 地址；CLOSED-CAPTIONS 没有 URI（内嵌在视频轨里）
 */
data class M3u8Rendition(
    val type: String,
    val groupId: String,
    val name: String?,
    val language: String?,
    val isDefault: Boolean,
    val uri: String?
)

object M3u8Parser {

    /** 是否为主播放列表（含 EXT-X-STREAM-INF 即为 master）。 */
    fun isMasterPlaylist(text: String): Boolean =
        text.lineSequence().any { it.trim().startsWith("#EXT-X-STREAM-INF", ignoreCase = true) }

    /**
     * 解析主播放列表的变体列表。
     * 形如：
     *   #EXT-X-STREAM-INF:BANDWIDTH=1280000,RESOLUTION=640x360
     *   low/index.m3u8
     */
    fun parseVariants(text: String, baseUrl: String): List<M3u8Variant> {
        val out = mutableListOf<M3u8Variant>()
        var pendingAttrs: Map<String, String>? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                pendingAttrs = parseAttributes(line.substringAfter(':', ""))
                continue
            }
            if (line.startsWith("#")) continue
            val attrs = pendingAttrs
            pendingAttrs = null
            if (attrs == null) continue
            out.add(
                M3u8Variant(
                    uri = resolve(baseUrl, line),
                    bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                    resolution = attrs["RESOLUTION"],
                    audioGroupId = attrs["AUDIO"]?.takeIf { it.isNotEmpty() }
                )
            )
        }
        return out
    }

    /**
     * 解析 `#EXT-X-MEDIA` 声明的 rendition 列表（音轨/字幕等）。
     * 形如：
     *   #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio/index.m3u8"
     */
    fun parseRenditions(text: String, baseUrl: String): List<M3u8Rendition> {
        val out = mutableListOf<M3u8Rendition>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-MEDIA", ignoreCase = true)) continue
            // 注意别把 #EXT-X-MEDIA-SEQUENCE 误当成本标签
            if (line.startsWith("#EXT-X-MEDIA-", ignoreCase = true)) continue
            val attrs = parseAttributes(valueAfterColon(line) ?: "")
            val type = (attrs["TYPE"] ?: "").uppercase(Locale.ROOT)
            if (type.isEmpty()) continue
            out.add(
                M3u8Rendition(
                    type = type,
                    groupId = attrs["GROUP-ID"] ?: "",
                    name = attrs["NAME"],
                    language = attrs["LANGUAGE"],
                    isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true),
                    uri = attrs["URI"]?.takeIf { it.isNotEmpty() }?.let { resolve(baseUrl, it) }
                )
            )
        }
        return out
    }

    /**
     * 选一条音轨 rendition：与 ffmpeg 的默认策略对齐——优先 `DEFAULT=YES`，其次第一条可下载的。
     *
     * [groupId] 为变体声明的 `AUDIO="…"`；组名对不上时（个别站点大小写/拼写不一致）退化为
     * 「任意一条带 URI 的 AUDIO rendition」，宁可选到非首选音轨，也不要下成无声视频。
     */
    fun pickAudioRendition(renditions: List<M3u8Rendition>, groupId: String?): M3u8Rendition? {
        val audio = renditions.filter { it.type == "AUDIO" && it.uri != null }
        if (audio.isEmpty()) return null
        val inGroup = groupId?.let { id ->
            audio.filter { it.groupId.equals(id, ignoreCase = true) }
        }.orEmpty()
        // 组名对不上时退回全部候选（见上面的注释：宁可挑到非首选音轨，也不要下成无声视频）
        val candidates = inGroup.ifEmpty { audio }
        return candidates.firstOrNull { it.isDefault } ?: candidates.first()
    }

    /**
     * 挑选要下载的变体：与 ffmpeg 的默认行为一致（取码率最高者）。
     * BANDWIDTH 全缺失时退化为「第一个」（保证仍能下载，而不是直接失败）。
     */
    fun pickBestVariant(variants: List<M3u8Variant>): M3u8Variant? =
        variants.maxByOrNull { it.bandwidth } ?: variants.firstOrNull()

    /**
     * 解析媒体播放列表。逐行单遍扫描，维护「当前生效的 KEY / MAP」与「待配对的 EXTINF / BYTERANGE」。
     * 非关键标签（#EXT-X-PROGRAM-DATE-TIME、#EXT-X-DISCONTINUITY 等）忽略——它们不影响下载与转封装。
     */
    fun parseMedia(text: String, baseUrl: String): M3u8Media {
        var targetDuration = 0.0
        var complete = false
        // 规范：未出现 EXT-X-MEDIA-SEQUENCE 时序号从 0 起
        var mediaSequence = 0L

        var currentKey: M3u8Key? = null
        var currentMap: String? = null

        var pendingDurationMs = -1L
        var pendingRangeLength: Long? = null
        var pendingRangeOffset: Long? = null

        // BYTERANGE 只写长度时，偏移紧接着「同一 URI 的上一段」
        var lastRangeUri: String? = null
        var lastRangeEnd: Long = 0L

        val segments = mutableListOf<M3u8Segment>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXT-X-TARGETDURATION", ignoreCase = true) -> {
                    targetDuration = valueAfterColon(line)?.toDoubleOrNull() ?: 0.0
                }

                line.startsWith("#EXT-X-MEDIA-SEQUENCE", ignoreCase = true) -> {
                    // 规范：未出现该标签时序号从 0 起，故只需在出现时覆盖
                    mediaSequence = valueAfterColon(line)?.toLongOrNull() ?: 0L
                }

                line.startsWith("#EXT-X-ENDLIST", ignoreCase = true) -> complete = true

                line.startsWith("#EXT-X-KEY", ignoreCase = true) -> {
                    val attrs = parseAttributes(valueAfterColon(line) ?: "")
                    val method = (attrs["METHOD"] ?: "NONE").uppercase(Locale.ROOT)
                    currentKey = if (method == "NONE") {
                        null
                    } else {
                        M3u8Key(
                            method = method,
                            uri = attrs["URI"]?.let { resolve(baseUrl, it) },
                            ivHex = attrs["IV"]
                        )
                    }
                }

                line.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    val attrs = parseAttributes(valueAfterColon(line) ?: "")
                    currentMap = attrs["URI"]?.let { resolve(baseUrl, it) }
                }

                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val v = valueAfterColon(line)?.substringBefore(',')?.trim()
                    pendingDurationMs = ((v?.toDoubleOrNull() ?: 0.0) * 1000).toLong()
                }

                line.startsWith("#EXT-X-BYTERANGE", ignoreCase = true) -> {
                    val v = valueAfterColon(line)?.trim() ?: ""
                    val len = v.substringBefore('@').toLongOrNull()
                    val off = v.substringAfter('@', "").toLongOrNull()
                    pendingRangeLength = len
                    pendingRangeOffset = off
                }

                line.startsWith("#") -> { /* 其它标签：不影响下载与转封装，忽略 */ }

                else -> {
                    val uri = resolve(baseUrl, line)
                    val length = pendingRangeLength
                    var offset = pendingRangeOffset
                    if (length != null && offset == null) {
                        offset = if (lastRangeUri == uri) lastRangeEnd else 0L
                    }
                    if (length != null && offset != null) {
                        lastRangeUri = uri
                        lastRangeEnd = offset + length
                    }
                    segments.add(
                        M3u8Segment(
                            uri = uri,
                            durationMs = pendingDurationMs.coerceAtLeast(0L),
                            key = currentKey,
                            initSegmentUri = currentMap,
                            byteRangeLength = length,
                            byteRangeOffset = offset,
                            sequence = mediaSequence + segments.size
                        )
                    )
                    pendingDurationMs = -1L
                    pendingRangeLength = null
                    pendingRangeOffset = null
                }
            }
        }

        // 未出现 EXT-X-MEDIA-SEQUENCE 时序号从 0 起（与规范一致）
        return M3u8Media(segments, targetDuration, complete)
    }

    /**
     * 把相对地址解析为绝对地址；解析失败原样返回（兼容 data: / 已是绝对地址等）。
     * 对应 Electron 版 video-detect.js 的 normalizeUrl。
     */
    fun resolve(baseUrl: String, ref: String): String {
        if (ref.isEmpty()) return ref
        return try {
            URI(baseUrl).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
    }

    /** 把 `0x…` 形式的 IV 解析为 16 字节；非法值返回 null（调用方退回按序号推导）。 */
    fun parseIv(ivHex: String?): ByteArray? {
        if (ivHex.isNullOrEmpty()) return null
        val hex = ivHex.removePrefix("0x").removePrefix("0X").removePrefix("0X")
        if (hex.length != 32) return null
        return try {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    /** 按 HLS 规范，EXT-X-KEY 未给 IV 时用「媒体序号」作为 16 字节大端 IV。 */
    fun ivFromSequence(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        var v = sequence
        for (i in 15 downTo 0) {
            iv[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        return iv
    }

    /** 取 `TAG:value` 中第一个冒号之后的内容（标签值里可能再含冒号，如 URI="https://…"）。 */
    private fun valueAfterColon(line: String): String? {
        val idx = line.indexOf(':')
        return if (idx < 0) null else line.substring(idx + 1).trim()
    }

    /**
     * 解析 `KEY=VALUE,KEY="VA,LUE"` 形式的属性表。值可能被双引号包裹且内含逗号，
     * 因此不能用 split(",") —— 必须按引号状态扫描。
     */
    internal fun parseAttributes(text: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val sb = StringBuilder()
        val parts = mutableListOf<String>()
        var inQuotes = false
        for (ch in text) {
            when {
                ch == '"' -> { inQuotes = !inQuotes; sb.append(ch) }
                ch == ',' && !inQuotes -> { parts.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(ch)
            }
        }
        if (sb.isNotEmpty()) parts.add(sb.toString())

        for (part in parts) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq).trim().uppercase(Locale.ROOT)
            val value = part.substring(eq + 1).trim().trim('"')
            out[key] = value
        }
        return out
    }
}
