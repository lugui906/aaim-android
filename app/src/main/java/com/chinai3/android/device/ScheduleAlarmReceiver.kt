package com.chinai3.android.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Wakes up on the schedule alarm and on boot.
 *
 * The receiver itself does no work: an agent turn takes far longer than a
 * broadcast is allowed to live, so it hands off to [ScheduleRunService].
 *
 * Started from an EXACT ALARM, a foreground service launch is one of the
 * documented exemptions from the Android 12+ background-start restrictions —
 * which is precisely why the schedule uses AlarmManager rather than a timer.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        Log.i(TAG, "received $action")
        when (action) {
            ScheduleAlarmScheduler.ACTION_FIRE,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                if (action != ScheduleAlarmScheduler.ACTION_FIRE) {
                    // A reboot drops the alarm; re-arm from the stored items.
                    ScheduleAlarmScheduler.reschedule(context)
                }
                startRunner(context)
            }
            else -> Unit
        }
    }

    private fun startRunner(context: Context) {
        val svc = Intent(context, ScheduleRunService::class.java)
        runCatching { ContextCompat.startForegroundService(context, svc) }
            .onFailure { Log.w(TAG, "could not start ScheduleRunService", it) }
    }

    private companion object {
        const val TAG = "ScheduleAlarmReceiver"
    }
}
