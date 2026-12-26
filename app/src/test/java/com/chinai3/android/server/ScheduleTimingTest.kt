package com.chinai3.android.server

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A schedule that fires at the wrong minute is worse than one that never fires,
 * so the due-check is pinned down away from the clock.
 */
class ScheduleTimingTest {

    private fun item(
        when_: String = "09:00",
        type: String = "time",
        status: String = "pending",
    ) = buildJsonObject {
        put("id", "1")
        put("title", "t")
        put("task_prompt", "p")
        put("status", status)
        put("condition", buildJsonObject {
            put("type", type)
            put("when", when_)
        })
    }

    /** Local epoch millis for a given "yyyy-MM-dd HH:mm". */
    private fun at(s: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).parse(s)!!.time

    private fun dayOf(s: String) = ScheduleTiming.dayKey(at(s))

    @Test
    fun `fires at the exact minute`() {
        val now = at("2026-10-15 09:00")
        assertTrue(ScheduleTiming.isDue(item("09:00"), now, ""))
    }

    @Test
    fun `fires late rather than being skipped`() {
        // The app may not have been running at 09:00 sharp; a schedule set for
        // 09:00 must still run when the app is opened at 09:07.
        val now = at("2026-10-15 09:07")
        assertTrue(ScheduleTiming.isDue(item("09:00"), now, ""))
    }

    @Test
    fun `does not fire before the target minute`() {
        val now = at("2026-10-15 08:59")
        assertFalse(ScheduleTiming.isDue(item("09:00"), now, ""))
    }

    @Test
    fun `does not fire twice on the same day`() {
        val now = at("2026-10-15 10:00")
        assertTrue(ScheduleTiming.isDue(item("09:00"), now, ""))
        assertFalse(ScheduleTiming.isDue(item("09:00"), now, dayOf("2026-10-15 09:00")))
    }

    @Test
    fun `fires again the next day`() {
        val yesterday = dayOf("2026-10-14 09:00")
        assertTrue(ScheduleTiming.isDue(item("09:00"), at("2026-10-15 09:00"), yesterday))
    }

    @Test
    fun `completed items never auto-fire`() {
        val now = at("2026-10-15 12:00")
        assertFalse(ScheduleTiming.isDue(item("09:00", status = "done"), now, ""))
    }

    @Test
    fun `non-time conditions stay manual`() {
        val now = at("2026-10-15 12:00")
        assertFalse(ScheduleTiming.isDue(item("09:00", type = "cron"), now, ""))
        assertFalse(ScheduleTiming.isDue(item("09:00", type = "event"), now, ""))
    }

    @Test
    fun `malformed times never fire`() {
        val now = at("2026-10-15 12:00")
        for (bad in listOf("", "9:00", "25:00", "09:60", "noon", "09:00:00")) {
            assertFalse("should not fire: '$bad'", ScheduleTiming.isDue(item(bad), now, ""))
        }
    }

    @Test
    fun `describe explains what will happen`() {
        assertTrue(ScheduleTiming.describe(item("09:00")).contains("每天 09:00"))
        assertTrue(ScheduleTiming.describe(item("09:00", type = "cron")).contains("手动"))
        assertTrue(ScheduleTiming.describe(item("nonsense")).contains("手动"))
    }

    @Test
    fun `day and minute keys are local-time formatted`() {
        val t = at("2026-10-15 09:07")
        assertEquals("2026-10-15", ScheduleTiming.dayKey(t))
        assertEquals("09:07", ScheduleTiming.minuteKey(t))
        // A minute-key comparison must order like a clock, zero-padded.
        assertTrue(ScheduleTiming.minuteKey(at("2026-10-15 09:07")) >
            ScheduleTiming.minuteKey(at("2026-10-15 08:59")))
    }

    @Test
    fun `startOfTodayMs is midnight of the same day`() {
        val noon = at("2026-10-15 12:00")
        val start = ScheduleTiming.startOfTodayMs(noon)
        assertEquals("2026-10-15", ScheduleTiming.dayKey(start))
        assertTrue(start <= noon)
    }

    // ------------------------------------------------------- nextTriggerAt

    @Test
    fun `next trigger is today when the time is still ahead`() {
        val now = at("2026-10-15 08:00")
        val next = ScheduleTiming.nextTriggerAt(listOf(item("09:00")), now)
        assertEquals(at("2026-10-15 09:00"), next)
    }

    @Test
    fun `next trigger rolls to tomorrow once the time has passed`() {
        val now = at("2026-10-15 10:00")
        val next = ScheduleTiming.nextTriggerAt(listOf(item("09:00")), now)
        assertEquals(at("2026-10-16 09:00"), next)
    }

    @Test
    fun `an item that already ran today rolls to tomorrow`() {
        val now = at("2026-10-15 11:00")
        val already = buildJsonObject {
            put("id", "1"); put("title", "t"); put("task_prompt", "p"); put("status", "pending")
            put("last_run_day", "2026-10-15")
            put("condition", buildJsonObject { put("type", "time"); put("when", "09:00") })
        }
        assertEquals(at("2026-10-16 09:00"), ScheduleTiming.nextTriggerAt(listOf(already), now))
    }

    @Test
    fun `the earliest of several items wins`() {
        val now = at("2026-10-15 08:00")
        val next = ScheduleTiming.nextTriggerAt(
            listOf(item("18:00"), item("09:00"), item("12:30")), now,
        )
        assertEquals(at("2026-10-15 09:00"), next)
    }

    @Test
    fun `completed and unsupported items are ignored`() {
        val now = at("2026-10-15 08:00")
        assertNull(ScheduleTiming.nextTriggerAt(listOf(item("09:00", status = "done")), now))
        assertNull(ScheduleTiming.nextTriggerAt(listOf(item("09:00", type = "cron")), now))
        assertNull(ScheduleTiming.nextTriggerAt(listOf(item("nonsense")), now))
        assertNull(ScheduleTiming.nextTriggerAt(emptyList(), now))
    }

    @Test
    fun `a trigger exactly at now rolls forward rather than firing immediately twice`() {
        val now = at("2026-10-15 09:00")
        assertEquals(at("2026-10-16 09:00"), ScheduleTiming.nextTriggerAt(listOf(item("09:00")), now))
    }

    @Test
    fun `describeDelay reads like a human estimate`() {
        val from = at("2026-10-15 09:00")
        assertTrue(ScheduleTiming.describeDelay(from, at("2026-10-15 09:05")).contains("5分"))
        assertTrue(ScheduleTiming.describeDelay(from, at("2026-10-15 12:30")).contains("3小时"))
        assertTrue(ScheduleTiming.describeDelay(from, at("2026-10-17 09:00")).contains("2天"))
        // Never negative.
        assertTrue(ScheduleTiming.describeDelay(from, at("2026-10-14 09:00")).isNotBlank())
    }
}
