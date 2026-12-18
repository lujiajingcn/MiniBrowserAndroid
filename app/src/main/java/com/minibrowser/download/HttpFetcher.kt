package com.minibrowser.download

import android.util.Log
import android.webkit.CookieManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 视频下载用的 HTTP 抓取（对应桌面端交给 ffmpeg 的「输入侧请求头」那一层）。
 *
 * 与 Electron 版 video-ffmpeg.js 的 buildFfmpegArgs 同构，缺一不可：
 *  - `Referer` / `Origin` 只发 **origin**（scheme://host[:port]），不带路径——与浏览器
 *    跨源请求的 referrer policy（strict-origin-when-cross-origin）一致，实测防盗链 CDN 按此放行；
 *  - `User-Agent` 用页面 UA，避免被 UA 校验拦截；
 *  - 额外带上 WebView 的 **Cookie**（端上有登录态的站点，HLS 分段请求同样需要鉴权）。
 */
object HttpFetcher {

    private const val TAG = "VideoDownloadManager"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val COPY_BUFFER = 64 * 1024

    /** 断点汇报步长：每写入 4MB 回调一次 [downloadTo] 的 onCheckpoint，避免回调过频。 */
    private const val CHECKPOINT_STEP = 4L * 1024 * 1024

    /**
     * 下载的重试次数（首次 + 3 次）。
     *
     * 之所以给到 4：短包（响应体提前结束）的第一轮必然是「整段下载」，之后每轮只补
     * 缺失的尾部，所以多留一轮的代价极小，却能显著提高弱网/模拟器链路下的成功率。
     */
    private const val DEFAULT_ATTEMPTS = 4

    /** 文本（播放列表）体积上限：正常 m3u8 只有几 KB，超过即视为异常响应，避免被喂大文件。 */
    private const val MAX_TEXT_BYTES = 4L * 1024 * 1024

    /** 进度回调：已读字节数 / 总字节数（总长度未知时为 -1）。 */
    fun interface ProgressListener {
        fun onProgress(read: Long, total: Long)
    }

    /** 提取 URL 的 origin；非法 / 空值返回空串（调用方据此跳过 Referer/Origin）。 */
    fun originOf(url: String?): String {
        if (url.isNullOrEmpty()) return ""
        return try {
            val u = URL(url)
            val port = if (u.port > 0) ":${u.port}" else ""
            "${u.protocol}://${u.host}$port"
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 构造与桌面端一致的请求头（Referer/Origin）。
     * 注意 referer 归一化为 origin 后 `+ "/"`，Origin 不带尾斜杠——与浏览器行为一致。
     */
    fun headersOf(req: VideoRequest): Map<String, String> {
        val origin = originOf(req.referer)
        if (origin.isEmpty()) return emptyMap()
        return mapOf(
            "Referer" to "$origin/",
            "Origin" to origin
        )
    }

    /** 取 WebView 的 Cookie（端上等价于桌面端复用 session 的登录态）。 */
    fun cookieFor(url: String): String? = runCatching {
        CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun open(
        url: String,
        req: VideoRequest,
        rangeStart: Long?,
        rangeEnd: Long?,
        identityEncoding: Boolean
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        // 关掉 URLConnection 层的缓存：某些环境会把 304 透明地转成"200 + 缓存体"，
        // 一旦缓存体与 Content-Length 不一致，读起来就是「unexpected end of stream」
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", req.userAgent ?: DEFAULT_UA)
        headersOf(req).forEach { (k, v) -> conn.setRequestProperty(k, v) }
        cookieFor(url)?.let { conn.setRequestProperty("Cookie", it) }
        // 二进制下载声明 identity，避免透明 gzip 让 Content-Length 与实际字节数不符（进度条失真）
        if (identityEncoding) conn.setRequestProperty("Accept-Encoding", "identity")
        // 刻意**不**发 `Connection: close`：
        // 主动要求关闭会让服务端在响应体最后几个字节还没落地时就拆掉连接（Node/Windows 上
        // 有名的「尾包丢失」，表现正是「已收 N-3 / 声明 N」），HLS 分片这种小响应首当其冲。
        // 交给连接池复用反而更稳，也省掉每片的握手开销。
        if (rangeStart != null) {
            val end = rangeEnd?.let { "-$it" } ?: "-"
            conn.setRequestProperty("Range", "bytes=$rangeStart$end")
        }
        return conn
    }

    /** 拉取文本（播放列表）。非 2xx 直接抛出带状态码的异常；带重试。 */
    fun getText(url: String, req: VideoRequest, attempts: Int = DEFAULT_ATTEMPTS): String {
        return withRetry("读取 $url", attempts) { getTextOnce(url, req) }
    }

    private fun getTextOnce(url: String, req: VideoRequest): String {
        val conn = open(url, req, null, null, identityEncoding = true)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code（$url）")
            val stream = conn.inputStream ?: throw IOException("响应为空（$url）")
            stream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(COPY_BUFFER)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_TEXT_BYTES) throw IOException("播放列表过大，已中止（$url）")
                    out.write(buf, 0, n)
                }
                return out.toString(Charsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 拉取二进制（HLS 的 AES-128 密钥）。 */
    fun getBytes(url: String, req: VideoRequest, attempts: Int = DEFAULT_ATTEMPTS): ByteArray {
        return withRetry("读取 $url", attempts) {
            val conn = open(url, req, null, null, identityEncoding = true)
            try {
                val code = conn.responseCode
                if (code !in 200..299) throw IOException("HTTP $code（$url）")
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * 响应体不完整：连接在声明长度之前就结束了，实收字节少于 `Content-Length`。
     *
     * ⚠️ 实测过一种**比「尾部截断」更恶劣**的情况：响应体在**中途丢了 1 个字节**，
     * 于是「长度少 1、后续内容整体错位一格」。因此调用方**绝不能**把已收字节当成
     * 「合法前缀」去用 Range 补尾——那只会把长度补齐而内容依旧错位，
     * 最终在解密 / 转封装阶段以极难排查的形态炸掉。
     * 这里只负责如实报出「短了多少」，由上层整段重下 + 结构校验来兜。
     */
    private class ShortResponseException(
        val received: Long,
        val expected: Long,
        url: String,
        cause: Throwable?
    ) : IOException("响应不完整（$url）：已收 $received / 期望 $expected 字节", cause)

    /**
     * 把 [url] 下载到 [dest]。
     *
     * @param rangeStart/RangeEnd 非空时按 EXT-X-BYTERANGE 发 Range 请求（End 为闭区间末端）
     * @param append=true 时**追加**到 dest 末尾（续传用，配合 [rangeStart] 从断点接着写）；
     *   默认 false = 覆盖写。
     * @param isPaused 暂停检查：命中即抛 [DownloadPausedException]，**不删 dest**，
     *   让调用方保留已下载的字节（取消则会删）。
     * @param onCheckpoint 每写入一块数据回调一次「当前已落盘的总字节数」，
     *   供调用方记录断点。回调抛异常会中断下载。
     *
     * 失败一律**整段重下**（先删半成品）：
     *  - 短包（[ShortResponseException]）→ 已收字节不保证是合法前缀（可能中途丢字节），
     *    所以不能续传，只能重下；
     *  - 其它硬失败（连接被拒、HTTP 非 2xx、超时）→ 同样删掉重下；
     *  - 取消（[DownloadCancelledException]）不消耗重试次数，直接上抛；
     *  - 暂停（[DownloadPausedException]）同样直接上抛，但**保留已落盘数据**。
     */
    fun downloadTo(
        url: String,
        dest: File,
        req: VideoRequest,
        rangeStart: Long? = null,
        rangeEnd: Long? = null,
        attempts: Int = DEFAULT_ATTEMPTS,
        append: Boolean = false,
        onProgress: ProgressListener? = null,
        isCancelled: () -> Boolean = { false },
        isPaused: () -> Boolean = { false },
        onCheckpoint: ((Long) -> Unit)? = null
    ): Long {
        var last: Exception? = null
        // Range/append 允许在尝试之间变化：追加模式失败后降级为整文件重下（见 catch 分支）
        var rs = rangeStart
        var ap = append
        for (attempt in 1..attempts) {
            if (isCancelled()) throw DownloadCancelledException()
            if (isPaused()) throw DownloadPausedException()
            try {
                return downloadOnce(
                    url, dest, req, rs, rangeEnd, ap,
                    onProgress, isCancelled, isPaused, onCheckpoint
                )
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: DownloadPausedException) {
                // ★ 暂停不删已落盘的数据——那是续传的依据
                throw e
            } catch (e: Exception) {
                last = e
                // 半截数据不可复用，重下前必须清掉（续传也一并作废）
                runCatching { dest.delete() }
                if (ap) {
                    // ★ 追加模式（断点续传）失败后不能按原断点重试：半成品已被删除，
                    // 带着原 rangeStart 重试只会取到尾部字节写进空文件；删除若失败
                    // （文件被占用）则会追加到旧文件后面。两种结果都是缺头（或缺中段）
                    // 的损坏产物——一律降级为整文件重下（覆盖写，天然截断旧内容）。
                    rs = null
                    ap = false
                }
                if (attempt < attempts) {
                    Log.w(TAG, "下载第 $attempt/$attempts 次失败，将整段重下：${e.message}")
                    sleepBackoff(attempt)
                }
            }
        }
        throw IOException("下载失败：${last?.message ?: "未知错误"}", last)
    }

    private fun downloadOnce(
        url: String,
        dest: File,
        req: VideoRequest,
        rangeStart: Long?,
        rangeEnd: Long?,
        append: Boolean,
        onProgress: ProgressListener?,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        onCheckpoint: ((Long) -> Unit)?
    ): Long {
        val conn = open(url, req, rangeStart, rangeEnd, identityEncoding = true)
        try {
            val code = conn.responseCode
            // 取 Range 时服务器可返回 206；未取 Range 时 200
            if (code !in 200..299) throw IOException("HTTP $code（$url）")
            val totalHeader = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            // 请求了 Range 却返回 200 = 服务器不支持 Range，响应体是整段而非该段
            val ignoredRange = rangeStart != null && code == 200
            val total = if (totalHeader > 0L) totalHeader else -1L

            val input: InputStream = conn.inputStream ?: throw IOException("响应为空（$url）")
            // append 时，本次写入的起点是文件原有长度（= 断点字节数）
            val base = if (append && dest.exists()) dest.length() else 0L
            // 请求了 Range 却返回 200 = 服务器不支持 Range：响应体是整个文件，
            // 不是请求的字节区间。无论是否追加，落盘都会得到与断点/分片不符的
            // 产物（追加必然重复内容；覆盖写则拿到错误区段），必须报错。
            if (ignoredRange) {
                throw IOException("服务器忽略了 Range 请求（HTTP $code），无法下载指定字节区间")
            }
            var written = 0L
            var lastCheckpoint = 0L
            try {
                input.use { ins ->
                    dest.parentFile?.mkdirs()
                    java.io.FileOutputStream(dest, append).use { fos ->
                        val buf = ByteArray(COPY_BUFFER)
                        while (true) {
                            if (isCancelled()) throw DownloadCancelledException()
                            if (isPaused()) throw DownloadPausedException()
                            val n = ins.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            written += n
                            onProgress?.onProgress(written, total)
                            // 每 4MB 汇报一次断点，避免回调过于频繁
                            if (onCheckpoint != null && written - lastCheckpoint >= CHECKPOINT_STEP) {
                                lastCheckpoint = written
                                fos.flush()
                                onCheckpoint(base + written)
                            }
                        }
                        fos.flush()
                    }
                }
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: DownloadPausedException) {
                throw e
            } catch (e: Exception) {
                val hint = if (ignoredRange) "，服务器忽略了 Range" else ""
                throw IOException(
                    "响应中断（HTTP $code，已收 $written / 声明 $totalHeader 字节$hint）：${e.message}", e
                )
            }
            // 正常读到 EOF，但比声明长度短：部分协议栈不会抛异常，只是安静地提前结束
            if (total > 0L && written < total) {
                throw ShortResponseException(written, total, url, null)
            }
            // 最后一批数据也要落断点，否则「正好下完就暂停」会丢掉断点
            onCheckpoint?.invoke(base + written)
            return base + written
        } finally {
            conn.disconnect()
        }
    }

    /** 带重试地执行一次网络操作；取消异常直接上抛，不消耗重试次数。 */
    private fun <T> withRetry(what: String, attempts: Int, block: () -> T): T {
        var last: Exception? = null
        for (attempt in 1..attempts) {
            try {
                return block()
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (attempt < attempts) sleepBackoff(attempt)
            }
        }
        throw IOException("$what 失败：${last?.message ?: "未知错误"}", last)
    }

    /**
     * 重试退避：250ms → 500ms → 1s → 2s（封顶）。
     *
     * 实测弱网 / 模拟器链路上的截断是**成片出现**的：某个几秒的窗口内所有请求都短包。
     * 退避太短会在这个坏窗口里把重试次数一次耗光，所以间隔必须随次数增长，用来「熬过」窗口。
     */
    fun sleepBackoff(attempt: Int, baseMs: Long = 250L, capMs: Long = 2_000L) {
        val delay = minOf(baseMs shl (attempt - 1).coerceIn(0, 6), capMs)
        try {
            Thread.sleep(delay)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 默认 UA 兜底（未拿到页面 UA 时使用，与 BrowserWebView.CHROME_MOBILE_UA 同族）。 */
    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
}
