package com.minibrowser.web

/**
 * 轻量 Markdown → HTML 转换器（Android 端）。
 *
 * 与 Electron 版 content-convert.js 是同一套思路：源文件 → HTML 字符串 → 内嵌渲染。
 * 不做完整 CommonMark 实现，覆盖日常笔记的常用语法：
 * 标题、无序/有序列表、代码块、行内代码、粗体/斜体、链接、图片、引用、分隔线、表格、段落。
 * 输出做了 HTML 转义，避免源文本里的标签被当成 HTML 执行。
 *
 * 为什么不用 JS 库（marked）：Android WebView 内没有现成的 JS 依赖注入链路，
 * 引入 assets 内的 JS 文件 + 等待 load 完成会显著增加复杂度和时序风险；
 * 纯 Kotlin 实现可直接单测。
 * 注意：本注释里不能出现「斜杠接星号」的字面序列——Kotlin 的块注释是**嵌套**的，
 * 注释里再出现一个开注释序列会让后面的收尾符只关掉内层，整个文件被当注释吞掉
 * （历史上这里写过 assets 通配符示例，导致「unclosed comment」编译失败）。
 */
object MarkdownConverter {

    /** 需要走转换通道的扩展名。与 Electron content-convert.js 保持一致。 */
    val CONVERT_EXTENSIONS = setOf("md", "markdown")

    fun isConvertible(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in CONVERT_EXTENSIONS
    }

    /** 从源码猜标题：首个 H1，去掉行内标记。 */
    fun guessTitle(source: String, fallback: String): String {
        val line = source.lineSequence().firstOrNull { Regex("^\\s*#\\s+(.+)").containsMatchIn(it) }
            ?: return fallback
        return line.trim()
            .replace(Regex("^#\\s+"), "")
            .replace(Regex("#+\\s*$"), "")
            .replace(Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
            .replace(Regex("[*_`~]"), "")
            .trim()
            .ifEmpty { fallback }
    }

    /** 转换为完整 HTML 文档（含样式与深浅色主题）。 */
    fun toHtml(source: String, title: String): String {
        val body = render(source.replace("\r\n", "\n"))
        val safeTitle = escapeHtml(title)
        return HTML_HEAD
            .replace("__TITLE__", safeTitle)
            .replace("__STYLE__", STYLE) + body + HTML_TAIL
    }

    private fun render(source: String): String {
        val lines = source.lines()
        val out = StringBuilder()
        var i = 0
        var inCode = false
        val code = StringBuilder()

        while (i < lines.size) {
            val line = lines[i]

            // 围栏代码块
            if (line.trimStart().startsWith("```")) {
                if (!inCode) {
                    inCode = true
                    code.setLength(0)
                } else {
                    out.append("<pre><code>").append(escapeHtml(code.toString().trimEnd())).append("</code></pre>\n")
                    inCode = false
                }
                i++
                continue
            }
            if (inCode) {
                code.append(line).append('\n')
                i++
                continue
            }

            val trimmed = line.trim()

            // 空行
            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // 分隔线
            if (Regex("^(-{3,}|\\*{3,}|_{3,})$").matches(trimmed)) {
                out.append("<hr>\n")
                i++
                continue
            }

            // 标题
            val h = Regex("^(#{1,6})\\s+(.*)$").matchEntire(trimmed)
            if (h != null) {
                val level = h.groupValues[1].length
                val text = inline(h.groupValues[2])
                out.append("<h$level>$text</h$level>\n")
                i++
                continue
            }

            // 引用（连续行合并）
            if (trimmed.startsWith(">")) {
                val quote = StringBuilder()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    if (quote.isNotEmpty()) quote.append(' ')
                    quote.append(lines[i].trim().removePrefix(">").trim())
                    i++
                }
                out.append("<blockquote>").append(inline(quote.toString())).append("</blockquote>\n")
                continue
            }

            // 表格（当前行含 | 且下一行是分隔行）
            if (trimmed.contains("|") && i + 1 < lines.size &&
                Regex("^\\s*\\|?[\\s:|-]+\\|[\\s:|-]*$").matches(lines[i + 1])
            ) {
                val header = cells(trimmed)
                i += 2 // 跳过表头与分隔行
                val sb = StringBuilder("<table><thead><tr>")
                header.forEach { sb.append("<th>").append(inline(it)).append("</th>") }
                sb.append("</tr></thead><tbody>\n")
                while (i < lines.size && lines[i].trim().contains("|")) {
                    sb.append("<tr>")
                    cells(lines[i].trim()).forEach { sb.append("<td>").append(inline(it)).append("</td>") }
                    sb.append("</tr>\n")
                    i++
                }
                sb.append("</tbody></table>\n")
                out.append(sb)
                continue
            }

            // 无序列表
            if (Regex("^[-*+]\\s+").matches(trimmed)) {
                out.append("<ul>\n")
                while (i < lines.size && Regex("^\\s*[-*+]\\s+").matches(lines[i])) {
                    val text = lines[i].trim().replace(Regex("^[-*+]\\s+"), "")
                    out.append("<li>").append(inline(text)).append("</li>\n")
                    i++
                }
                out.append("</ul>\n")
                continue
            }

            // 有序列表
            if (Regex("^\\d+\\.\\s+").matches(trimmed)) {
                out.append("<ol>\n")
                while (i < lines.size && Regex("^\\s*\\d+\\.\\s+").matches(lines[i])) {
                    val text = lines[i].trim().replace(Regex("^\\d+\\.\\s+"), "")
                    out.append("<li>").append(inline(text)).append("</li>\n")
                    i++
                }
                out.append("</ol>\n")
                continue
            }

            // 普通段落（连续非空行合并）
            val para = StringBuilder()
            while (i < lines.size && lines[i].trim().isNotEmpty() &&
                !lines[i].trimStart().startsWith("```") &&
                !Regex("^(#{1,6})\\s+").matches(lines[i].trim()) &&
                !Regex("^\\s*[-*+]\\s+").matches(lines[i]) &&
                !Regex("^\\s*\\d+\\.\\s+").matches(lines[i]) &&
                !lines[i].trim().startsWith(">")
            ) {
                if (para.isNotEmpty()) para.append(' ')
                para.append(lines[i].trim())
                i++
            }
            if (para.isNotEmpty()) out.append("<p>").append(inline(para.toString())).append("</p>\n")
            else i++ // 保险：避免死循环
        }
        if (inCode && code.isNotEmpty()) {
            out.append("<pre><code>").append(escapeHtml(code.toString().trimEnd())).append("</code></pre>\n")
        }
        return out.toString()
    }

    private fun cells(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    /** 行内语法：先转义 HTML，再处理图片/链接/代码/粗斜体。 */
    private fun inline(text: String): String {
        var s = escapeHtml(text)
        // 图片：![alt](url)
        s = Regex("!\\[([^\\]]*)\\]\\(([^)]+)\\)").replace(s) { m ->
            "<img src=\"${attr(m.groupValues[2])}\" alt=\"${attr(m.groupValues[1])}\">"
        }
        // 链接：[text](url)
        s = Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)").replace(s) { m ->
            "<a href=\"${attr(m.groupValues[2])}\">${m.groupValues[1]}</a>"
        }
        // 行内代码
        s = Regex("`([^`]+)`").replace(s) { m -> "<code>${m.groupValues[1]}</code>" }
        // 粗体 / 斜体
        s = Regex("\\*\\*([^*]+)\\*\\*").replace(s) { m -> "<strong>${m.groupValues[1]}</strong>" }
        s = Regex("\\*([^*]+)\\*").replace(s) { m -> "<em>${m.groupValues[1]}</em>" }
        return s
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    /** 属性值二次转义（anti XSS）。 */
    private fun attr(s: String): String = escapeHtml(s).replace("'", "&#39;")

    private const val HTML_HEAD = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'self' file: data:; img-src file: data: https: http:; style-src 'unsafe-inline'; script-src 'none'">
<title>__TITLE__</title><style>__STYLE__</style></head><body><main class="md-body">"""

    private const val HTML_TAIL = "</main></body></html>"

    private const val STYLE = """
:root{color-scheme:light dark}
*{box-sizing:border-box}
html,body{margin:0;padding:0;background:#fff;color:#1f2328}
@media(prefers-color-scheme:dark){html,body{background:#0d1117;color:#e6edf3}}
body{font:16px/1.7 -apple-system,BlinkMacSystemFont,"Segoe UI","Microsoft YaHei",sans-serif}
.md-body{max-width:860px;margin:0 auto;padding:24px 18px 72px}
.md-body h1,.md-body h2,.md-body h3,.md-body h4{line-height:1.3;margin:1.5em 0 .5em}
.md-body h1{font-size:1.9em;border-bottom:1px solid #d0d7de;padding-bottom:.3em}
.md-body h2{font-size:1.5em;border-bottom:1px solid #d0d7de;padding-bottom:.3em}
.md-body p,.md-body ul,.md-body ol,.md-body blockquote{margin:.7em 0}
.md-body a{color:#0969da;text-decoration:none}
.md-body img{max-width:100%;height:auto}
.md-body blockquote{padding:0 1em;color:#57606a;border-left:4px solid #d0d7de}
.md-body code{font-family:monospace;font-size:.9em;background:#f6f8fa;padding:.15em .35em;border-radius:4px}
.md-body pre{background:#f6f8fa;border-radius:6px;padding:14px;overflow:auto}
.md-body pre code{background:none;padding:0}
.md-body table{border-collapse:collapse;display:block;overflow:auto;max-width:100%}
.md-body th,.md-body td{border:1px solid #d0d7de;padding:6px 12px}
.md-body th{background:#f6f8fa}
.md-body hr{border:0;border-top:1px solid #d0d7de;margin:20px 0}
@media(prefers-color-scheme:dark){
.md-body h1,.md-body h2{border-color:#30363d}
.md-body a{color:#58a6ff}
.md-body blockquote{color:#8b949e;border-color:#30363d}
.md-body code,.md-body pre{background:#161b22}
.md-body th{background:#161b22}
.md-body th,.md-body td{border-color:#30363d}
.md-body hr{border-color:#30363d}}
"""
}
