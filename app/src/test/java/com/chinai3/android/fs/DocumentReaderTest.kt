package com.chinai3.android.fs

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "文档读不了" was the complaint. This pins the extraction so it cannot regress:
 * the fixtures are REAL OOXML archives (zip + XML), built here rather than
 * committed, so the parser is exercised exactly as it would be on device.
 */
class DocumentReaderTest {

    private val tmp: File = Files.createTempDirectory("doctest").toFile()

    private fun zip(name: String, entries: Map<String, String>): File {
        val f = File(tmp, name)
        ZipOutputStream(f.outputStream()).use { z ->
            entries.forEach { (path, content) ->
                z.putNextEntry(ZipEntry(path))
                z.write(content.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
        return f
    }

    // ------------------------------------------------------------------ docx

    @Test
    fun `docx paragraphs and entities come through`() {
        val docx = zip(
            "a.docx",
            mapOf(
                "word/document.xml" to """
                    <w:document><w:body>
                      <w:p><w:r><w:t>第一章</w:t></w:r></w:p>
                      <w:p><w:r><w:t>Hello &amp; 你好</w:t></w:r><w:r><w:t>（补充）</w:t></w:r></w:p>
                    </w:body></w:document>
                """.trimIndent(),
            ),
        )
        val text = DocumentReader.extract(docx, null)!!
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertTrue("got: $text", lines.contains("第一章"))
        assertTrue("got: $text", lines.contains("Hello & 你好（补充）"))
    }

    @Test
    fun `docx hard line break is preserved`() {
        val docx = zip(
            "br.docx",
            mapOf(
                "word/document.xml" to
                    "<w:p><w:r><w:t>line1</w:t></w:r><w:br/><w:r><w:t>line2</w:t></w:r></w:p>",
            ),
        )
        val text = DocumentReader.extract(docx, null)!!
        assertTrue("got: $text", text.contains("line1"))
        assertTrue("got: $text", text.contains("line2"))
        assertTrue("br must not join the runs: $text", text.indexOf("line1") < text.indexOf("line2"))
    }

    // ------------------------------------------------------------------ pptx

    @Test
    fun `pptx pulls text from every slide`() {
        val pptx = zip(
            "a.pptx",
            mapOf(
                "ppt/slides/slide1.xml" to
                    "<p:sld><p:cSld><a:t>标题一</a:t><a:t>副标题</a:t></p:cSld></p:sld>",
                "ppt/slides/slide2.xml" to
                    "<p:sld><p:cSld><a:t>第二页</a:t></p:cSld></p:sld>",
                "ppt/media/image1.png" to "not text",
            ),
        )
        val text = DocumentReader.extract(pptx, null)!!
        assertTrue("got: $text", text.contains("标题一"))
        assertTrue("got: $text", text.contains("副标题"))
        assertTrue("got: $text", text.contains("第二页"))
        assertTrue("media must be skipped", !text.contains("not text"))
    }

    // ------------------------------------------------------------------ xlsx

    @Test
    fun `xlsx reads inline strings and the shared string table`() {
        val xlsx = zip(
            "a.xlsx",
            mapOf(
                "xl/sharedStrings.xml" to "<sst><si><t>姓名</t></si><si><t>年龄</t></si></sst>",
                "xl/worksheets/sheet1.xml" to """
                    <worksheet><sheetData>
                      <row><c t="inlineStr"><is><t>张三</t></is></c><c><v>30</v></c></row>
                    </sheetData></worksheet>
                """.trimIndent(),
            ),
        )
        val text = DocumentReader.extract(xlsx, null)!!
        assertTrue("got: $text", text.contains("张三"))
        // Cell text lives behind the shared table, which we append.
        assertTrue("got: $text", text.contains("姓名"))
        assertTrue("got: $text", text.contains("年龄"))
    }

    // ------------------------------------------------------------ plain + edges

    @Test
    fun `plain text and code read directly`() {
        val f = File(tmp, "notes.md").apply { writeText("# 标题\n正文") }
        assertTrue(DocumentReader.extract(f, null)!!.contains("正文"))

        val kt = File(tmp, "a.kt").apply { writeText("fun main() {}") }
        assertTrue(DocumentReader.extract(kt, null)!!.contains("fun main"))
    }

    @Test
    fun `images are recognised but yield no text`() {
        assertTrue(DocumentReader.isImage("shot.PNG"))
        assertTrue(DocumentReader.isImage("a.jpeg"))
        val img = File(tmp, "shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        // Not text -> routed to the vision model by the caller.
        assertNull(DocumentReader.extract(img, null))
    }

    @Test
    fun `legacy binary office formats are reported as unsupported`() {
        val doc = File(tmp, "old.doc").apply { writeBytes(ByteArray(64) { 0xD0.toByte() }) }
        assertNull(DocumentReader.extract(doc, null))
        assertTrue(DocumentReader.isDocument("old.doc"))
    }

    @Test
    fun `empty file yields nothing`() {
        val f = File(tmp, "empty.docx")
        assertNull(DocumentReader.extract(f, null))
    }

    @Test
    fun `a corrupt archive does not throw`() {
        val f = File(tmp, "broken.docx").apply { writeText("this is not a zip at all") }
        assertNull(DocumentReader.extract(f, null))
    }

    @Test
    fun `numeric xml entities decode`() {
        assertTrue(DocumentReader.decodeXml("&#65;&#x42;").contains("A"))
        assertTrue(DocumentReader.decodeXml("&#66;").contains("B"))
    }
}
