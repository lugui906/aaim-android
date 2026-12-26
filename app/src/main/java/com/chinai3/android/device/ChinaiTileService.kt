package com.chinai3.android.device

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.chinai3.android.MainActivity

/**
 * 「快捷设置」里的 ChinAI3 磁贴.
 *
 * 走的是**能用的那条老路**：前台服务 + 应用悬浮窗（TYPE_APPLICATION_OVERLAY）。
 * 需要「显示在其他应用上层」；没授权就跳系统开关页，而不是静默失败。
 */
class ChinaiTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        render()
    }

    override fun onClick() {
        super.onClick()
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先允许 Aaim 显示在其他应用上层", Toast.LENGTH_LONG).show()
            openOverlaySettings()
            return
        }
        // 磁贴是开关：显示着就关（并记住"用户不要"），没显示就开（并记住"用户要"）。
        val showing = com.chinai3.android.device.FloatingOverlay.shown
        try {
            val i = Intent(this, OverlayService::class.java)
                .setAction(if (showing) OverlayService.ACTION_CLOSE else OverlayService.ACTION_PANEL)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
            else startService(i)
            OverlayPrefs.setEnabled(this, !showing)
        } catch (t: Throwable) {
            Toast.makeText(this, "无法启动悬浮窗：${t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
        Handler(Looper.getMainLooper()).postDelayed({ render() }, 400)
    }

    private fun render() {
        val t = qsTile ?: return
        t.state = Tile.STATE_INACTIVE
        t.label = "Aaim"
        t.updateTile()
    }

    private fun openOverlaySettings() {
        val i = Intent(
            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:$packageName"),
        ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    @Suppress("unused")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }
}
