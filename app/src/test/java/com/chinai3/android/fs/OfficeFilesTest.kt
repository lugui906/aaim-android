package com.chinai3.android.fs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 生成的文件必须是**真的 Office 文件**，不是把文本改个后缀。
 * 这里做结构校验：zip 里该有的部件都在、XML 能解析、内容确实写进去了。
 */
class OfficeFilesTest {

    private fun entries(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) out[e.name] = z.readBytes()
            }
        }
        return out
    }

    private fun assertParses(xml: ByteArray) {
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(xml))
    }

    @Test
    fun `docx is a real package with paragraphs`() {
        val bytes = OfficeFiles.build(null, "docx", "# 标题\n\n第一段\n第二段")!!
        val parts = entries(bytes)
        assertTrue(parts.containsKey("[Content_Types].xml"))
        assertTrue(parts.containsKey("_rels/.rels"))
        assertTrue(parts.containsKey("word/document.xml"))
        assertParses(parts["word/document.xml"]!!)
        val doc = String(parts["word/document.xml"]!!)
        assertTrue(doc.contains("第一段"))
        assertTrue(doc.contains("标题"))
        // 空行要变成空段落，而不是被吞掉
        assertTrue(doc.contains("<w:p/>"))
    }

    @Test
    fun `xlsx is a real package with rows and cells`() {
        val bytes = OfficeFiles.build(null, "xlsx", "名称\t数量\n苹果\t3")!!
        val parts = entries(bytes)
        assertTrue(parts.containsKey("xl/workbook.xml"))
        assertTrue(parts.containsKey("xl/worksheets/sheet1.xml"))
        assertParses(parts["xl/worksheets/sheet1.xml"]!!)
        val sheet = String(parts["xl/worksheets/sheet1.xml"]!!)
        assertTrue(sheet.contains("A1"))
        assertTrue(sheet.contains("名称"))
        assertTrue(sheet.contains("B2"))
        assertTrue(sheet.contains("3"))
    }

    @Test
    fun `pptx is a real package with one slide per section`() {
        val tpl = listOf(
            java.io.File("src/main/res/raw/pptx_template.pptx"),
            java.io.File("app/src/main/res/raw/pptx_template.pptx"),
        ).firstOrNull { it.isFile }?.readBytes()
        org.junit.Assume.assumeTrue("模板文件不在预期位置", tpl != null)

        val bytes = OfficeFiles.build(null, "pptx", "# 第一页\n要点 A\n要点 B\n---\n# 第二页\n要点 C", tpl)!!
        val parts = entries(bytes)
        assertTrue(parts.containsKey("ppt/presentation.xml"))
        assertTrue(parts.containsKey("ppt/slides/slide1.xml"))
        assertTrue(parts.containsKey("ppt/slides/slide2.xml"))
        assertParses(parts["ppt/slides/slide1.xml"]!!)
        assertParses(parts["ppt/presentation.xml"]!!)

        val pres = String(parts["ppt/presentation.xml"]!!)
        assertEquals(2, Regex("<p:sldId ").findAll(pres).count())
        val types = String(parts["[Content_Types].xml"]!!)
        assertTrue(types.contains("/ppt/slides/slide2.xml"))
        assertTrue(String(parts["ppt/slides/slide1.xml"]!!).contains("第一页"))
        assertTrue(String(parts["ppt/slides/slide2.xml"]!!).contains("第二页"))
    }

    @Test
    fun `pptx honours a model-designed theme`() {
        val tpl = listOf(
            java.io.File("src/main/res/raw/pptx_template.pptx"),
            java.io.File("app/src/main/res/raw/pptx_template.pptx"),
        ).firstOrNull { it.isFile }?.readBytes()
        org.junit.Assume.assumeTrue("模板文件不在预期位置", tpl != null)

        val spec = """
            {"theme":{"bg":"0F1720","title":"FFCC00","body":"C9D1D9",
                      "title_size":44,"body_size":18,"font":"Microsoft YaHei"},
             "slides":[{"title":"封面","layout":"title"},
                       {"title":"要点","bullets":["甲","乙"],"layout":"bullets"},
                       {"title":"谢谢","layout":"section"}]}
        """.trimIndent()
        val bytes = OfficeFiles.pptxFromSpec(tpl!!, spec)!!
        val parts = entries(bytes)
        assertEquals(3, parts.keys.count { Regex("ppt/slides/slide\\d+\\.xml").matches(it) })
        val s2 = String(parts["ppt/slides/slide2.xml"]!!)
        assertParses(parts["ppt/slides/slide2.xml"]!!)
        // 底色、标题色、字号、字体都要真的写进 XML
        assertTrue(s2.contains("0F1720"))
        assertTrue(s2.contains("FFCC00"))
        assertTrue(s2.contains("4400"))
        assertTrue(s2.contains("Microsoft YaHei"))
        assertTrue(s2.contains("甲"))
        assertTrue(String(parts["ppt/slides/slide3.xml"]!!).contains("ctr"))
    }

    @Test
    fun `unknown extensions are refused`() {
        assertEquals(null, OfficeFiles.build(null, "txt", "hello"))
    }
}
