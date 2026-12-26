package com.chinai3.android.device

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.chinai3.android.App
import com.chinai3.android.R
import com.chinai3.android.server.ScheduleTiming
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs due schedule items with no UI involved.
 *
 * This is a foreground service for two reasons: an agent turn easily outlives a
 * broadcast, and being a foreground service is what exempts the launch from the
 * background-start restrictions when the alarm fires.
 *
 * HONEST LIMITATION: a task scheduled while the app was killed can only use the
 * accessibility tree (read_screen / tap_text / launch_app ...), because the
 * MediaProjection session dies with the process. look() will report that it
 * needs screen recording again; it does not silently pretend to see anything.
 *
 * LOCK SCREEN: an alarm fires while the phone is asleep, so before running we
 * wake the screen and hold it awake for the whole task — otherwise every tap
 * lands on a dark display and the run "succeeds" having done nothing. What we
 * cannot do is get past a secure keyguard: that needs the user's PIN/pattern/
 * fingerprint, and no non-system app can bypass it. The agent is told which of
 * the three cases it is in (unlocked / swipe-only / secure) and must not
 * pretend otherwise.
 */
class ScheduleRunService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var cpuLock: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val app = application as App

        scope.launch {
            // Secure keyguard + a stored PIN: try to get in by ourselves before
            // declaring the task blocked.
            val lockNote = wakeUpForTask().let { note ->
                if (note == LOCKED_SECURE) {
                    val r = ScreenUnlocker.unlock(this@ScheduleRunService)
                    Log.i(TAG, "auto-unlock: $r")
                    if (r is ScreenUnlocker.Result.Unlocked) "" else note
                } else {
                    note
                }
            }
            try {
                val now = System.currentTimeMillis()
                val due = app.schedule.all().filter { item ->
                    ScheduleTiming.isDue(item, now, str(item, "last_run_day"))
                }
                Log.i(TAG, "due items: ${due.size}")
                for (item in due) {
                    val id = str(item, "id")
                    val prompt = str(item, "task_prompt")
                    val title = str(item, "title").ifBlank { "日程" }
                    if (id.isBlank() || prompt.isBlank()) continue

                    app.notifier.start("日程执行中：$title")
                    OverlayService.autoShow(this@ScheduleRunService)
                    StatusNotifier.running(this@ScheduleRunService, "日程：$title")
                    val out = StringBuilder()
                    if (lockNote.isNotEmpty()) out.append(lockNote.lines().first()).append('\n')
                    // 锁屏说明必须进到 prompt 里：模型不读 out，它只读消息。
                    val fullPrompt = if (lockNote.isEmpty()) prompt else lockNote + "\n\n" + prompt
                    runCatching {
                        app.agent.runTurn(listOf("user" to fullPrompt)) { line ->
                            if (!line.trimStart().startsWith("{")) out.append(line)
                        }
                    }.onFailure { out.append("执行出错：").append(it.message) }
                    val summary = out.toString().trim().take(200)

                    app.schedule.mutate { list ->
                        val i = list.indexOfFirst { s(it, "id") == id }
                        if (i >= 0) {
                            val cur = list[i]
                            list[i] = buildJsonObject {
                                cur.forEach { (k, v) ->
                                    if (k != "result" && k != "ran_at" && k != "last_run_day") {
                                        put(k, v)
                                    }
                                }
                                put("result", summary)
                                put("ran_at", nowText())
                                put("last_run_day", ScheduleTiming.dayKey(now))
                            }
                        }
                    }
                    app.notifier.finish(true, "日程「$title」已执行")
                    StatusNotifier.finish(this@ScheduleRunService, true)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "scheduled run failed", t)
            } finally {
                releaseWakeLocks()
                // Always re-arm: the next occurrence, or clear if none left.
                ScheduleAlarmScheduler.reschedule(this@ScheduleRunService)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLocks()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Wake the device and report what the agent is facing.
     *
     * @return "" when the screen is already unlocked; otherwise a line to put at
     *   the top of the prompt, telling the agent exactly what it can and cannot
     *   do about the keyguard.
     */
    private fun wakeUpForTask(): String {
        return try {
            val pm = getSystemService(PowerManager::class.java)
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "chinai3:schedule").apply {
                setReferenceCounted(false)
                acquire(WAKE_TIMEOUT_MS)
            }
            @Suppress("DEPRECATION")
            screenLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "chinai3:screen",
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_TIMEOUT_MS)
            }

            val km = getSystemService(KeyguardManager::class.java)
            if (km?.isKeyguardLocked != true) return ""
            if (km.isDeviceSecure) LOCKED_SECURE else LOCKED_SWIPE
        } catch (t: Throwable) {
            Log.w(TAG, "wake-up failed", t)
            ""
        }
    }

    private fun releaseWakeLocks() {
        runCatching { screenLock?.takeIf { it.isHeld }?.release() }
        runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
        screenLock = null
        cpuLock = null
    }

    private fun str(o: JsonObject, key: String): String =
        runCatching { o[key]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()

    private fun s(o: JsonObject, key: String): String? =
        runCatching { o[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private fun nowText(): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date())

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL, getString(R.string.task_channel_running),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.task_running_title))
            .setContentText(getString(R.string.schedule_running))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setSilent(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, n,
                // dataSync: allowed to be started from the background when the
                // trigger is an exact alarm, and has a long enough budget for an
                // agent turn (unlike shortService's 3 minutes).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private companion object {
        const val TAG = "ScheduleRunService"

        /** Long enough for a real task, short enough to not drain the battery. */
        const val WAKE_TIMEOUT_MS = 15 * 60 * 1000L

        /**
         * Prepended to the scheduled prompt. The model cannot see the keyguard
         * state before the screen is on, and it decides what the task can even
         * attempt, so it is stated as a fact rather than left to guesswork.
         */
        val LOCKED_SWIPE = "【系统】现在是**锁屏**状态，但设备没设密码（滑动即可解锁）。" +
            "需要界面操作时，先 swipe 从底部往上滑解锁，再继续任务。"

        val LOCKED_SECURE = "【系统】现在是**锁屏且设了密码**，无障碍无法绕过解锁。" +
            "只做不需要看屏幕/点屏幕的部分；需要界面的步骤直接跳过并说明原因，" +
            "最后调用 returnToChinai 让用户看到结果。不要假装已经完成了界面操作。"
        const val CHANNEL = "chinai3_task_running"
        const val NOTIF_ID = 1004
    }
}
