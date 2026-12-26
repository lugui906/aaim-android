package com.chinai3.android.fs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The memory file is meant to be readable and hand-editable, so the parser has
 * to survive a human (or a model) writing it slightly differently.
 */
class MemoryStoreTest {

    private val tmp: File = Files.createTempDirectory("mem").toFile()
    private fun store() = MemoryStore(tmp)

    // ------------------------------------------------------------ file format

    @Test
    fun `appending writes a dated bullet and a header`() {
        store().append("用户偏好用系统通知")
        val raw = store().raw()
        assertTrue(raw.startsWith(MemoryStore.HEADER))
        assertTrue(raw.contains("- ["))
        assertTrue(raw.contains("用户偏好用系统通知"))
        assertEquals(1, store().entries().size)
    }

    @Test
    fun `entries accumulate in order`() {
        val s = store()
        s.append("第一条")
        s.append("第二条")
        assertEquals(listOf("第一条", "第二条").size, store().entries().size)
        val joined = store().entries().joinToString("|")
        assertTrue(joined.indexOf("第一条") < joined.indexOf("第二条"))
    }

    @Test
    fun `a hand-edited file without a header still parses`() {
        File(tmp, "memory.md").writeText("- 裸条目一\n- 裸条目二\n")
        assertEquals(2, store().entries().size)
    }

    @Test
    fun `headings and blank lines are ignored`() {
        File(tmp, "memory.md").writeText(
            "# 标题\n\n- 真条目\n\n## 小标题\n- 另一条\n",
        )
        assertEquals(listOf("真条目", "另一条"), store().entries())
    }

    @Test
    fun `missing file reads as empty`() {
        assertEquals("", store().raw())
        assertEquals(0, store().entries().size)
    }

    @Test
    fun `writing leaves no temp file`() {
        store().append("x")
        assertTrue(File(tmp, "memory.md").isFile)
        assertFalse(File(tmp, "memory.md.tmp").exists())
    }

    // ----------------------------------------------------------------- forget

    @Test
    fun `forget removes by case-insensitive substring and reports the count`() {
        val s = store()
        s.append("喜欢用微信")
        s.append("讨厌微信的广告")
        s.append("习惯早睡")
        assertEquals(2, store().remove("微信"))
        // Entries keep their date marker, exactly like the plugin's file format.
        val left = store().entries()
        assertEquals(1, left.size)
        assertTrue(left[0].endsWith("习惯早睡"))
    }

    @Test
    fun `forget with no match changes nothing`() {
        store().append("只有这一条")
        assertEquals(0, store().remove("不存在的关键词"))
        assertEquals(1, store().entries().size)
    }

    @Test
    fun `forget with an empty keyword is a no-op`() {
        store().append("一条")
        assertEquals(0, store().remove("   "))
        assertEquals(1, store().entries().size)
    }

    @Test
    fun `empty content is refused`() {
        assertEquals("内容不能为空。", store().append("   "))
        assertEquals(0, store().entries().size)
    }

    // ------------------------------------------------------------------- tags

    @Test
    fun `tagged entries land in the panel groups the layout expects`() {
        assertEquals(MemoryStore.Bucket.HABIT, MemoryStore.bucketOf("[习惯] 喜欢用中文"))
        assertEquals(MemoryStore.Bucket.HABIT, MemoryStore.bucketOf("[偏好] 优先系统通知"))
        assertEquals(MemoryStore.Bucket.PROFESSION, MemoryStore.bucketOf("[职业] 是后端工程师"))
        assertEquals(MemoryStore.Bucket.APP, MemoryStore.bucketOf("[App] 常用微信"))
        assertEquals(MemoryStore.Bucket.NOTE, MemoryStore.bucketOf("随机一条"))
    }

    @Test
    fun `an untagged entry is never hidden`() {
        // It shows under 备注 rather than being dropped.
        val s = store()
        s.append("[习惯] 有标签")
        s.append("没标签也要能看到")
        val notes = store().entries().filter { MemoryStore.bucketOf(it) == MemoryStore.Bucket.NOTE }
        assertEquals(1, notes.size)
        assertTrue(MemoryStore.bodyOf(notes[0]).endsWith("没标签也要能看到"))
    }

    @Test
    fun `bodyOf strips the tag for display`() {
        assertEquals("喜欢用中文", MemoryStore.bodyOf("[习惯] 喜欢用中文"))
        assertEquals("没有标签", MemoryStore.bodyOf("没有标签"))
    }

    @Test
    fun `a date prefix before the tag is not mistaken for one`() {
        // Regression: the leading date marker used to be read AS the tag, so
        // every dated entry bucketed by its date and lost its real tag.
        val entry = "[2026-10-15] [习惯] 喜欢用中文"
        assertEquals("习惯", MemoryStore.splitTag(entry).first)
        assertEquals(MemoryStore.Bucket.HABIT, MemoryStore.bucketOf(entry))
        assertEquals("[2026-10-15] 喜欢用中文", MemoryStore.bodyOf(entry))
    }

    @Test
    fun `a dated entry with no tag is a plain note`() {
        val entry = "[2026-10-15] 裸条目"
        assertEquals(null, MemoryStore.splitTag(entry).first)
        assertEquals(MemoryStore.Bucket.NOTE, MemoryStore.bucketOf(entry))
        assertEquals(entry, MemoryStore.bodyOf(entry))
    }

    @Test
    fun `a very long bracket is not treated as a tag`() {
        val entry = "[这是一段远远超过十二个字的说明文字] 内容"
        assertEquals(null, MemoryStore.splitTag(entry).first)
        assertEquals(MemoryStore.Bucket.NOTE, MemoryStore.bucketOf(entry))
    }

    // ------------------------------------------------------------ replaceAll

    @Test
    fun `replaceAll rewrites the list and survives a reload`() {
        val s = store()
        s.append("旧条目")
        s.replaceAll(listOf("[习惯] 新习惯", "新备注"))
        assertEquals(listOf("[习惯] 新习惯", "新备注"), store().entries())
        assertFalse(store().raw().contains("旧条目"))
    }

    @Test
    fun `render output round-trips through the parser`() {
        val entries = listOf("[App] 常用微信", "没什么特别的")
        val rendered = MemoryStore.render(entries)
        assertEquals(entries, MemoryStore.parseEntries(rendered))
    }
}
