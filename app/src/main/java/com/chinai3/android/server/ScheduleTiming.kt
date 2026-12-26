package com.chinai3.android.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Decides when a schedule item is due.
 *
 * Kept pure and separate from the ticker so the "did it fire at the right
 * minute?" logic can be tested without a clock or a running agent.
 *
 * Supported condition, matching what the UI can express:
 *   {"type":"time","when":"HH:mm"}   fire once per day at that minute
 *
 * Anything else (cron strings, event triggers) is deliberately NOT guessed at —
 * those items stay manual, and [describe] says so rather than silently never
 * firing.
 */
object ScheduleTiming {

    /** Local "yyyy-MM-dd" for a timestamp, used to enforce once-per-day. */
    fun dayKey(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(nowMs))

    /** Local "HH:mm" for a timestamp. */
    fun minuteKey(nowMs: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))

    /**
     * @param lastRunDay the dayKey of the previous automatic run, or "" if never.
     * @return true when this item should fire now.
     */
    fun isDue(item: JsonObject, nowMs: Long, lastRunDay: String): Boolean {
        if (item["status"]?.jsonPrimitive?.contentOrNull == "done") return false

        val condition = item["condition"] as? JsonObject ?: return false
        if (condition["type"]?.jsonPrimitive?.contentOrNull != "time") return false

        val when_ = condition["when"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!HHMM.matches(when_)) return false

        // Already fired today.
        if (lastRunDay == dayKey(nowMs)) return false

        // Due once the clock has reached the target minute, so an item created
        // for 09:00 still fires if the app happens to be started at 09:05.
        return minuteKey(nowMs) >= when_
    }

    /** Human explanation for the panel / logs. */
    fun describe(item: JsonObject): String {
        val condition = item["condition"] as? JsonObject ?: return "无触发条件（仅手动执行）"
        return when (condition["type"]?.jsonPrimitive?.contentOrNull) {
            "time" -> condition["when"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { HHMM.matches(it) }
                ?.let { "每天 $it 自动执行" }
                ?: "时间格式不支持（仅手动执行）"
            "cron" -> "cron 表达式暂不支持（仅手动执行）"
            "event" -> "事件触发暂不支持（仅手动执行）"
            else -> "未知条件（仅手动执行）"
        }
    }

    val HHMM = Regex("""^([01]\d|2[0-3]):[0-5]\d$""")

    /** Milliseconds until the next local midnight, used to schedule the daily reset. */
    fun startOfTodayMs(nowMs: Long): Long = Calendar.getInstance().apply {
        timeInMillis = nowMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** Today's date with the given "HH:mm" applied, in local time. */
    private fun atLocalTime(nowMs: Long, hhmm: String): Long {
        val h = hhmm.substringBefore(':').toInt()
        val m = hhmm.substringAfter(':').toInt()
        return Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    /**
     * The next moment any pending item is due, so a single alarm can be armed.
     *
     * This is what makes the schedule work with the app CLOSED: instead of
     * polling from a live process, we hand the next deadline to AlarmManager,
     * which wakes us.
     *
     * @return epoch millis, or null when nothing is scheduled.
     */
    fun nextTriggerAt(items: List<JsonObject>, nowMs: Long): Long? {
        var best: Long? = null
        val today = dayKey(nowMs)
        for (item in items) {
            if (item["status"]?.jsonPrimitive?.contentOrNull == "done") continue
            val condition = item["condition"] as? JsonObject ?: continue
            if (condition["type"]?.jsonPrimitive?.contentOrNull != "time") continue
            val hhmm = condition["when"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (!HHMM.matches(hhmm)) continue

            val alreadyRanToday =
                item["last_run_day"]?.jsonPrimitive?.contentOrNull == today
            var candidate = atLocalTime(nowMs, hhmm)
            if (alreadyRanToday || candidate <= nowMs) {
                // Calendar rather than +DAY_MS so DST shifts do not move the time.
                candidate = Calendar.getInstance().apply {
                    timeInMillis = candidate
                    add(Calendar.DAY_OF_YEAR, 1)
                }.timeInMillis
            }
            if (best == null || candidate < best!!) best = candidate
        }
        return best
    }

    /** Human "in 3 小时 12 分" style description of a trigger time. */
    fun describeDelay(fromMs: Long, toMs: Long): String {
        val mins = ((toMs - fromMs) / 60000L).coerceAtLeast(0)
        val d = mins / (60 * 24)
        val h = (mins % (60 * 24)) / 60
        val m = mins % 60
        return buildString {
            if (d > 0) append("${d}天")
            if (h > 0) append("${h}小时")
            append("${m}分")
        }
    }

    /** Kept for callers that still want the raw day length. */
    fun dayMs(): Long = DAY_MS
}
