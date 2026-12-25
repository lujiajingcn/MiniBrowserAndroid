package com.minibrowser.download

import android.util.Xml
import java.io.StringReader
import java.net.URI
import java.util.Locale
import kotlin.math.ceil

/**
 * DASH MPD 解析（纯逻辑，不依赖 Android 网络/媒体栈）。
 * 支持常见形态：
 *  - BaseURL 单文件（音视频各自一个 mp4）
 *  - SegmentTemplate + $Number$ / $Time$ / $RepresentationID$ / $Bandwidth$（含 SegmentTimeline）
 *  - SegmentList（Initialization + SegmentURL media）
 * 不支持：SegmentBase 索引区间、加密 ContentProtection（由下载阶段报错兜底）。
 */
data class DashRep(
    val id: String,
    val mimeType: String,
    val contentType: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val codecs: String,
    val initUrl: String?,
    val segmentUrls: List<String>,
    val isSingleFile: Boolean = false
)

data class DashManifest(val reps: List<DashRep>)

object DashParser {

    private data class Node(
        val name: String,
        val attrs: Map<String, String>,
        val children: MutableList<Node> = mutableListOf(),
        var text: String = ""
    )

    fun parse(xml: String, mpdUrl: String): DashManifest {
        val root = buildTree(xml)
        val reps = mutableListOf<DashRep>()
        val mpdBase = childText(root, "BaseURL").let { combineUrl("", it, mpdUrl) }
        val mpdDuration = parseIsoDuration(root.attrs["mediaPresentationDuration"] ?: "")
        for (period in root.children.filter { it.name == "Period" }) {
            val periodBase = combineUrl(mpdBase, childText(period, "BaseURL"), mpdUrl)
            val periodDuration = parseIsoDuration(period.attrs["duration"] ?: "").let {
                if (it > 0.0) it else mpdDuration
            }
            for (asNode in period.children.filter { it.name == "AdaptationSet" }) {
                val asBase = combineUrl(periodBase, childText(asNode, "BaseURL"), mpdUrl)
                val asMime = asNode.attrs["mimeType"] ?: ""
                val asType = asNode.attrs["contentType"] ?: mimeToType(asMime)
                for (rep in asNode.children.filter { it.name == "Representation" }) {
                    val repBase = combineUrl(asBase, childText(rep, "BaseURL"), mpdUrl)
                    val mime = rep.attrs["mimeType"] ?: asMime
                    val type = (asType.ifEmpty { rep.attrs["contentType"] ?: "" }).ifEmpty { mimeToType(mime) }
                    if (type != "video" && type != "audio") continue
                    val id = rep.attrs["id"] ?: repBase.substringAfterLast('/').ifEmpty { "rep${reps.size}" }
                    val bandwidth = rep.attrs["bandwidth"]?.toLongOrNull() ?: 0L
                    val width = rep.attrs["width"]?.toIntOrNull() ?: 0
                    val height = rep.attrs["height"]?.toIntOrNull() ?: 0
                    val codecs = rep.attrs["codecs"] ?: asNode.attrs["codecs"] ?: ""
                    val baseForSeg = repBase.ifEmpty { asBase.ifEmpty { periodBase.ifEmpty { mpdUrl } } }
                    val template = rep.children.firstOrNull { it.name == "SegmentTemplate" }
                        ?: asNode.children.firstOrNull { it.name == "SegmentTemplate" }
                    val segList = rep.children.firstOrNull { it.name == "SegmentList" }
                        ?: asNode.children.firstOrNull { it.name == "SegmentList" }
                    val (initUrl, urls, single) = when {
                        template != null -> buildFromTemplate(template, id, bandwidth, baseForSeg, periodDuration, mpdUrl)
                        segList != null -> buildFromList(segList, baseForSeg, mpdUrl)
                        else -> {
                            // 无分段信息：把 BaseURL 当单个媒体文件
                            val file = repBase.ifEmpty { asBase.ifEmpty { periodBase } }
                            Triple(null, if (file.isNotEmpty()) listOf(file) else emptyList(), true)
                        }
                    }
                    if (urls.isEmpty()) continue
                    reps.add(DashRep(id, mime, type, bandwidth, width, height, codecs, initUrl, urls, single))
                }
            }
        }
        return DashManifest(reps)
    }

    private fun mimeToType(mime: String): String = when {
        mime.startsWith("video/") -> "video"
        mime.startsWith("audio/") -> "audio"
        else -> ""
    }

    private fun buildTree(xml: String): Node {
        val parser = Xml.newPullParser()
        parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        val stack = ArrayList<Node>()
        var root: Node? = null
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (event) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    val name = parser.name.substringAfter(':')
                    val attrs = HashMap<String, String>()
                    for (i in 0 until parser.attributeCount) {
                        attrs[parser.getAttributeName(i).substringAfter(':')] = parser.getAttributeValue(i) ?: ""
                    }
                    val node = Node(name, attrs)
                    if (stack.isNotEmpty()) stack.last().children.add(node) else root = node
                    stack.add(node)
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> {
                    if (stack.isNotEmpty()) stack.last().text += parser.text ?: ""
                }
                org.xmlpull.v1.XmlPullParser.END_TAG -> {
                    if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                }
            }
            event = parser.next()
        }
        return root ?: throw IllegalArgumentException("MPD 解析失败：根节点为空")
    }

    private fun childText(node: Node, name: String): String =
        node.children.firstOrNull { it.name == name }?.text?.trim() ?: ""

    private fun combineUrl(base: String, child: String, mpdUrl: String): String {
        val c = child.trim()
        if (c.isEmpty()) return base
        if (Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(c)) return c
        if (base.isEmpty()) return resolve(mpdUrl, c)
        return resolve(base, c)
    }

    private fun resolve(base: String, ref: String): String {
        if (ref.isEmpty()) return base
        if (Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(ref)) return ref
        return try {
            if (base.endsWith("/")) URI(base + ref).toString() else URI(base).resolve(ref).toString()
        } catch (_: Exception) {
            if (base.endsWith("/")) base + ref else base.substringBeforeLast('/') + "/" + ref
        }
    }

    private fun buildFromTemplate(
        tpl: Node,
        repId: String,
        bandwidth: Long,
        base: String,
        totalDurationSec: Double,
        mpdUrl: String
    ): Triple<String?, List<String>, Boolean> {
        val initTpl = tpl.attrs["initialization"]
        val mediaTpl = tpl.attrs["media"] ?: return Triple(null, emptyList(), false)
        val startNumber = tpl.attrs["startNumber"]?.toLongOrNull() ?: 1L
        val timescale = tpl.attrs["timescale"]?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val duration = tpl.attrs["duration"]?.toLongOrNull() ?: 0L
        val initUrl = initTpl?.let { resolve(base, subst(it, repId, bandwidth, null, null)) }
        val urls = mutableListOf<String>()
        val timeline = tpl.children.firstOrNull { it.name == "SegmentTimeline" }
        if (timeline != null) {
            var time = 0L
            var number = startNumber
            for (s in timeline.children.filter { it.name == "S" }) {
                val t = s.attrs["t"]?.toLongOrNull()
                if (t != null) time = t
                val d = s.attrs["d"]?.toLongOrNull() ?: 0L
                if (d <= 0L) continue
                val r = s.attrs["r"]?.toIntOrNull() ?: 0
                val repeat = if (r < 0) 0 else r // r=-1 表示持续到 Period 结束，按时长估算
                val count = if (r < 0) {
                    val remain = ((totalDurationSec * timescale) - time).coerceAtLeast(0.0)
                    ceil(remain / d).toInt().coerceAtLeast(1)
                } else repeat + 1
                for (i in 0 until count) {
                    urls.add(resolve(base, subst(mediaTpl, repId, bandwidth, number, time)))
                    number++
                    time += d
                }
            }
        } else {
            if (duration <= 0L || totalDurationSec <= 0.0) return Triple(initUrl, emptyList(), false)
            val count = ceil(totalDurationSec * timescale / duration).toInt().coerceAtLeast(1)
            for (i in 0 until count) {
                val number = startNumber + i
                val time = i * duration
                urls.add(resolve(base, subst(mediaTpl, repId, bandwidth, number, time)))
            }
        }
        return Triple(initUrl, urls, false)
    }

    private fun buildFromList(list: Node, base: String, mpdUrl: String): Triple<String?, List<String>, Boolean> {
        val init = list.attrs["initialization"] ?: list.children.firstOrNull { it.name == "Initialization" }?.attrs?.get("sourceURL")
        val initUrl = init?.let { resolve(base, it) }
        val urls = mutableListOf<String>()
        for (s in list.children.filter { it.name == "SegmentURL" }) {
            val media = s.attrs["media"] ?: continue
            urls.add(resolve(base, media))
        }
        return Triple(initUrl, urls, false)
    }

    /** 替换模板占位符（支持 $Number%05d$ 之类的格式修饰）。 */
    private fun subst(tpl: String, repId: String, bandwidth: Long, number: Long?, time: Long?): String {
        var s = tpl
        if (number != null) {
            s = Regex("\\\$Number(?:%0?(\\d+)d)?\\\$").replace(s) { m ->
                val width = m.groupValues[1].toIntOrNull()
                if (width != null && width > 0) String.format(Locale.US, "%0${width}d", number) else number.toString()
            }
        }
        if (time != null) {
            s = Regex("\\\$Time(?:%0?(\\d+)d)?\\\$").replace(s) { m ->
                val width = m.groupValues[1].toIntOrNull()
                if (width != null && width > 0) String.format(Locale.US, "%0${width}d", time) else time.toString()
            }
        }
        s = s.replace("\$RepresentationID\$", repId)
        s = s.replace("\$Bandwidth\$", bandwidth.toString())
        s = s.replace("\$\$", "\$")
        return s
    }

    /** ISO-8601 duration（PT1H2M3.5S）→ 秒。 */
    fun parseIsoDuration(s: String): Double {
        if (s.isEmpty()) return 0.0
        val m = Regex("^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?)?$", RegexOption.IGNORE_CASE).find(s.trim()) ?: return 0.0
        val days = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val hours = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val minutes = m.groupValues[3].toDoubleOrNull() ?: 0.0
        val secs = m.groupValues[4].toDoubleOrNull() ?: 0.0
        return days * 86400 + hours * 3600 + minutes * 60 + secs
    }
}
