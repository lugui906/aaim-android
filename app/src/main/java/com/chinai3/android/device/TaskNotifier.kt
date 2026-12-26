package com.chinai3.android.device

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.chinai3.android.MainActivity
import com.chinai3.android.R

/**
 * Keeps the user informed while the agent works — which by definition means
 * ChinAI3 is in the BACKGROUND, because the agent's whole job is to drive other
 * apps.
 *
 * Two jobs:
 *  - an ongoing notification carrying the current step, so "is it still
 *    working?" has an answer without opening the app;
 *  - a one-tap way back. A foreground service alone gives the user no affordance
 *    to return, and Android 10+ blocks arbitrary background activity starts
 *    anyway — but a PendingIntent fired from a notification is explicitly
 *    allowed, so the tap always works.
 */
class TaskNotifier(private val ctx: Context) {

    private val mgr = NotificationManagerCompat.from(ctx)
    private var lastText: String? = null

    private val openApp: PendingIntent
        get() {
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                ctx, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_RUNNING,
                ctx.getString(R.string.task_channel_running),
                NotificationManager.IMPORTANCE_LOW,      // visible, never noisy
            ).apply { setShowBadge(false) },
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DONE,
                ctx.getString(R.string.task_channel_done),
                NotificationManager.IMPORTANCE_DEFAULT,  // one buzz, on purpose
            ),
        )
    }

    /** Ongoing "working" notification. Same id -> updates in place. */
    fun start(title: String) {
        lastText = null
        step(title)
    }

    fun step(text: String) {
        if (text == lastText) return
        lastText = text
        val body = text.ifBlank { ctx.getString(R.string.task_working) }
        post(
            ID_RUNNING,
            base(CHANNEL_RUNNING)
                .setContentTitle(ctx.getString(R.string.task_running_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .addAction(0, ctx.getString(R.string.task_action_return), openApp)
                .build(),
        )
    }

    /** Replace the ongoing notification with a short-lived result one. */
    fun finish(ok: Boolean, summary: String) {
        mgr.cancel(ID_RUNNING)
        lastText = null
        val text = summary.ifBlank {
            ctx.getString(if (ok) R.string.task_done_title else R.string.task_failed_title)
        }
        post(
            ID_DONE,
            base(CHANNEL_DONE)
                .setContentTitle(
                    ctx.getString(if (ok) R.string.task_done_title else R.string.task_failed_title)
                )
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(
                    if (ok) android.R.drawable.stat_sys_download_done
                    else android.R.drawable.stat_notify_error
                )
                .setAutoCancel(true)
                .addAction(0, ctx.getString(R.string.task_action_open), openApp)
                .build(),
        )
    }

    fun clear() {
        mgr.cancel(ID_RUNNING)
        mgr.cancel(ID_DONE)
        lastText = null
    }

    /**
     * Best-effort bring-to-front. Works while the app has an AccessibilityService
     * enabled (the normal case here), which is one of the documented exemptions
     * from the Android 10+ background-activity-start restriction. Otherwise the
     * notification remains the reliable path, so failures are swallowed.
     */
    fun bringToFront(): Boolean = try {
        ctx.startActivity(
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        )
        true
    } catch (t: Throwable) {
        false
    }

    private fun base(channel: String) = NotificationCompat.Builder(ctx, channel)
        .setContentIntent(openApp)
        .setPriority(NotificationCompat.PRIORITY_LOW)

    private fun post(id: Int, n: android.app.Notification) {
        // Notifications are a convenience; a missing POST_NOTIFICATIONS grant on
        // Android 13+ must never break the agent run itself.
        runCatching { mgr.notify(id, n) }
    }

    companion object {
        private const val CHANNEL_RUNNING = "chinai3_task_running"
        private const val CHANNEL_DONE = "chinai3_task_done"
        private const val ID_RUNNING = 1002
        private const val ID_DONE = 1003
    }
}
