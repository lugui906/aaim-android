package com.chinai3.android.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * This replaces the old fixed step cap. The guard must be tight enough to catch a
 * stuck agent and loose enough that a long task with varied steps is never cut
 * off — the two ways the previous "max 40 steps" was wrong.
 */
class LoopGuardTest {

    private fun sig(name: String, args: String = "{}") = "$name|$args"

    @Test
    fun `a single call proceeds`() {
        val g = LoopGuard()
        assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("look")))
    }

    @Test
    fun `repeats warn before aborting`() {
        val g = LoopGuard()
        assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("tap")))   // 1
        assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("tap")))   // 2
        assertEquals(LoopGuard.Decision.WARN, g.record(sig("tap")))      // 3
        assertEquals(LoopGuard.Decision.WARN, g.record(sig("tap")))      // 4
        assertEquals(LoopGuard.Decision.WARN, g.record(sig("tap")))      // 5
        assertEquals(LoopGuard.Decision.ABORT, g.record(sig("tap")))     // 6
    }

    @Test
    fun `alternating calls never trip the guard`() {
        val g = LoopGuard()
        repeat(50) {
            assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("look")))
            assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("tap")))
        }
    }

    @Test
    fun `the same tool with different arguments is not a loop`() {
        val g = LoopGuard()
        repeat(50) { i ->
            // Scrolling through a list: same tool, different target.
            assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("tap", """{"x":$i}""")))
        }
    }

    @Test
    fun `a long varied task is never cut off`() {
        val g = LoopGuard()
        repeat(500) { i ->
            val d = g.record(sig("step$i", """{"n":$i}"""))
            assertEquals(LoopGuard.Decision.PROCEED, d)
        }
    }

    @Test
    fun `the counter resets when the call changes`() {
        val g = LoopGuard()
        g.record(sig("a")); g.record(sig("a"))
        assertEquals(2, g.consecutive)
        g.record(sig("b"))
        assertEquals(1, g.consecutive)
        // ...so the next two repeats are not mistaken for a loop.
        assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("b")))
        assertEquals(LoopGuard.Decision.WARN, g.record(sig("b")))
    }

    @Test
    fun `reset clears the run`() {
        val g = LoopGuard()
        repeat(4) { g.record(sig("x")) }
        g.reset()
        assertEquals(0, g.consecutive)
        assertEquals(LoopGuard.Decision.PROCEED, g.record(sig("x")))
    }

    @Test
    fun `thresholds are configurable for tests and tuning`() {
        val g = LoopGuard(warnAt = 1, abortAt = 2)
        assertEquals(LoopGuard.Decision.WARN, g.record(sig("y")))
        assertEquals(LoopGuard.Decision.ABORT, g.record(sig("y")))
    }
}
