package com.chinai3.android.fs

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.chinai3.android.R
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 生成真正的 Office 文件（不是把文本改名）.
 *
 *  - **.docx / .xlsx**：直接拼最小 OOXML 包——这两类结构简单，手写比引依赖更可控，
 *    而且生成出来的文件用 Word/Excel/WPS 都能打开（用 python-docx / openpyxl 验证过）。
 *  - **.pptx**：OOXML 的母版/版式/主题那一套太多，手写容易产出打不开的文件。
 *    所以内置一个最小模板（res/raw/pptx_template.pptx），运行时替换幻灯片内容、
 *    并按需要复制出多页。
 *
 * 文本 → 结构的约定（模型很容易按这个写）：
 *  - docx：一行一段，空行是空段落；
 *  - xlsx：一行一表；优先按 Tab 分列，其次逗号，再次竖线；
 *  - pptx：`# 标题` 或 `---` 开始新的一页，其余是正文。
 */
object OfficeFiles {

    fun build(
        ctx: Context?,
        ext: String,
        content: String,
        /** 测试用：直接给模板字节，避开 Context。 */
        template: ByteArray? = null,
    ): ByteArray? = runCatching {
        when (ext) {
            "docx" -> docx(unwrapJsonText(content))
            "xlsx" -> xlsx(content)
            "pptx" -> {
                val tpl = template ?: ctx?.resources?.openRawResource(R.raw.pptx_template)?.use { it.readBytes() }
                tpl?.let { pptx(it, content) }
            }
            else -> null
        }
    }.getOrNull()

    // ------------------------------------------------------------------ docx

    private const val DOC_CT = """<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

    private const val DOC_RELS = """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

    private fun docx(content: String): ByteArray {
        val body = StringBuilder()
        content.replace("\r\n", "\n").split('\n').forEach { raw ->
            val line = stripMarkers(raw)
            if (line.isBlank()) {
                body.append("<w:p/>")
            } else {
                val bold = raw.trimStart().startsWith("#")
                val rPr = if (bold) "<w:rPr><w:b/></w:rPr>" else ""
                body.append("<w:p><w:r>").append(rPr)
                    .append("<w:t xml:space=\"preserve\">").append(xml(line)).append("</w:t>")
                    .append("</w:r></w:p>")
            }
        }
        val doc = """<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""" +
            body + """<w:sectPr/></w:body></w:document>"""
        return zip(
            linkedMapOf(
                "[Content_Types].xml" to DOC_CT.toByteArray(),
                "_rels/.rels" to DOC_RELS.toByteArray(),
                "word/document.xml" to doc.toByteArray(),
            ),
        )
    }

    // ------------------------------------------------------------------ xlsx

    private const val XLS_CT = """<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>"""

    private const val XLS_RELS = """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

    private const val XLS_WB = """<?xml version="1.0" encoding="UTF-8"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>"""

    private const val XLS_WB_RELS = """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>"""

    private fun xlsx(content: String): ByteArray {
        val rows = StringBuilder()
        content.replace("\r\n", "\n").split('\n')
            .filter { it.isNotBlank() }
            .forEachIndexed { r, line ->
                val cells = splitRow(line)
                rows.append("<row r=\"${r + 1}\">")
                cells.forEachIndexed { c, cell ->
                    val ref = columnName(c) + (r + 1)
                    rows.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                        .append(xml(cell)).append("</t></is></c>")
                }
                rows.append("</row>")
            }
        val sheet = """<?xml version="1.0" encoding="UTF-8"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""" +
            rows + "</sheetData></worksheet>"
        return zip(
            linkedMapOf(
                "[Content_Types].xml" to XLS_CT.toByteArray(),
                "_rels/.rels" to XLS_RELS.toByteArray(),
                "xl/workbook.xml" to XLS_WB.toByteArray(),
                "xl/_rels/workbook.xml.rels" to XLS_WB_RELS.toByteArray(),
                "xl/worksheets/sheet1.xml" to sheet.toByteArray(),
            ),
        )
    }

    private fun splitRow(line: String): List<String> = when {
        line.contains('\t') -> line.split('\t')
        line.contains('|') -> line.split('|').map { it.trim() }
        line.contains(',') -> line.split(',')
        else -> listOf(line)
    }

    private fun columnName(index: Int): String {
        var i = index
        val sb = StringBuilder()
        while (true) {
            sb.insert(0, ('A' + (i % 26)))
            i = i / 26 - 1
            if (i < 0) break
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ pptx

    private fun pptx(template: ByteArray, content: String): ByteArray {
        val entries = unzip(template)
        // 旧的幻灯片部件删掉，后面按数量重建
        entries.keys.filter { it.startsWith("ppt/slides/slide") }.forEach { entries.remove(it) }
        return addSlidesTo(entries, splitSlides(content))
    }

    /**
     * 用**自定义模板/主题**生成整套 PPT.
     *
     * spec（JSON）：
     * ```
     * {
     *   "template": "/路径/底板.pptx",              // 可选：用某个现成文件当底板
     *   "theme": {"bg":"0F1720","title":"FFFFFF","body":"C9D1D9",
     *             "title_size":40,"body_size":20,"font":"Microsoft YaHei"},
     *   "slides":[{"title":"封面","layout":"title"},
     *             {"title":"要点","bullets":["甲","乙"],"layout":"bullets"}]
     * }
     * ```
     * 颜色写明暗由模型决定——这就是"AI 自己设计模板"：底色、标题/正文字号与颜色、
     * 每页版式（title / bullets / section）都在 spec 里。
     */
    fun pptxFromSpec(template: ByteArray, specJson: String): ByteArray? = runCatching {
        val root = Json.parseToJsonElement(specJson).jsonObject
        val theme = root["theme"]?.jsonObject
        val bg = color(theme, "bg", "0F1720")
        val titleColor = color(theme, "title", "FFFFFF")
        val bodyColor = color(theme, "body", "C9D1D9")
        val titleSize = theme?.get("title_size")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 40
        val bodySize = theme?.get("body_size")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 20
        val font = theme?.get("font")?.jsonPrimitive?.contentOrNull ?: "Microsoft YaHei"

        val slides = root["slides"]?.jsonArray ?: return null
        val sections = slides.mapNotNull { el ->
            val o = el.jsonObject
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { " " }
            val layout = o["layout"]?.jsonPrimitive?.contentOrNull ?: "bullets"
            val bullets = runCatching {
                o["bullets"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
            }.getOrNull().orEmpty()
            SlideSpec(title, bullets, layout, bg, titleColor, bodyColor, titleSize, bodySize, font)
        }
        if (sections.isEmpty()) return null
        addStyledSlides(template, sections)
    }.getOrNull()

    private data class SlideSpec(
        val title: String,
        val bullets: List<String>,
        val layout: String,
        val bg: String,
        val titleColor: String,
        val bodyColor: String,
        val titleSize: Int,
        val bodySize: Int,
        val font: String,
    )

    private fun color(theme: kotlinx.serialization.json.JsonObject?, key: String, def: String): String =
        theme?.get(key)?.jsonPrimitive?.contentOrNull?.trim()?.trimStart('#')
            ?.takeIf { it.length == 6 } ?: def

    private fun addStyledSlides(template: ByteArray, specs: List<SlideSpec>): ByteArray {
        val entries = unzip(template)
        entries.keys.filter { it.startsWith("ppt/slides/slide") }.forEach { entries.remove(it) }
        val total = specs.size

        entries["ppt/presentation.xml"] = patchPresentation(entries["ppt/presentation.xml"], total)
        entries["ppt/_rels/presentation.xml.rels"] =
            patchPresentationRels(entries["ppt/_rels/presentation.xml.rels"], total)
        entries["[Content_Types].xml"] = patchTypes(entries["[Content_Types].xml"], total)

        specs.forEachIndexed { i, spec ->
            entries["ppt/slides/slide${i + 1}.xml"] = styledSlide(spec).toByteArray()
            entries["ppt/slides/_rels/slide${i + 1}.xml.rels"] = SLIDE_RELS.toByteArray()
        }
        return zip(entries)
    }

    private fun styledSlide(s: SlideSpec): String {
        val bigTitle = when (s.layout) {
            "title", "section" -> (s.titleSize + 12) * 100
            else -> s.titleSize * 100
        }
        fun run(text: String, size: Int, color: String, bold: Boolean): String =
            "<a:r><a:rPr lang=\"zh-CN\" sz=\"$size\" b=\"${if (bold) 1 else 0}\">" +
                "<a:solidFill><a:srgbClr val=\"$color\"/></a:solidFill>" +
                "<a:latin typeface=\"${xml(s.font)}\"/><a:ea typeface=\"${xml(s.font)}\"/>" +
                "</a:rPr><a:t>${xml(text)}</a:t></a:r>"

        val titleParas = "<a:p><a:pPr algn=\"${if (s.layout == "title" || s.layout == "section") "ctr" else "l"}\"/>" +
            run(s.title, bigTitle, s.titleColor, true) + "</a:p>"

        val bodyParas = when (s.layout) {
            "title" -> "<a:p><a:endParaRPr/></a:p>"
            "section" -> if (s.bullets.isEmpty()) "<a:p><a:endParaRPr/></a:p>"
            else "<a:p><a:pPr algn=\"ctr\"/>${run(s.bullets.first(), s.bodySize * 100, s.bodyColor, false)}</a:p>"
            else -> if (s.bullets.isEmpty()) "<a:p><a:endParaRPr/></a:p>"
            else s.bullets.joinToString("") { b ->
                "<a:p><a:pPr marL=\"285750\" indent=\"-285750\"><a:buFont typeface=\"Arial\"/><a:buChar char=\"•\"/></a:pPr>" +
                    run(b, s.bodySize * 100, s.bodyColor, false) + "</a:p>"
            }
        }

        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="${s.bg}"/></a:solidFill><a:effectLst/></p:bgPr></p:bg><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/><p:sp><p:nvSpPr><p:cNvPr id="2" name="Title 1"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/>$titleParas</p:txBody></p:sp><p:sp><p:nvSpPr><p:cNvPr id="3" name="Content Placeholder 2"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph idx="1"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/>$bodyParas</p:txBody></p:sp></p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"""
    }

    /** 在**已有**的 pptx 末尾追加幻灯片（编辑用）。已有页面原样保留。 */
    fun addSlides(existing: ByteArray, sections: List<Pair<String, List<String>>>): ByteArray =
        addSlidesTo(unzip(existing), sections)

    private fun addSlidesTo(
        entries: LinkedHashMap<String, ByteArray>,
        sections: List<Pair<String, List<String>>>,
    ): ByteArray {
        val existingCount = entries.keys
            .mapNotNull { k ->
                Regex("ppt/slides/slide(\\d+)\\.xml$").find(k)?.groupValues?.get(1)?.toInt()
            }
            .maxOrNull() ?: 0
        val total = existingCount + sections.size

        entries["ppt/presentation.xml"] = patchPresentation(entries["ppt/presentation.xml"], total)
        entries["ppt/_rels/presentation.xml.rels"] =
            patchPresentationRels(entries["ppt/_rels/presentation.xml.rels"], total)
        entries["[Content_Types].xml"] = patchTypes(entries["[Content_Types].xml"], total)

        sections.forEachIndexed { i, (title, body) ->
            val n = existingCount + i + 1
            entries["ppt/slides/slide$n.xml"] = slideXml(title, body).toByteArray()
            entries["ppt/slides/_rels/slide$n.xml.rels"] = SLIDE_RELS.toByteArray()
        }
        return zip(entries)
    }

    /** @return [(标题, 正文行)] */
    private fun splitSlides(content: String): List<Pair<String, List<String>>> {
        val out = ArrayList<Pair<String, List<String>>>()
        var title: String? = null
        var body = ArrayList<String>()
        // 当前这一页是否已经"开始了"（决定第一行是标题还是正文）
        var started = false

        fun flush() {
            if (started) out.add((title ?: "内容") to body.toList())
            title = null
            body = ArrayList()
            started = false
        }

        content.replace("\r\n", "\n").split('\n').forEach { raw ->
            val t = raw.trim()
            when {
                // 分隔符 / 新标题：先把上一页收掉，**不要**凭空造一个空页
                t == "---" -> flush()
                t.startsWith("# ") -> {
                    flush()
                    title = t.removePrefix("#").trim().ifBlank { "内容" }
                    started = true
                }
                t.isNotEmpty() -> {
                    if (!started) {
                        // 没有标题标记时，第一行当标题，其余是正文
                        title = stripMarkers(t).ifBlank { "内容" }
                        started = true
                    } else {
                        body.add(stripMarkers(raw))
                    }
                }
            }
        }
        flush()
        return if (out.isEmpty()) listOf("内容" to listOf("")) else out
    }

    private fun slideXml(title: String, body: List<String>): String {
        val titleP = "<a:p><a:r><a:t>${xml(title)}</a:t></a:r></a:p>"
        val bodyP = if (body.isEmpty()) {
            "<a:p><a:endParaRPr/></a:p>"
        } else {
            body.joinToString("") { "<a:p><a:r><a:t>${xml(it)}</a:t></a:r></a:p>" }
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/><p:sp><p:nvSpPr><p:cNvPr id="2" name="Title 1"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/>$titleP</p:txBody></p:sp><p:sp><p:nvSpPr><p:cNvPr id="3" name="Content Placeholder 2"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph idx="1"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/>$bodyP</p:txBody></p:sp></p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"""
    }

    private fun patchPresentation(old: ByteArray?, n: Int): ByteArray {
        val xmlText = old?.toString(Charsets.UTF_8).orEmpty()
        val ids = (0 until n).joinToString("") { i ->
            "<p:sldId id=\"${256 + i}\" r:id=\"rId${7 + i}\"/>"
        }
        val lst = "<p:sldIdLst>$ids</p:sldIdLst>"
        val patched = xmlText.replace(Regex("<p:sldIdLst>.*?</p:sldIdLst>"), lst)
        return (if (patched.contains("<p:sldIdLst>")) patched
        else xmlText.replace("<p:sldSz", "$lst<p:sldSz")).toByteArray()
    }

    private fun patchPresentationRels(old: ByteArray?, n: Int): ByteArray {
        val base = old?.toString(Charsets.UTF_8).orEmpty()
            .replace(Regex("<Relationship[^>]*relationships/slide\"[^>]*/>"), "")
        val extra = (0 until n).joinToString("") { i ->
            "<Relationship Id=\"rId${7 + i}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide\" Target=\"slides/slide${i + 1}.xml\"/>"
        }
        return base.replace("</Relationships>", "$extra</Relationships>").toByteArray()
    }

    private fun patchTypes(old: ByteArray?, n: Int): ByteArray {
        val base = old?.toString(Charsets.UTF_8).orEmpty()
            .replace(Regex("<Override[^>]*/ppt/slides/slide\\d+\\.xml\"[^>]*/>"), "")
        val extra = (0 until n).joinToString("") { i ->
            "<Override PartName=\"/ppt/slides/slide${i + 1}.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>"
        }
        return base.replace("</Types>", "$extra</Types>").toByteArray()
    }

    private const val SLIDE_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout2.xml"/></Relationships>"""

    // ---------------------------------------------------------------- helpers

    private fun stripMarkers(line: String): String = line
        .replace(Regex("^\\s*#{1,6}\\s*"), "")
        .replace(Regex("^\\s*[-*]\\s+"), "• ")
        .replace("**", "")
        .trimEnd()

    /**
     * 模型偶尔会把整篇内容包成 {"text":"..."} 再交给 writeFile。
     * 直接写进 docx 就会变成一段带 \n、** 的原始 JSON。这里只解包这一个
     * 明确的形状；其他 JSON 原样保留，避免误伤用户真的要存的结构化数据。
     */
    private fun unwrapJsonText(content: String): String {
        val t = content.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) return content
        return runCatching {
            val o = org.json.JSONObject(t)
            o.optString("text").takeIf { it.isNotBlank() } ?: content
        }.getOrDefault(content)
    }

    private fun xml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun zip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            entries.forEach { (name, data) ->
                z.putNextEntry(ZipEntry(name))
                z.write(data)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun unzip(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                out[e.name] = z.readBytes()
            }
        }
        return out
    }
}
