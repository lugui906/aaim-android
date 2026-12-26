package com.chinai3.android.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Screen-driving calls must never be scheduled concurrently: two taps racing for
 * the same input queue would interleave in ways neither the model nor the user
 * can reason about. Only passive reads are batched, and the plan must always
 * cover every call exactly once in the original order, because the model's
 * assistant(tool_calls) message and the stream the UI parses are positional.
 */
class ToolSchedulerTest {

    private fun plan(vararg names: String) = ToolScheduler.plan(names.toList())

    @Test
    fun `a lone call is its own step`() {
        assertEquals(listOf(listOf(0)), plan("tapText"))
    }

    @Test
    fun `screen actions never run together`() {
        val p = plan("tapText", "tapText", "typeText", "press")
        assertEquals(4, p.size)
        assertTrue("every step must be a single call: $p", p.all { it.size == 1 })
    }

    @Test
    fun `consecutive reads are batched`() {
        val p = plan("webSearch", "fetchUrl", "listDir")
        assertEquals(listOf(listOf(0, 1, 2)), p)
    }

    @Test
    fun `a read burst around an action is split at the action`() {
        val p = plan("webSearch", "fetchUrl", "tapText", "listDir", "memories")
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4)), p)
    }

    @Test
    fun `readFile is never batched`() {
        // Reading an image decodes a full-resolution bitmap (a 2200x1440
        // screenshot is 12 MB as ARGB). Two of those in flight at once is an
        // out-of-memory crash, so file reads are strictly ordered.
        val p = plan("readFile", "readFile", "readFile")
        assertEquals(3, p.size)
        assertTrue("readFile must not be parallel: $p", p.all { it.size == 1 })
        assertTrue("readFile must not be in PARALLEL_SAFE",
            "readFile" !in ToolScheduler.PARALLEL_SAFE)
    }

    @Test
    fun `actions keep their relative order`() {
        val p = plan("tapText", "readScreen", "tapText")
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), p)
    }

    @Test
    fun `readScreen and look are NOT batched`() {
        // Both read, but they capture device state that a parallel sibling could
        // change mid-flight, so they stay ordered like any other device call.
        val p = plan("readScreen", "look")
        assertEquals(2, p.size)
        assertTrue(p.all { it.size == 1 })
    }

    @Test
    fun `the plan always preserves order`() {
        for (names in listOf(
            listOf<String>(),
            listOf("tapText"),
            listOf("webSearch", "fetchUrl"),
            listOf("webSearch", "tapText", "readFile"),
            listOf("a", "b", "c", "webSearch", "d"),
        )) {
            val p = ToolScheduler.plan(names)
            assertTrue("not order preserving for $names: $p",
                ToolScheduler.isOrderPreserving(p, names.size))
        }
    }

    @Test
    fun `an empty round plans nothing`() {
        assertEquals(0, plan().size)
        assertTrue(ToolScheduler.isOrderPreserving(emptyList(), 0))
    }

    @Test
    fun `mutating tools are explicitly excluded`() {
        // Guards against someone "helpfully" adding these later: running two
        // writes or two forgets concurrently loses data.
        for (name in listOf(
            "tap", "tapText", "longPress", "swipe", "scroll", "press", "typeText",
            "launchApp", "openUrl", "look", "readScreen", "wait",
            "writeFile", "appendFile", "mkdir", "deleteFile", "renameFile", "copyFile",
            "remember", "forget", "clipboardSet",
        )) {
            assertTrue("$name must not be parallel-safe", name !in ToolScheduler.PARALLEL_SAFE)
        }
    }
}
