package com.chinai3.android.fs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Office 文档的**结构化**读写与编辑.
 *
 * 为什么需要它：`writeFile` 只能"整篇重写"，生成的 docx 一行一段、没有任何层次；
 * 想改一个单元格、加一页幻灯片，就只能把全文再写一遍——那不是编辑文档，是按模板重生成。
 *
 * 这里提供两层：
 *  - `read(...)`：按文档结构读出（docx 段落 / xlsx 单元格 / pptx 每页），比纯文本更有用；
 *  - `edit(...)`：对**已有文件**做增量操作（追加段落 / 改单元格 / 加幻灯片）。
 *
 * 实现上直接操作 OOXML 的 zip 部件，不引入第三方库：
 *  - docx：往 `word/document.xml` 的 `</w:body>` 前插 `<w:p>`；
 *  - xlsx：解析 `sheet1.xml`（含 sharedStrings），改完重写这张表；
 *  - pptx：复用 `OfficeFiles.addSlides`，保留已有页面、只在末尾追加。
 */
object DocumentModel {

    private val json = Json { ignoreUnknownKeys = true }

    fun supports(ext: String): Boolean = ext in setOf("docx", "xlsx", "pptx")

    // ------------------------------------------------------------------ read

    fun read(bytes: ByteArray, ext: String): String = when (ext) {
        "docx" -> readDocx(bytes)
        "xlsx" -> readXlsx(bytes)
        "pptx" -> readPptx(bytes)
        else -> "ERROR: 不支持的文档类型 .$ext"
    }

    private fun readDocx(bytes: ByteArray): String {
        val parts = unzip(bytes)
        val doc = parts["word/document.xml"]?.toString(Charsets.UTF_8)
            ?: return "ERROR: 这不是有效的 docx（缺 word/document.xml）"
        val lines = ArrayList<String>()
        Regex("<w:p[ >].*?</w:p>", RegexOption.DOT_MATCHES_ALL).findAll(doc).forEach { p ->
            val texts = Regex("<w:t[^>]*>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)
                .findAll(p.value).joinToString("") { unxml(it.groupValues[1]) }
            val heading = p.value.contains("<w:b/>")
            val style = when {
                p.value.contains("w:val=\"40\"") -> "[H1] "
                p.value.contains("w:val=\"32\"") -> "[H2] "
                heading -> "[B] "
                else -> ""
            }
            lines.add(style + texts)
        }
        if (lines.isEmpty()) return "（空文档）"
        return lines.joinToString("\n").trim()
    }

    private fun readXlsx(bytes: ByteArray): String {
        val parts = unzip(bytes)
        val shared = ArrayList<String>()
        parts["xl/sharedStrings.xml"]?.toString(Charsets.UTF_8)?.let { sst ->
            Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(sst).forEach { si ->
                shared.add(
                    Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
                        .findAll(si.groupValues[1]).joinToString("") { unxml(it.groupValues[1]) },
                )
            }
        }
        val sheet = pickSheet(parts) ?: return "ERROR: 找不到工作表"
        val rows = ArrayList<String>()
        Regex("<row[^>]*r=\"(\\d+)\"[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
            .findAll(sheet).forEach { row ->
                val cells = ArrayList<String>()
                Regex("<c[^>]*r=\"([A-Z]+\\d+)\"([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(row.groupValues[2]).forEach { c ->
                        val ref = c.groupValues[1]
                        val attrs = c.groupValues[2]
                        val body = c.groupValues[3]
                        val v = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
                            .find(body)?.groupValues?.get(1)
                        val inline = Regex("<is>.*?<t[^>]*>(.*?)</t>.*?</is>", RegexOption.DOT_MATCHES_ALL)
                            .find(body)?.groupValues?.get(1)
                        val value = when {
                            inline != null -> unxml(inline)
                            v == null -> ""
                            attrs.contains("t=\"s\"") -> shared.getOrNull(v.toIntOrNull() ?: -1).orEmpty()
                            else -> v
                        }
                        if (value.isNotBlank()) cells.add("$ref: $value")
                    }
                if (cells.isNotEmpty()) rows.add("第${row.groupValues[1]}行  " + cells.joinToString("  |  "))
            }
        return if (rows.isEmpty()) "（空表格）" else rows.joinToString("\n")
    }

    private fun readPptx(bytes: ByteArray): String {
        val parts = unzip(bytes)
        val slides = parts.keys
            .mapNotNull { k -> Regex("ppt/slides/slide(\\d+)\\.xml").find(k)?.groupValues?.get(1)?.toInt() }
            .sorted()
        if (slides.isEmpty()) return "（没有幻灯片）"
        return slides.joinToString("\n\n") { n ->
            val xml = parts["ppt/slides/slide$n.xml"]?.toString(Charsets.UTF_8).orEmpty()
            val texts = Regex("<a:t[^>]*>(.*?)</a:t>", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml).map { unxml(it.groupValues[1]) }.toList()
            val title = texts.firstOrNull().orEmpty()
            val body = texts.drop(1).joinToString("\n  ")
            "第${n}页：$title" + if (body.isBlank()) "" else "\n  $body"
        }
    }

    // ------------------------------------------------------------------ edit

    /**
     * @param opsJson JSON 数组，每项一个操作：
     *  - `{"paragraph": {"text": "...", "style": "h1|h2|h3|bullet|normal"}}`（docx，追加）
     *  - `{"cell": {"sheet": "Sheet1", "ref": "B2", "value": "42"}}`（xlsx，改单元格）
     *  - `{"slide": {"title": "...", "bullets": ["a", "b"]}}`（pptx，末尾加一页）
     * @return (新文件字节, 结果说明)
     */
    fun edit(bytes: ByteArray, ext: String, opsJson: String): Pair<ByteArray, String> {
        val ops = runCatching { json.parseToJsonElement(opsJson).jsonArray }.getOrNull()
            ?: return bytes to "ERROR: ops 必须是 JSON 数组"

        return when (ext) {
            "docx" -> editDocx(bytes, ops)
            "xlsx" -> editXlsx(bytes, ops)
            "pptx" -> editPptx(bytes, ops)
            else -> bytes to "ERROR: 不支持的文档类型 .$ext"
        }
    }

    private fun editDocx(bytes: ByteArray, ops: JsonArray): Pair<ByteArray, String> {
        val parts = unzip(bytes)
        val doc = parts["word/document.xml"]?.toString(Charsets.UTF_8)
            ?: return bytes to "ERROR: 这不是有效的 docx"

        var added = 0
        val sb = StringBuilder()
        for (op in ops) {
            val p = runCatching { op.jsonObject["paragraph"]?.jsonObject }.getOrNull() ?: continue
            val text = p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (text.isBlank()) continue
            val style = p["style"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            val (rPr, prefix) = when (style) {
                "h1" -> "<w:rPr><w:b/><w:sz w:val=\"40\"/></w:rPr>" to ""
                "h2" -> "<w:rPr><w:b/><w:sz w:val=\"32\"/></w:rPr>" to ""
                "h3" -> "<w:rPr><w:b/><w:sz w:val=\"28\"/></w:rPr>" to ""
                "bullet" -> "" to "• "
                else -> "" to ""
            }
            sb.append("<w:p><w:r>").append(rPr)
                .append("<w:t xml:space=\"preserve\">").append(xml(prefix + text)).append("</w:t>")
                .append("</w:r></w:p>")
            added++
        }
        if (added == 0) return bytes to "没有可执行的操作（docx 支持 paragraph）"

        val newDoc = doc.replace("</w:body>", sb.toString() + "</w:body>")
        parts["word/document.xml"] = newDoc.toByteArray()
        return zip(parts) to "已在末尾追加 $added 个段落"
    }

    private fun editXlsx(bytes: ByteArray, ops: JsonArray): Pair<ByteArray, String> {
        val parts = unzip(bytes)
        val sheetPath = sheetPath(parts) ?: return bytes to "ERROR: 找不到工作表"
        val sheet = parts[sheetPath]?.toString(Charsets.UTF_8)
            ?: return bytes to "ERROR: 工作表读不出来"

        // 先把现有内容读成 (ref -> value)，改完整体重写——比在 XML 里做插入简单可靠。
        val cells = LinkedHashMap<String, String>()
        Regex("<c[^>]*r=\"([A-Z]+\\d+)\"([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
            .findAll(sheet).forEach { m ->
                val v = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
                    .find(m.groupValues[3])?.groupValues?.get(1)
                val inline = Regex("<is>.*?<t[^>]*>(.*?)</t>.*?</is>", RegexOption.DOT_MATCHES_ALL)
                    .find(m.groupValues[3])?.groupValues?.get(1)
                cells[m.groupValues[1]] = when {
                    inline != null -> unxml(inline)
                    v == null -> ""
                    else -> v
                }
            }

        var changed = 0
        for (op in ops) {
            val c = runCatching { op.jsonObject["cell"]?.jsonObject }.getOrNull() ?: continue
            val ref = c["ref"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: continue
            if (!Regex("[A-Z]+\\d+").matches(ref)) continue
            cells[ref] = c["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
            changed++
        }
        if (changed == 0) return bytes to "没有可执行的操作（xlsx 支持 cell）"

        // 按行分组重写
        val byRow = cells.entries.groupBy { it.key.dropWhile { it.isLetter() }.toInt() }
        val sb = StringBuilder()
        byRow.toSortedMap().forEach { (row, list) ->
            sb.append("<row r=\"$row\">")
            list.sortedBy { it.key.dropLastWhile { ch -> ch.isDigit() } }.forEach { (ref, value) ->
                if (value.isBlank()) return@forEach
                val numeric = value.toDoubleOrNull() != null
                if (numeric) {
                    sb.append("<c r=\"$ref\"><v>$value</v></c>")
                } else {
                    sb.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                        .append(xml(value)).append("</t></is></c>")
                }
            }
            sb.append("</row>")
        }
        val newSheet = """<?xml version="1.0" encoding="UTF-8"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""" +
            sb + "</sheetData></worksheet>"
        parts[sheetPath] = newSheet.toByteArray()
        return zip(parts) to "已更新 $changed 个单元格"
    }

    private fun editPptx(bytes: ByteArray, ops: JsonArray): Pair<ByteArray, String> {
        val sections = ArrayList<Pair<String, List<String>>>()
        for (op in ops) {
            val s = runCatching { op.jsonObject["slide"]?.jsonObject }.getOrNull() ?: continue
            val title = s["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "新页面" }
            val bullets = runCatching {
                s["bullets"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
            }.getOrNull().orEmpty()
            sections.add(title to bullets)
        }
        if (sections.isEmpty()) return bytes to "没有可执行的操作（pptx 支持 slide）"
        return OfficeFiles.addSlides(bytes, sections) to "已追加 ${sections.size} 页幻灯片"
    }

    // ---------------------------------------------------------------- helpers

    private fun pickSheet(parts: Map<String, ByteArray>): String? =
        parts["xl/worksheets/sheet1.xml"]?.toString(Charsets.UTF_8)

    private fun sheetPath(parts: Map<String, ByteArray>): String? =
        parts.keys.firstOrNull { it == "xl/worksheets/sheet1.xml" }

    private fun xml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun unxml(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&amp;", "&")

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
