package com.chinai3.android.fs

import android.content.Context
import android.util.Log
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Turns a file the user attached into text the model can actually read.
 *
 * Why this exists: `Storage.read()` returns bytes decoded as a String. For a
 * .docx/.pptx/.xlsx/.pdf that is binary noise — which is exactly why "文档读不了".
 *
 * Approach per format:
 *  - plain text / code / csv / json / xml -> read directly
 *  - .docx/.pptx/.xlsx                    -> they ARE zip archives of OOXML; unzip
 *                                            and pull the text runs out. No Apache
 *                                            POI (huge, and Java-17-only APIs).
 *  - .pdf                                 -> pdfbox-android's text stripper
 *  - images                               -> NOT text; report that so the caller
 *                                            routes them to the vision model / OCR
 *  - legacy .doc/.ppt/.xls (OLE2)         -> honestly unsupported
 */
object DocumentReader {

    private const val TAG = "DocumentReader"

    private val TEXT_EXT = setOf(
        "txt", "text", "md", "markdown", "log", "csv", "tsv", "json", "xml", "yaml",
        "yml", "ini", "conf", "cfg", "properties", "srt", "vtt", "html", "htm",
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "sh", "bash", "zsh",
        "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "hxx", "cs", "rs", "go", "rb",
        "php", "sql", "gradle", "toml", "vue", "svelte", "dart", "lua", "pl", "r",
        "swift", "scala", "m", "mm", "asm", "s", "tex", "rst", "adoc", "makefile",
    )

    private val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")

    private val OLE2_EXT = setOf("doc", "ppt", "xls")

    fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun isImage(name: String): Boolean = extOf(name) in IMAGE_EXT

    fun isText(name: String): Boolean = extOf(name) in TEXT_EXT

    fun isDocument(name: String): Boolean {
        val e = extOf(name)
        return e in TEXT_EXT || e in IMAGE_EXT || e in OLE2_EXT ||
            e in setOf("docx", "pptx", "xlsx", "pdf")
    }

    /**
     * @return readable text, or null if the format carries no extractable text.
     */
    fun extract(file: File, ctx: Context?): String? {
        if (!file.isFile || file.length() == 0L) return null
        val name = file.name
        val e = extOf(name)
        return runCatching {
            when {
                e == "docx" -> stripOoxml(entriesOf(file), "word/document.xml")
                e == "pptx" -> stripPptx(entriesOf(file))
                e == "xlsx" -> stripXlsx(entriesOf(file))
                e == "pdf" -> pdfText(file, ctx)
                isText(name) -> file.readText()
                // 未知扩展名兜底：.c/.h、构建脚本、配置等通常也是纯文本。
                looksLikeText(file) -> file.readText()
                else -> null
            }
        }.onFailure { Log.w(TAG, "extract failed for $name", it) }.getOrNull()
    }

    /** 读前 4KB，没有 NUL/大量控制字符才当通用文本。 */
    private fun looksLikeText(file: File): Boolean {
        val b = runCatching {
            if (file.length() <= 0) return false
            val n = minOf(file.length(), 4096L).toInt()
            ByteArray(n).also { file.inputStream().use { s -> s.read(it) } }
        }.getOrNull() ?: return false
        if (b.any { it == 0.toByte() }) return false
        val t = String(b, Charsets.UTF_8)
        val bad = t.count { it == '\uFFFD' || it.code < 9 || (it.code in 14..31) }
        return bad * 20 <= t.length
    }

    // ------------------------------------------------------------------ OOXML

    private fun entriesOf(file: File): Map<String, String> {
        val out = HashMap<String, String>()
        ZipInputStream(file.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val n = entry.name
                // Only the parts that hold text; skip media, styles, etc.
                if (!entry.isDirectory && isTextPart(n)) {
                    out[n] = zip.readBytes().toString(Charsets.UTF_8)
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return out
    }

    private fun isTextPart(n: String): Boolean =
        n == "word/document.xml" ||
            n == "xl/sharedStrings.xml" ||
            n.startsWith("xl/worksheets/sheet") ||
            (n.startsWith("ppt/slides/slide") && n.endsWith(".xml")) ||
            n.startsWith("ppt/notesSlides/notesSlide")

    /**
     * `word/document.xml` -> paragraph text.
     *
     * `<w:t>` holds a text run and only ever appears INSIDE `<w:p>` (a paragraph),
     * so splitting on `</w:p>` preserves the line structure, and rewriting the
     * `<w:br/>`/`<w:tab/>` elements as runs keeps hard breaks inside a paragraph.
     * A blind run-collect would join a document into one unreadable line.
     */
    internal fun stripOoxml(parts: Map<String, String>, name: String): String? {
        val xml = parts[name] ?: return null
        val prepared = xml
            .replace(Regex("<w:br\\s*/>"), "<w:t>\n</w:t>")
            .replace(Regex("<w:tab\\s*/>"), "<w:t>\t</w:t>")
        return prepared.split("</w:p>")
            .joinToString("\n") { collectRuns(it, "w:t") }
            .trim()
            .ifBlank { null }
    }

    private fun stripPptx(parts: Map<String, String>): String? {
        val slides = parts.filterKeys { it.startsWith("ppt/slides/slide") }
            .toSortedMap(compareBy<String> { it.length }.thenBy { it })
        if (slides.isEmpty()) return null
        return slides.entries.joinToString("\n") { (name, xml) ->
            "----- ${name.substringAfterLast('/')} -----\n" + collectRuns(xml, "a:t")
        }.trim()
    }

    private fun stripXlsx(parts: Map<String, String>): String? {
        // Text cells only store an index into the shared string table.
        val shared = parts["xl/sharedStrings.xml"]?.let { collectRuns(it, "t") }.orEmpty()

        val sheet = parts.entries
            .filter { it.key.startsWith("xl/worksheets/sheet") }
            .associate { it.key to it.value }
            .toSortedMap()
            .values.firstOrNull() ?: return shared.ifBlank { null }

        val rows = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
            .findAll(sheet)
            .joinToString("\n") { row ->
                Regex("<c[^>]*>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(row.groupValues[1])
                    .joinToString("\t") { cell ->
                        // Only inline strings carry their text; everything else is
                        // an index into sharedStrings, which we append below.
                        Regex("<is>.*?<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
                            .find(cell.groupValues[1])
                            ?.groupValues?.get(1)
                            ?.let { decodeXml(it) }
                            .orEmpty()
                    }
            }
        return (rows + if (shared.isNotBlank()) "\n[共享字符串]\n$shared" else "")
            .trim()
            .ifBlank { null }
    }

    /** Pull `<tag>` text runs, expanding entities and keeping line breaks. */
    internal fun collectRuns(xml: String, tag: String): String {
        val sb = StringBuilder()
        Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).forEach { sb.append(decodeXml(it.groupValues[1])) }
        return sb.toString()
    }

    internal fun decodeXml(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&amp;", "&")
        .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value }
        .replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }

    // -------------------------------------------------------------------- PDF

    private fun pdfText(file: File, ctx: Context?): String? {
        if (ctx == null) return null
        return runCatching {
            com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx)
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                com.tom_roush.pdfbox.text.PDFTextStripper().getText(doc)
            }
        }.onFailure { Log.w(TAG, "pdf extract failed", it) }.getOrNull()
    }
}
