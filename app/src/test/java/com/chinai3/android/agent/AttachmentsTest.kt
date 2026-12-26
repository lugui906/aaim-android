package com.chinai3.android.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The attachment path is recovered from free text, so this grammar is the only
 * thing standing between "user attached a photo" and "the model never saw it".
 */
class AttachmentsTest {

    private val existing = setOf(
        "/data/user/0/com.chinai3.android/files/uploads/a.png",
        "/sdcard/DCIM/b.jpg",
        "/sdcard/x.WEBP",
    )
    private fun pathsIn(t: String) = Attachments.imagePathsIn(t) { it in existing }

    @Test
    fun `extracts the path app_js embeds in the message`() {
        val text = "看看这张图\n\n" +
            "a.png（/data/user/0/com.chinai3.android/files/uploads/a.png）"
        assertEquals(
            listOf("/data/user/0/com.chinai3.android/files/uploads/a.png"),
            pathsIn(text),
        )
    }

    @Test
    fun `handles multiple attachments`() {
        val text = "两个\n\n" +
            "a.png（/data/user/0/com.chinai3.android/files/uploads/a.png）\n" +
            "b.jpg（/sdcard/DCIM/b.jpg）"
        assertEquals(2, pathsIn(text).size)
    }

    @Test
    fun `ignores non-image attachments such as pdf`() {
        val text = "文档（/sdcard/report.pdf）"
        assertTrue(pathsIn(text).isEmpty())
    }

    @Test
    fun `ignores paths that do not exist`() {
        val text = "图（/sdcard/missing.png）"
        assertTrue(pathsIn(text).isEmpty())
    }

    @Test
    fun `is case insensitive about the extension`() {
        assertEquals(listOf("/sdcard/x.WEBP"), pathsIn("图（/sdcard/x.WEBP）"))
    }

    @Test
    fun `ignores plain parentheses in ordinary prose`() {
        assertTrue(pathsIn("这是一个（普通）括号").isEmpty())
    }

    @Test
    fun `does not duplicate the same path`() {
        val text = "a.png（/sdcard/DCIM/b.jpg） 也见 b.jpg（/sdcard/DCIM/b.jpg）"
        assertEquals(1, pathsIn(text).size)
    }

    @Test
    fun `mime mapping`() {
        assertEquals("image/png", Attachments.mimeOf("a.PNG"))
        assertEquals("image/jpeg", Attachments.mimeOf("a.jpeg"))
        assertEquals("image/webp", Attachments.mimeOf("a.webp"))
        assertNull(Attachments.mimeOf("a.pdf"))
    }
}
