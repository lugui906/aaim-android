package com.chinai3.android.device

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.chinai3.android.R

/**
 * 悬浮窗宿主（普通 Service + 应用悬浮窗类型）.
 *
 * 之所以回到这条路：用户机器上「显示在其他应用上层」已经授权，旧包里能正常打开。
 * 把悬浮窗塞进无障碍服务虽然理论上不需要权限，但部分 ROM 会拒绝
 * `TYPE_ACCESSIBILITY_OVERLAY`，表现就是"点了没反应"。
 *
 * 这里只做三件事：转发命令、持有 [FloatingOverlay]、退出时清干净。
 */
class OverlayService : Service() {

    private var overlay: FloatingOverlay? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 前台服务：从磁贴/后台启动时，普通 startService 在 Android 8+ 会被拒绝。
        // 这一版和能用的旧包保持同一条路径。
        startForegroundCompat()
        overlay = FloatingOverlay(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "start action=${intent?.action}")
        val o = overlay ?: FloatingOverlay(this).also { overlay = it }
        runCatching {
            when (intent?.action) {
                ACTION_CLOSE -> {
                    // 用户主动关掉：记住这个选择，避免下次任务又自动弹出来。
                    OverlayPrefs.setEnabled(this, false)
                    stopSelf()
                }
                else -> {
                    OverlayPrefs.setEnabled(this, true)
                    o.show()
                }
            }
        }.onFailure {
            Log.e(TAG, "command failed", it)
            Toast.makeText(this, "悬浮窗失败：${it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { overlay?.hide() }
        overlay = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "悬浮窗", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
        }
        val pi = PendingIntent.getActivity(
            this, 1,
            Intent(this, com.chinai3.android.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Aaim 悬浮窗")
            .setContentText("正在显示")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID, n)
        }
    }

    companion object {
        private const val TAG = "OverlayService"

        /**
         * Agent 开始执行时自动把悬浮条叫出来（已经显示就什么都不做）。
         *
         * 没有悬浮窗权限、或系统拦住了后台启动前台服务，就安静地跳过——
         * 这只是"顺手显示个状态"，不该让一次任务因为界面起不来而失败。
         */
        fun autoShow(ctx: android.content.Context) {
            if (!OverlayPrefs.enabled(ctx)) return
            if (FloatingOverlay.shown) return
            if (!android.provider.Settings.canDrawOverlays(ctx)) return
            runCatching {
                val i = Intent(ctx, OverlayService::class.java).setAction(ACTION_PANEL)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            }.onFailure { Log.w(TAG, "autoShow failed", it) }
        }
        private const val CHANNEL = "chinai3_overlay"
        private const val ID = 1006
        const val ACTION_PANEL = "com.chinai3.android.action.OVERLAY_PANEL"
        const val ACTION_BALL = "com.chinai3.android.action.OVERLAY_BALL"
        const val ACTION_CLOSE = "com.chinai3.android.action.OVERLAY_CLOSE"
    }
}
