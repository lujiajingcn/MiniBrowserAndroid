package com.minibrowser.web

/**
 * 本地文件分流：决定一个文件是在 WebView 标签内渲染，还是交给系统应用。
 *
 * 与 Electron 版 local-file.js 保持同一份扩展名清单，避免两端行为不一致。
 * 未知扩展名一律走 SYSTEM —— 猜成 TAB 只会得到空白标签，
 * 而系统至少能给出「没有应用可打开」的明确反馈。
 */
object LocalFileKind {
    const val TAB = "tab"
    const val SYSTEM = "system"

    private val TAB_EXTENSIONS = setOf(
        // 网页 / 文本
        "html", "htm", "mhtml", "txt", "text", "md", "markdown", "json", "xml", "log",
        // 图片
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico", "avif",
        // 音频 / 视频（WebView 自带媒体播放器，mp4/webm 支持取决于设备编解码器）
        "mp3", "wav", "ogg", "m4a", "aac", "flac", "opus",
        "mp4", "webm", "ogv", "m4v",
        // PDF 不在 WebView 内渲染，单独走 SYSTEM
    )

    /** @return TAB 或 SYSTEM */
    fun of(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext.isNotEmpty() && ext in TAB_EXTENSIONS) TAB else SYSTEM
    }

    /** 系统打开时使用的 MIME 类型；未知类型返回 */* 让系统自行判断。 */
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
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            else -> "*/*"
        }
    }
}
