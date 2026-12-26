package com.chinai3.android.device

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.chinai3.android.MainActivity
import com.chinai3.android.R

/**
 * 状态栏 / 实况窗胶囊.
 *
 * 这是 Android 对"灵动岛"的官方形态：**promoted ongoing notification**。
 * Android 16 起，`Notification.Builder.setShortCriticalText()` 的内容会显示在
 * 状态栏的小胶囊里（文档原文：*designed exclusively for the compact representation
 * (hereafter "chip")*），最多 7 个字符，超出部分不保证显示。
 *
 * 所以这里不画任何悬浮控件：Agent 在跑的时候发一条进行中的通知，状态栏就有了胶囊；
 * 跑完（成功）就撤掉，失败则留一条"失败"直到用户点开。
 */
object StatusNotifier {

    private const val CHANNEL = "chinai3_status"
    private const val ID = 1010

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "AI 状态", NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
    }

    private fun open(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 2,
        Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** chip 上最多 7 个字符，只够放状态。 */
    private fun chipText(running: Boolean, failed: Boolean): String = when {
        running -> "进行中"
        failed -> "失败"
        else -> "空闲"
    }

    private fun build(ctx: Context, text: String, running: Boolean, failed: Boolean): android.app.Notification {
        val open = open(ctx)
        val chip = chipText(running, failed)

        if (Build.VERSION.SDK_INT >= 36) {
            val b = android.app.Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Aaim")
                .setContentText(text)
                .setOngoing(running)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
            // compileSdk 是 35：这一句只能反射调用，Android 16+ 才生效。
            runCatching {
                android.app.Notification.Builder::class.java
                    .getMethod("setShortCriticalText", String::class.java)
                    .invoke(b, chip)
            }
            return b.build()
        }

        return NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Aaim")
            .setContentText(text)
            .setSubText(chip)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(running)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .build()
    }

    private fun post(ctx: Context, text: String, running: Boolean, failed: Boolean) {
        ensureChannel(ctx)
        runCatching {
            ctx.getSystemService(NotificationManager::class.java)
                ?.notify(ID, build(ctx, text, running, failed))
        }
    }

    fun running(ctx: Context, step: String = "") = post(
        ctx,
        if (step.isBlank()) "正在思考…" else "正在操作：$step",
        true,
        false,
    )

    fun finish(ctx: Context, ok: Boolean) {
        if (ok) {
            runCatching {
                ctx.getSystemService(NotificationManager::class.java)?.cancel(ID)
            }
        } else {
            post(ctx, "上一轮执行失败 · 点按打开", false, true)
        }
    }

    /** 收到局域网消息：单条通知，点开进 App。 */
    fun incoming(ctx: Context, from: String, text: String) {
        ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(com.chinai3.android.R.mipmap.ic_launcher)
            .setContentTitle("来自 $from 的局域网消息")
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open(ctx))
            .build()
        runCatching {
            ctx.getSystemService(android.app.NotificationManager::class.java)
                ?.notify(ID + 1, n)
        }
    }

    fun cancel(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(ID) }
    }
}
