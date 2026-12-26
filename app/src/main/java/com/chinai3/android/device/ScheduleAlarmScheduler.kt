package com.chinai3.android.device

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.chinai3.android.App
import com.chinai3.android.server.ScheduleTiming

/**
 * Arms exactly ONE alarm for the next due schedule item.
 *
 * This is what lifts the old "only fires while the app happens to be running"
 * limitation: the deadline lives in AlarmManager, so the system wakes the app
 * even if it was killed or has never been opened since boot.
 *
 * Call [reschedule] after ANY change (add / delete / toggle / run) and on app
 * start. It is idempotent — it always replaces the pending alarm.
 */
object ScheduleAlarmScheduler {

    private const val TAG = "ScheduleAlarm"
    private const val REQ = 8801

    fun reschedule(ctx: Context) {
        val app = ctx.applicationContext as? App ?: return
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val items = runCatching { app.schedule.all() }.getOrDefault(emptyList())
        val next = ScheduleTiming.nextTriggerAt(items, System.currentTimeMillis())

        if (next == null) {
            am.cancel(pending(ctx))
            Log.i(TAG, "no upcoming schedule; alarm cleared")
            return
        }

        val pi = pending(ctx)
        // Exact alarms need SCHEDULE_EXACT_ALARM on Android 12+; USE_EXACT_ALARM
        // covers 13+. When neither is granted we still arm an inexact alarm so
        // the item eventually runs rather than never.
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        runCatching {
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            }
        }.onFailure {
            Log.w(TAG, "exact alarm refused, falling back to inexact", it)
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi) }
        }

        Log.i(
            TAG,
            "next schedule in ${ScheduleTiming.describeDelay(System.currentTimeMillis(), next)}" +
                " (${if (exact) "exact" else "inexact"})",
        )
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.cancel(pending(ctx))
    }

    /** True when the OS will honour an exact alarm right now. */
    fun canScheduleExact(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    private fun pending(ctx: Context): PendingIntent {
        val i = Intent(ctx, ScheduleAlarmReceiver::class.java).setAction(ACTION_FIRE)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(ctx, REQ, i, flags)
    }

    const val ACTION_FIRE = "com.chinai3.android.action.SCHEDULE_FIRE"
}
