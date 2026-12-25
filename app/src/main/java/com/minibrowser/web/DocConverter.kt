package com.minibrowser.web

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

/**
 * 常见文档 → HTML 转换器（移植自 Electron 版 doc-convert.js）。
 * 支持：EPUB / DOCX / XLSX / PPTX / RTF / CSV / MOBI(AZW)。
 *
 * 与桌面端同口径的安全边界：
 *  - HTML 输出上限 200 万字符；单张内嵌图片上限 1MB；表格行上限 5000、列上限 120；
 *  - ZIP 资源只从容器读取且有体积/条目上限；文本进 HTML 前转义；清洗脚本与事件属性。
 * 产出 bodyHtml / title，由 [wrapHtml] 包成完整 HTML（CSP 禁脚本）。
 */
object DocConverter {

    private const val MAX_HTML_CHARS = 2_000_000
    private const val MAX_IMAGE_BYTES = 1024 * 1024
    private const val MAX_TABLE_ROWS = 5000
    private const val MAX_TABLE_COLS = 120
    private const val MAX_ZIP_ENTRY_BYTES = 20 * 1024 * 1024L
    private const val MAX_ZIP_TOTAL_BYTES = 120 * 1024 * 1024L
    private const val MAX_ZIP_ENTRIES = 6000
    private const val MAX_TEXT_CHARS = 1_000_000

    private val CONVERTIBLE = setOf("epub", "docx", "xlsx", "pptx", "rtf", "csv", "mobi", "azw", "azw3")

    fun isConvertible(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in CONVERTIBLE
    }

    data class Result(val bodyHtml: String, val title: String)

    fun convert(file: File, filename: String): Result {
        val ext = filename.substringAfterLast('.', "").lowercase()
        val bytes = file.readBytes()
        val result = when (ext) {
            "epub" -> convertEpub(bytes, filename)
            "docx" -> convertDocx(bytes, filename)
            "xlsx" -> convertXlsx(bytes, filename)
            "pptx" -> convertPptx(bytes, filename)
            "rtf" -> Result(rtfToHtml(bytes), filename.removeSuffix(".$ext").ifEmpty { "RTF 文档" })
            "csv" -> Result(convertCsv(bytes, filename), filename.removeSuffix(".$ext").ifEmpty { "CSV 表格" })
            "mobi", "azw", "azw3" -> convertMobi(bytes, filename)
            else -> throw IllegalArgumentException("不支持的文档格式：$ext")
        }
        return result
    }

    fun wrapHtml(title: String, bodyHtml: String): String = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'">
<title>${escapeHtml(title)}</title>
<style>
  html,body{margin:0;padding:0;background:#fff;color:#1f2328}
  body{padding:16px 18px 40px;font:16px/1.75 -apple-system,BlinkMacSystemFont,"Segoe UI","Microsoft YaHei",sans-serif;word-break:break-word}
  h1,h2,h3,h4{line-height:1.35;margin:1.2em 0 .6em}
  h1{font-size:1.6em}h2{font-size:1.35em}h3{font-size:1.15em}
  p{margin:.6em 0}
  img{max-width:100%;height:auto;display:block;margin:.6em auto}
  table{border-collapse:collapse;width:100%;margin:.8em 0;font-size:.92em}
  td,th{border:1px solid #d0d7de;padding:5px 8px;vertical-align:top;word-break:break-word}
  section.epub-chapter,section.pptx-slide{margin-bottom:1.4em;padding-bottom:1em;border-bottom:1px solid #eaeef2}
  section.xlsx-sheet{margin-bottom:1.6em}
  pre{white-space:pre-wrap;word-break:break-word;background:#f6f8fa;padding:10px;border-radius:6px}
  .doc-truncated{color:#8c959f;font-style:italic}
</style>
</head>
<body>
$bodyHtml
</body>
</html>
""".trimIndent()

    // ---------------- 通用工具 ----------------
    private fun escapeHtml(s: String?): String = (s ?: "")
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun safeChar(cp: Int): String = try {
        String(Character.toChars(cp))
    } catch (_: Exception) {
        ""
    }

    private fun decodeEntities(s: String?): String {
        var out = s ?: ""
        out = out.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'")
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m ->
            safeChar(m.groupValues[1].toIntOrNull(16) ?: -1)
        }
        out = Regex("&#(\\d+);").replace(out) { m ->
            safeChar(m.groupValues[1].toIntOrNull(10) ?: -1)
        }
        return out.replace("&amp;", "&")
    }

    private fun xmlText(s: String?): String = decodeEntities((s ?: "").replace(Regex("<[^>]*>"), ""))

    private fun sanitizeHtml(html: String?): String = (html ?: "")
        .replace(Regex("<script\\b[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("<style\\b[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("<iframe\\b[^>]*>[\\s\\S]*?</iframe>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("<object\\b[^>]*>[\\s\\S]*?</object>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("<embed\\b[^>]*/?>", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\son[a-z]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s>]+)", RegexOption.IGNORE_CASE), "")
        .replace(Regex("javascript:", RegexOption.IGNORE_CASE), "")
        .replace(Regex("</?(?:html|head|body)\\b[^>]*>", RegexOption.IGNORE_CASE), "")

    private fun clampHtml(html: String): String =
        if (html.length <= MAX_HTML_CHARS) html
        else html.take(MAX_HTML_CHARS) + "\n<p class=\"doc-truncated\">（文档过长，已截断显示）</p>"

    private fun decodeBuffer(buf: ByteArray, fallback: String = "UTF-8"): String {
        if (buf.size >= 3 && buf[0] == 0xEF.toByte() && buf[1] == 0xBB.toByte() && buf[2] == 0xBF.toByte()) {
            return String(buf, 3, buf.size - 3, Charsets.UTF_8)
        }
        if (buf.size >= 2 && buf[0] == 0xFF.toByte() && buf[1] == 0xFE.toByte()) {
            return String(buf, 2, buf.size - 2, Charsets.UTF_16LE)
        }
        if (buf.size >= 2 && buf[0] == 0xFE.toByte() && buf[1] == 0xFF.toByte()) {
            return String(buf, 2, buf.size - 2, Charsets.UTF_16BE)
        }
        val utf8 = String(buf, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return runCatching { String(buf, Charset.forName(fallback)) }.getOrDefault(utf8)
    }

    private fun mimeOfName(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "bmp" -> "image/bmp"
        else -> null
    }

    private fun normalizeEntryPath(baseDir: String, ref: String): String {
        val cleanedRef = runCatching { java.net.URLDecoder.decode(ref, "UTF-8") }.getOrDefault(ref)
            .replace('\\', '/')
        val combined = if (baseDir.isEmpty()) cleanedRef else "$baseDir/$cleanedRef"
        val parts = mutableListOf<String>()
        for (p in combined.split('/')) {
            when (p) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeAt(parts.lastIndex) else parts.add("..")
                else -> parts.add(p)
            }
        }
        return parts.joinToString("/")
    }

    // 读取 ZIP 为 路径 -> 字节（带上限）
    private fun readZip(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var count = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                count++
                if (count > MAX_ZIP_ENTRIES) throw IllegalArgumentException("压缩包条目过多")
                val name = normalizeEntryPath("", entry.name)
                val buf = ByteArrayOutputStream()
                val tmp = ByteArray(16 * 1024)
                var entryBytes = 0L
                while (true) {
                    val n = zis.read(tmp)
                    if (n < 0) break
                    entryBytes += n
                    total += n
                    if (entryBytes > MAX_ZIP_ENTRY_BYTES || total > MAX_ZIP_TOTAL_BYTES) {
                        throw IllegalArgumentException("压缩包解压体积超过上限")
                    }
                    buf.write(tmp, 0, n)
                }
                out[name] = buf.toByteArray()
            }
        }
        return out
    }

    private fun zipAssetToDataUri(
        zip: Map<String, ByteArray>, baseDir: String, ref: String
    ): String? {
        if (ref.isEmpty() || Regex("^(?:[a-z][a-z0-9+.-]*:|//)", RegexOption.IGNORE_CASE).containsMatchIn(ref)) return null
        val name = normalizeEntryPath(baseDir, ref)
        val data = zip[name] ?: return null
        val mime = mimeOfName(name) ?: return null
        if (data.size > MAX_IMAGE_BYTES) return null
        return "data:$mime;base64," + Base64.encodeToString(data, Base64.NO_WRAP)
    }

    private fun rewriteZipImages(html: String, zip: Map<String, ByteArray>, baseDir: String): String {
        val imgRe = Regex("<img\\b([^>]*)>", RegexOption.IGNORE_CASE)
        val srcRe = Regex("\\bsrc\\s*=\\s*([\"'])([^\"']*)\\1", RegexOption.IGNORE_CASE)
        return imgRe.replace(html) { m ->
            val attrs = m.groupValues[1]
            val sm = srcRe.find(attrs)
            if (sm == null) m.value
            else {
                val uri = zipAssetToDataUri(zip, baseDir, decodeEntities(sm.groupValues[2]))
                if (uri == null) m.value.replaceFirst(Regex("<img\\b", RegexOption.IGNORE_CASE), "<img data-mb-missing-asset=\"1\"")
                else m.value.replaceRange(sm.range, "src=\"$uri\"")
            }
        }
    }

    private fun regexAll(re: Regex, text: String): Sequence<MatchResult> = re.findAll(text)

    // ---------------- EPUB ----------------
    private fun convertEpub(source: ByteArray, filename: String): Result {
        val zip = readZip(source)
        val container = zip["META-INF/container.xml"]?.let { decodeBuffer(it) }
            ?: throw IllegalArgumentException("EPUB 缺少 META-INF/container.xml")
        val opfPath = Regex("full-path\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE)
            .find(container)?.groupValues?.get(2)
            ?: throw IllegalArgumentException("EPUB container.xml 里找不到 OPF 路径")
        val opfBytes = zip[normalizeEntryPath("", opfPath)] ?: throw IllegalArgumentException("EPUB 缺少 OPF 文件：$opfPath")
        val opf = decodeBuffer(opfBytes)
        val title = xmlText(Regex("<dc:title[^>]*>([\\s\\S]*?)</dc:title>", RegexOption.IGNORE_CASE).find(opf)?.groupValues?.get(1))
            .ifEmpty { filename.removeSuffix(".epub").ifEmpty { "EPUB 文档" } }

        val manifest = HashMap<String, Pair<String, String>>()
        for (m in regexAll(Regex("<item\\b([^>]*)/?>", RegexOption.IGNORE_CASE), opf)) {
            val attrs = m.groupValues[1]
            val id = Regex("\\bid\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(2)
            val href = Regex("\\bhref\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(2)
            val type = Regex("\\bmedia-type\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(2) ?: ""
            if (id != null && href != null) manifest[id] = href to type
        }
        val spineXml = Regex("<spine\\b[^>]*>([\\s\\S]*?)</spine>", RegexOption.IGNORE_CASE).find(opf)?.groupValues?.get(1) ?: ""
        val order = mutableListOf<Pair<String, String>>()
        for (m in regexAll(Regex("<itemref\\b([^>]*)/?>", RegexOption.IGNORE_CASE), spineXml)) {
            val idref = Regex("\\bidref\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(2)
            if (idref != null && manifest.containsKey(idref)) order.add(manifest[idref]!!)
        }
        if (order.isEmpty()) {
            manifest.values.filter { Regex("xhtml|html", RegexOption.IGNORE_CASE).containsMatchIn(it.second) || Regex("\\.(?:x?html|htm)$", RegexOption.IGNORE_CASE).containsMatchIn(it.first) }
                .forEach { order.add(it) }
        }
        val opfDir = opfPath.substringBeforeLast('/', "")
        val parts = mutableListOf<String>()
        for ((href, _) in order) {
            val name = normalizeEntryPath(opfDir, href)
            val buf = zip[name] ?: continue
            var html = decodeBuffer(buf)
            val body = Regex("<body\\b[^>]*>([\\s\\S]*?)</body>", RegexOption.IGNORE_CASE).find(html)
            if (body != null) html = body.groupValues[1]
            html = sanitizeHtml(html)
            html = rewriteZipImages(html, zip, name.substringBeforeLast('/', ""))
            parts.add("<section class=\"epub-chapter\">$html</section>")
            if (parts.joinToString("").length > MAX_HTML_CHARS) break
        }
        if (parts.isEmpty()) throw IllegalArgumentException("EPUB 里没有可显示的章节（spine 为空或章节缺失）")
        return Result(clampHtml(parts.joinToString("\n")), title)
    }

    // ---------------- DOCX ----------------
    private fun docxHeadingTag(style: String): String {
        if (Regex("^Title$", RegexOption.IGNORE_CASE).matches(style)) return "h1"
        val m = Regex("^Heading\\s*([1-6])$", RegexOption.IGNORE_CASE).find(style)
        return if (m != null) "h${m.groupValues[1].toInt().coerceIn(1, 6)}" else ""
    }

    private fun docxParagraphHtml(xml: String, zip: Map<String, ByteArray>, rels: Map<String, String>): String {
        val style = Regex("\\bw:pStyle\\b[^>]*\\bw:val\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1) ?: ""
        val inner = StringBuilder()
        var sawImage = false
        for (rm in regexAll(Regex("<w:r(?:\\s[^>]*)?>([\\s\\S]*?)</w:r>", RegexOption.IGNORE_CASE), xml)) {
            val run = rm.groupValues[1]
            for (im in regexAll(Regex("<a:blip\\b[^>]*\\br:embed\\s*=\\s*([\"'])([^\"']+)\\1[^>]*>", RegexOption.IGNORE_CASE), run)) {
                val target = rels[im.groupValues[2]] ?: ""
                val uri = if (target.isNotEmpty()) zipAssetToDataUri(zip, "word", target) else null
                if (uri != null) inner.append("<img src=\"$uri\" alt=\"图片\">")
                sawImage = true
            }
            var text = StringBuilder()
            for (tm in regexAll(Regex("<w:t(?:\\s[^>]*)?>([\\s\\S]*?)</w:t>", RegexOption.IGNORE_CASE), run)) {
                text.append(tm.groupValues[1])
            }
            var t = xmlText(text.toString())
            if (Regex("<w:tab\\b", RegexOption.IGNORE_CASE).containsMatchIn(run)) t = "  $t"
            if (Regex("<w:br\\b", RegexOption.IGNORE_CASE).containsMatchIn(run)) t += "<br>"
            if (t.isEmpty()) continue
            if (Regex("<w:b\\b", RegexOption.IGNORE_CASE).containsMatchIn(run)) t = "<strong>$t</strong>"
            if (Regex("<w:i\\b", RegexOption.IGNORE_CASE).containsMatchIn(run)) t = "<em>$t</em>"
            inner.append(t)
        }
        if (inner.isEmpty() && !sawImage) {
            val t = Regex("<w:t(?:\\s[^>]*)?>([\\s\\S]*?)</w:t>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1) ?: ""
            inner.append(xmlText(t))
        }
        if (inner.isEmpty()) return ""
        val tag = docxHeadingTag(style)
        return if (tag.isNotEmpty()) "<$tag>$inner</$tag>" else "<p>$inner</p>"
    }

    private fun docxTableHtml(xml: String, zip: Map<String, ByteArray>, rels: Map<String, String>): String {
        val rows = mutableListOf<String>()
        for (rm in regexAll(Regex("<w:tr(?:\\s[^>]*)?>([\\s\\S]*?)</w:tr>", RegexOption.IGNORE_CASE), xml)) {
            if (rows.size >= MAX_TABLE_ROWS) break
            val cells = mutableListOf<String>()
            for (cm in regexAll(Regex("<w:tc(?:\\s[^>]*)?>([\\s\\S]*?)</w:tc>", RegexOption.IGNORE_CASE), rm.groupValues[1])) {
                if (cells.size >= MAX_TABLE_COLS) break
                val parts = mutableListOf<String>()
                for (pm in regexAll(Regex("<w:p(?:\\s[^>]*)?>([\\s\\S]*?)</w:p>", RegexOption.IGNORE_CASE), cm.groupValues[1])) {
                    val h = docxParagraphHtml(pm.groupValues[1], zip, rels)
                    if (h.isNotEmpty()) parts.add(h.removePrefix("<p>").removeSuffix("</p>"))
                }
                cells.add("<td>" + parts.joinToString("<br>") + "</td>")
            }
            rows.add("<tr>" + cells.joinToString("") + "</tr>")
        }
        return "<table>" + rows.joinToString("") + "</table>"
    }

    private fun convertDocx(source: ByteArray, filename: String): Result {
        val zip = readZip(source)
        val docXml = zip["word/document.xml"]?.let { decodeBuffer(it) }
            ?: throw IllegalArgumentException("DOCX 缺少 word/document.xml")
        val rels = HashMap<String, String>()
        zip["word/_rels/document.xml.rels"]?.let { decodeBuffer(it) }?.let { rx ->
            for (m in regexAll(Regex("<Relationship\\b([^>]*)/?>", RegexOption.IGNORE_CASE), rx)) {
                val id = Regex("\\bId\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(2)
                val target = Regex("\\bTarget\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(2)
                if (id != null && target != null) rels[id] = target
            }
        }
        val core = zip["docProps/core.xml"]?.let { decodeBuffer(it) }
        val title = xmlText(Regex("<dc:title[^>]*>([\\s\\S]*?)</dc:title>", RegexOption.IGNORE_CASE).find(core ?: "")?.groupValues?.get(1))
            .ifEmpty { filename.substringBeforeLast('.').ifEmpty { "Word 文档" } }

        val blockRe = Regex("<w:tbl(?:\\s[^>]*)?>([\\s\\S]*?)</w:tbl>|<w:p(?:\\s[^>]*)?>([\\s\\S]*?)</w:p>", RegexOption.IGNORE_CASE)
        val parts = mutableListOf<String>()
        for (m in regexAll(blockRe, docXml)) {
            val g1 = m.groups[1]?.value
            val g2 = m.groups[2]?.value
            val html = if (g1 != null) docxTableHtml(g1, zip, rels) else docxParagraphHtml(g2 ?: "", zip, rels)
            if (html.isNotEmpty()) parts.add(html)
            if (parts.joinToString("").length > MAX_HTML_CHARS) break
        }
        if (parts.isEmpty()) throw IllegalArgumentException("DOCX 里没有可显示的正文")
        return Result(clampHtml(parts.joinToString("\n")), title)
    }

    // ---------------- XLSX ----------------
    private fun colIndex(ref: String): Int {
        val m = Regex("^([A-Z]+)", RegexOption.IGNORE_CASE).find(ref) ?: return 0
        var n = 0
        for (ch in m.groupValues[1].uppercase()) n = n * 26 + (ch.code - 64)
        return (n - 1).coerceAtLeast(0)
    }

    private fun convertXlsx(source: ByteArray, filename: String): Result {
        val zip = readZip(source)
        val shared = mutableListOf<String>()
        zip["xl/sharedStrings.xml"]?.let { decodeBuffer(it) }?.let { ss ->
            for (m in regexAll(Regex("<si\\b[^>]*>([\\s\\S]*?)</si>", RegexOption.IGNORE_CASE), ss)) {
                val text = StringBuilder()
                for (tm in regexAll(Regex("<t(?:\\s[^>]*)?>([\\s\\S]*?)</t>", RegexOption.IGNORE_CASE), m.groupValues[1])) {
                    text.append(tm.groupValues[1])
                }
                shared.add(xmlText(text.toString()))
            }
        }
        val names = mutableListOf<String>()
        zip["xl/workbook.xml"]?.let { decodeBuffer(it) }?.let { wb ->
            for (m in regexAll(Regex("<sheet\\b([^>]*)/?>", RegexOption.IGNORE_CASE), wb)) {
                val n = Regex("\\bname\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(2)
                names.add(xmlText(n ?: ""))
            }
        }
        val sheets = zip.keys.mapNotNull { name ->
            val m = Regex("^xl/worksheets/sheet(\\d+)\\.xml$", RegexOption.IGNORE_CASE).find(name)
            if (m != null) name to m.groupValues[1].toInt() else null
        }.sortedBy { it.second }
        if (sheets.isEmpty()) throw IllegalArgumentException("XLSX 里没有工作表")

        val sections = mutableListOf<String>()
        for ((si, sheet) in sheets.withIndex()) {
            val xml = decodeBuffer(zip[sheet.first] ?: continue)
            val rows = mutableListOf<String>()
            for (rm in regexAll(Regex("<row\\b[^>]*>([\\s\\S]*?)</row>", RegexOption.IGNORE_CASE), xml)) {
                if (rows.size >= MAX_TABLE_ROWS) break
                val cells = Array(MAX_TABLE_COLS) { "" }
                val cellRe = Regex("<c\\b([^>]*?)(?:/>|>([\\s\\S]*?)</c>)", RegexOption.IGNORE_CASE)
                for (cm in regexAll(cellRe, rm.groupValues[1])) {
                    val attrs = cm.groupValues[1]
                    val body = cm.groupValues.getOrNull(2) ?: ""
                    val ref = Regex("\\br\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(2) ?: ""
                    val idx = colIndex(ref).coerceAtMost(MAX_TABLE_COLS - 1)
                    val type = Regex("\\bt\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(2) ?: "n"
                    var value = ""
                    if (type == "inlineStr") {
                        val t = StringBuilder()
                        for (tm in regexAll(Regex("<t(?:\\s[^>]*)?>([\\s\\S]*?)</t>", RegexOption.IGNORE_CASE), body)) {
                            t.append(tm.groupValues[1])
                        }
                        value = xmlText(t.toString())
                    } else {
                        val v = Regex("<v(?:\\s[^>]*)?>([\\s\\S]*?)</v>", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)
                        if (v != null) {
                            value = if (type == "s") shared.getOrNull(v.toIntOrNull() ?: -1) ?: "" else xmlText(v)
                        }
                    }
                    cells[idx] = escapeHtml(value)
                }
                var last = cells.size - 1
                while (last >= 0 && cells[last].isEmpty()) last--
                if (last < 0) continue
                rows.add("<tr>" + (0..last).joinToString("") { "<td>${cells[it]}</td>" } + "</tr>")
            }
            val label = escapeHtml(names.getOrNull(si) ?: "Sheet${si + 1}")
            sections.add("<section class=\"xlsx-sheet\"><h2>$label</h2><table>${rows.joinToString("")}</table></section>")
            if (sections.joinToString("").length > MAX_HTML_CHARS) break
        }
        return Result(
            clampHtml(sections.joinToString("\n")),
            filename.substringBeforeLast('.').ifEmpty { "Excel 工作簿" }
        )
    }

    // ---------------- PPTX ----------------
    private fun convertPptx(source: ByteArray, filename: String): Result {
        val zip = readZip(source)
        val slides = zip.keys.mapNotNull { name ->
            val m = Regex("^ppt/slides/slide(\\d+)\\.xml$", RegexOption.IGNORE_CASE).find(name)
            if (m != null) name to m.groupValues[1].toInt() else null
        }.sortedBy { it.second }
        if (slides.isEmpty()) throw IllegalArgumentException("PPTX 里没有幻灯片")
        val sections = mutableListOf<String>()
        for ((name, num) in slides) {
            val rels = HashMap<String, String>()
            zip["ppt/slides/_rels/slide$num.xml.rels"]?.let { decodeBuffer(it) }?.let { rx ->
                for (m in regexAll(Regex("<Relationship\\b([^>]*)/?>", RegexOption.IGNORE_CASE), rx)) {
                    val id = Regex("\\bId\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(2)
                    val target = Regex("\\bTarget\\s*=\\s*([\"'])([^\"']+)\\1", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(2)
                    if (id != null && target != null) rels[id] = target
                }
            }
            val xml = decodeBuffer(zip[name] ?: continue)
            val lines = mutableListOf<String>()
            for (pm in regexAll(Regex("<a:p\\b[^>]*>([\\s\\S]*?)</a:p>", RegexOption.IGNORE_CASE), xml)) {
                val text = StringBuilder()
                for (tm in regexAll(Regex("<a:t(?:\\s[^>]*)?>([\\s\\S]*?)</a:t>", RegexOption.IGNORE_CASE), pm.groupValues[1])) {
                    text.append(tm.groupValues[1])
                }
                val t = xmlText(text.toString())
                if (t.isEmpty()) continue
                val isTitle = Regex("\\bp:ph\\b[^>]*\\btype\\s*=\\s*[\"'](?:title|ctrTitle)[\"']", RegexOption.IGNORE_CASE)
                    .containsMatchIn(pm.value)
                if (isTitle) lines.add("<h2>${escapeHtml(t)}</h2>") else lines.add("<p>${escapeHtml(t)}</p>")
            }
            for (im in regexAll(Regex("<a:blip\\b[^>]*\\br:embed\\s*=\\s*([\"'])([^\"']+)\\1[^>]*>", RegexOption.IGNORE_CASE), xml)) {
                val target = rels[im.groupValues[2]]
                val uri = if (target != null) zipAssetToDataUri(zip, "ppt/slides", target) else null
                if (uri != null) lines.add("<p><img src=\"$uri\" alt=\"图片\"></p>")
            }
            sections.add("<section class=\"pptx-slide\"><h3>第 $num 页</h3>${lines.joinToString("")}</section>")
            if (sections.joinToString("").length > MAX_HTML_CHARS) break
        }
        return Result(
            clampHtml(sections.joinToString("\n")),
            filename.substringBeforeLast('.').ifEmpty { "PowerPoint 演示文稿" }
        )
    }

    // ---------------- RTF ----------------
    private fun rtfToHtml(source: ByteArray): String {
        var s = decodeBuffer(source, "GBK")
        s = Regex("\\\\u(-?\\d+)\\??").replace(s) { m ->
            var cp = m.groupValues[1].toIntOrNull() ?: 0
            if (cp < 0) cp += 65536
            safeChar(cp)
        }
        s = s.replace(Regex("\\\\par[d]?(?=\\s|\\\\)"), "\n")
            .replace(Regex("\\\\line\\b"), "\n")
            .replace(Regex("\\\\tab\\b"), "    ")
        s = s.replace(Regex("\\{\\\\b\\s+([^}]*)\\}"), "\u0001$1\u0002")
            .replace(Regex("\\{\\\\i\\s+([^}]*)\\}"), "\u0003$1\u0004")
            .replace(Regex("\\{\\\\ul\\s+([^}]*)\\}"), "\u0005$1\u0006")
        s = s.replace(Regex("\\{\\\\\\*(?:\\\\|[^}]*)*\\}\\.?"), "")
            .replace(Regex("\\{\\\\fonttbl[\\s\\S]*?\\}\\}", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\{\\\\(?:colortbl|stylesheet|info|generator|creator|title|subject|keywords)\\b[\\s\\S]*?\\}", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\\\[a-zA-Z]+-?\\d*/?\\s?"), "")
            .replace(Regex("[{}]"), "")
        val out = StringBuilder()
        for (line in s.split('\n')) {
            val l = line.trimEnd()
            if (l.isEmpty()) continue
            var h = escapeHtml(l)
                .replace("\u0001", "<strong>").replace("\u0002", "</strong>")
                .replace("\u0003", "<em>").replace("\u0004", "</em>")
                .replace("\u0005", "<u>").replace("\u0006", "</u>")
            out.append("<p>$h</p>")
        }
        return clampHtml(out.toString())
    }

    // ---------------- CSV ----------------
    private fun parseCsv(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (quoted) {
                if (ch == '"' && i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ }
                else if (ch == '"') quoted = false
                else field.append(ch)
            } else {
                when (ch) {
                    '"' -> if (field.isEmpty()) quoted = true else field.append(ch)
                    ',' -> { row.add(field.toString()); field.setLength(0) }
                    '\n' -> { row.add(field.toString()); field.setLength(0); rows.add(row); row = mutableListOf() }
                    '\r' -> {}
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString()); rows.add(row)
        }
        return rows
    }

    private fun convertCsv(source: ByteArray, filename: String): String {
        val text = decodeBuffer(source, "GBK")
        val rows = parseCsv(text)
        val visible = rows.take(MAX_TABLE_ROWS)
        val body = visible.joinToString("") { r ->
            "<tr>" + r.take(MAX_TABLE_COLS).joinToString("") { "<td>${escapeHtml(it)}</td>" } + "</tr>"
        }
        val trunc = if (rows.size > visible.size) "<p class=\"doc-truncated\">（行数超过 $MAX_TABLE_ROWS，已截断）</p>" else ""
        return clampHtml("<table>$body</table>$trunc")
    }

    // ---------------- MOBI / AZW ----------------
    private fun palmDocDecompress(compressed: ByteArray, maxOutput: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < compressed.size && out.size() < maxOutput) {
            val b = compressed[pos++].toInt() and 0xFF
            when {
                b == 0x00 -> out.write(0x00)
                b <= 0x08 -> {
                    val copyLen = minOf(b, compressed.size - pos)
                    for (i in 0 until copyLen) out.write(compressed[pos++].toInt() and 0xFF)
                }
                b <= 0x7F -> out.write(b)
                b <= 0xBF -> {
                    if (pos >= compressed.size) break
                    val b2 = compressed[pos++].toInt() and 0xFF
                    val pair = (b shl 8) or b2
                    val distance = (pair shr 3) and 0x7FF
                    val copyLen = (pair and 0x07) + 3
                    val arr = out.toByteArray()
                    var src = arr.size - distance
                    for (j in 0 until copyLen) {
                        val byte = when {
                            src < 0 -> 0x20
                            src >= arr.size -> if (arr.isNotEmpty()) arr[arr.size - 1] else 0x20
                            else -> arr[src]
                        }
                        out.write(byte.toInt() and 0xFF)
                        src++
                    }
                }
                else -> { out.write(0x20); out.write(b xor 0x80) }
            }
        }
        val bytes = out.toByteArray()
        return if (bytes.size > maxOutput) bytes.copyOf(maxOutput) else bytes
    }

    private fun readBigU32(buf: ByteArray, off: Int): Long {
        if (off + 4 > buf.size) return 0L
        return (((buf[off].toLong() and 0xFF) shl 24) or ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or (buf[off + 3].toLong() and 0xFF))
    }

    private fun u16be(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun decompressMobi(buf: ByteArray): String {
        if (buf.size < 78) throw IllegalArgumentException("MOBI 文件过小")
        val numRecords = u16be(buf, 76)
        if (numRecords < 2) throw IllegalArgumentException("MOBI 记录数过少")
        val offsets = LongArray(numRecords)
        for (i in 0 until numRecords) {
            val off = readBigU32(buf, 78 + i * 8)
            if (off >= buf.size) throw IllegalArgumentException("MOBI 记录偏移越界（第 $i 项）")
            if (i > 0 && off < offsets[i - 1]) throw IllegalArgumentException("MOBI 记录偏移非单调")
            offsets[i] = off
        }
        val r0Start = offsets[0].toInt()
        val r0End = minOf(offsets[1].toInt(), buf.size)
        val r0 = buf.copyOfRange(r0Start, r0End)
        if (r0.size < 16) throw IllegalArgumentException("MOBI PalmDOC 头部过短")
        val compression = u16be(r0, 0)
        if (compression != 1 && compression != 2) {
            throw IllegalArgumentException("暂不支持该 MOBI 压缩类型（$compression），HUFFDIC/AZW3 需要专门解码器")
        }
        val textLength = readBigU32(r0, 4)
        var recordCount = u16be(r0, 8)
        val recordSize = u16be(r0, 10).let { if (it == 0) 4096 else it }
        if (recordCount > numRecords - 1) recordCount = numRecords - 1
        if (recordCount < 1) throw IllegalArgumentException("MOBI 文本记录数为 0")
        val all = ByteArrayOutputStream()
        for (i in 1..recordCount) {
            val start = offsets[i].toInt()
            val end = if (i + 1 < numRecords) offsets[i + 1].toInt() else buf.size
            if (end <= start) continue
            val rec = buf.copyOfRange(start, minOf(end, buf.size))
            val chunk = if (compression == 2) palmDocDecompress(rec, recordSize)
            else rec.copyOf(minOf(rec.size, recordSize))
            all.write(chunk)
        }
        var bytes = all.toByteArray()
        if (textLength > 0 && textLength <= bytes.size) bytes = bytes.copyOf(textLength.toInt())
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return runCatching { String(bytes, Charset.forName("windows-1252")) }.getOrDefault(String(bytes, Charsets.ISO_8859_1))
    }

    private fun convertMobi(source: ByteArray, filename: String): Result {
        val text = decompressMobi(source)
        if (text.isEmpty()) throw IllegalArgumentException("MOBI 没有提取到文本内容")
        val html = sanitizeHtml(text).replace(Regex("<mbp:pagebreak\\b[^>]*/?>", RegexOption.IGNORE_CASE), "<hr>")
        val body = if (html.isNotBlank()) clampHtml(html) else "<pre>${escapeHtml(text.take(MAX_TEXT_CHARS))}</pre>"
        return Result(body, filename.substringBeforeLast('.').ifEmpty { "MOBI 电子书" })
    }
}
