package com.chinai3.android.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Images must survive across turns — asking a follow-up about a picture sent two
 * questions ago has to still work — without letting one request carry an
 * unbounded pile of base64.
 */
class AttachmentPlannerTest {

    private val existing = setOf(
        "/up/a.png", "/up/b.jpg", "/up/c.webp", "/up/d.png", "/up/e.png",
    )
    private fun exists(p: String) = p in existing

    private fun text(vararg paths: String) =
        paths.joinToString("\n") { "文件.png（$it）" }

    @Test
    fun `images from several turns are all kept`() {
        val plan = AttachmentPlanner.plan(
            listOf(text("/up/a.png"), "普通问题", text("/up/b.jpg")),
            max = 50, exists = ::exists,
        )
        assertEquals(listOf("/up/a.png", "/up/b.jpg"), plan)
    }

    @Test
    fun `the same path mentioned twice is attached once`() {
        val plan = AttachmentPlanner.plan(
            listOf(text("/up/a.png"), text("/up/a.png"), "再问一次"),
            max = 50, exists = ::exists,
        )
        assertEquals(listOf("/up/a.png"), plan)
    }

    @Test
    fun `the cap keeps the MOST RECENT images`() {
        val plan = AttachmentPlanner.plan(
            listOf(
                text("/up/a.png"), text("/up/b.jpg"), text("/up/c.webp"),
                text("/up/d.png"), text("/up/e.png"),
            ),
            max = 3, exists = ::exists,
        )
        assertEquals(listOf("/up/c.webp", "/up/d.png", "/up/e.png"), plan)
    }

    @Test
    fun `order stays chronological for request building`() {
        val plan = AttachmentPlanner.plan(
            listOf(text("/up/b.jpg"), text("/up/a.png")),
            max = 50, exists = ::exists,
        )
        // stable, oldest-first, regardless of how the cap walked the list
        assertEquals(listOf("/up/b.jpg", "/up/a.png"), plan)
    }

    @Test
    fun `a cap of zero yields nothing`() {
        assertTrue(AttachmentPlanner.plan(listOf(text("/up/a.png")), max = 0, exists = ::exists).isEmpty())
    }

    @Test
    fun `no images in history yields nothing`() {
        assertTrue(AttachmentPlanner.plan(listOf("你好", "今天天气如何"), 50, ::exists).isEmpty())
    }

    @Test
    fun `paths that do not exist are ignored`() {
        val plan = AttachmentPlanner.plan(
            listOf(text("/up/a.png"), text("/up/missing.png")),
            max = 50, exists = ::exists,
        )
        assertEquals(listOf("/up/a.png"), plan)
    }

    @Test
    fun `fifty images all fit`() {
        val paths = (1..60).map { "/up/$it.png" }
        val existsAll = { _: String -> true }
        val plan = AttachmentPlanner.plan(
            listOf(paths.joinToString("\n") { "x.png（$it）" }),
            max = 50, exists = existsAll,
        )
        assertEquals(50, plan.size)
        // newest kept: 11..60
        assertEquals("/up/60.png", plan.last())
    }
}
