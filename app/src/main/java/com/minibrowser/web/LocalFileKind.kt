package com.minibrowser.web

/**
 * 本地文件分流：决定一个文件是在 WebView 标签内渲染，还是交给系统应用。
 *
 * 与 Electron 版 local-file.js 保持同一份扩展名清单，避免两端行为不一致。
 * 未知扩展名一律走 SYSTEM —— 猜成 TAB 只会得到空白标签，
 * 而系统至少能给出「没有应用可打开」的明确反馈。
 *
 * 清单依据 2026-12-14 批量实测（Electron Chromium 逐个 file:// 加载）：
 * - aac 已移除：实测触发下载，不走 TAB；系统打开时由 mimeOf 给出 audio/aac。
 * - tsv 已加入：实测为 text/plain 内联；csv 仍下载。
 * - heic/heif/jxl/tif/tiff 验证未完成，暂不加入。
 * 注：Android WebView 同为 Chromium 内核，文本/图片渲染行为与实测一致；
 * 媒体编解码仍受设备能力影响，与 Electron 侧可能不同。
 */
object LocalFileKind {
    const val TAB = "tab"
    const val SYSTEM = "system"

    private val TAB_EXTENSIONS = setOf(
        // 网页 / 文本（含 2026-12-14 实测通过的各类源码与配置文本）
        "html", "htm", "mhtml", "txt", "text", "md", "markdown", "json", "xml", "log",
        "yaml", "yml", "toml", "ini", "conf", "cfg", "env", "properties",
        "sql", "rst", "tex", "jsonl", "ndjson", "srt", "vtt",
        "css", "js", "ts", "py", "sh", "c", "cpp", "java", "go", "rs", "kt",
        "php", "rb", "lua", "tsv",
        // 图片（apng / jfif / pjpeg / pjp 实测内联）
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico", "avif",
        "apng", "jfif", "pjpeg", "pjp",
        // 音频 / 视频（aac 实测触发下载，已移除；mp4/webm 支持取决于设备编解码器）
        "mp3", "wav", "ogg", "m4a", "flac", "opus",
        "mp4", "webm", "ogv", "m4v",
        // PDF 不在 WebView 内渲染，单独走 SYSTEM
    )

    /** @return TAB 或 SYSTEM */
    fun of(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext.isNotEmpty() && ext in TAB_EXTENSIONS) TAB else SYSTEM
    }

    /** 系统打开时使用的 MIME 类型；未知类型返回通配 MIME，让系统自行判断。
        （注释里不能出现「星、斜杠」相邻的字面量——那会提前终止 KDoc，
        后面的文字会被当代码解析，整个文件编译失败。） */
    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "pdf" -> "application/pdf"
            "html", "htm" -> "text/html"
            "mhtml" -> "message/rfc822"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "rtf" -> "application/rtf"
            "epub" -> "application/epub+zip"
            "mobi" -> "application/x-mobipocket-ebook"
            "azw", "azw3" -> "application/vnd.amazon.ebook"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            "csv" -> "text/csv"
            "txt" -> "text/plain"
            "md" -> "text/markdown"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            else -> "*/*"
        }
    }
}
