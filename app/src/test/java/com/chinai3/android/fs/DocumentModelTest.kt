package com.chinai3.android.fs

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 增量编辑必须真的落到文件结构里：写进去、读得回来。
 */
class DocumentModelTest {

    private val tpl: ByteArray? = listOf(
        java.io.File("src/main/res/raw/pptx_template.pptx"),
        java.io.File("app/src/main/res/raw/pptx_template.pptx"),
    ).firstOrNull { it.isFile }?.readBytes()

    @Test
    fun `docx append paragraph is readable`() {
        val doc = OfficeFiles.build(null, "docx", "第一段")!!
        val (out, msg) = DocumentModel.edit(
            doc, "docx",
            """[{"paragraph":{"text":"结论","style":"h1"}},{"paragraph":{"text":"要点","style":"bullet"}}]""",
        )
        assertTrue(msg, msg.contains("2"))
        val text = DocumentModel.read(out, "docx")
        assertTrue(text, text.contains("第一段"))
        assertTrue(text, text.contains("[H1] 结论"))
        assertTrue(text, text.contains("• 要点"))
    }

    @Test
    fun `xlsx set cell is readable`() {
        val book = OfficeFiles.build(null, "xlsx", "名称\t数量\n苹果\t3")!!
        val (out, msg) = DocumentModel.edit(
            book, "xlsx", """[{"cell":{"ref":"B2","value":"42"}}]""",
        )
        assertTrue(msg, msg.contains("1"))
        val text = DocumentModel.read(out, "xlsx")
        assertTrue(text, text.contains("B2: 42"))
        assertTrue(text, text.contains("A1: 名称"))
    }

    @Test
    fun `pptx append slide keeps existing pages`() {
        org.junit.Assume.assumeTrue(tpl != null)
        val deck = OfficeFiles.build(null, "pptx", "# 第一页\n内容", tpl)!!
        val (out, msg) = DocumentModel.edit(
            deck, "pptx", """[{"slide":{"title":"第二页","bullets":["甲","乙"]}}]""",
        )
        assertTrue(msg, msg.contains("1"))
        val text = DocumentModel.read(out, "pptx")
        assertTrue(text, text.contains("第1页"))
        assertTrue(text, text.contains("第2页：第二页"))
        assertTrue(text, text.contains("甲"))
    }

    @Test
    fun `bad ops do not corrupt the file`() {
        val doc = OfficeFiles.build(null, "docx", "x")!!
        val (out, msg) = DocumentModel.edit(doc, "docx", "not json")
        assertTrue(msg.startsWith("ERROR"))
        // 原样返回
        assertTrue(String(out) == String(doc))
    }
}
