package com.chinai3.android.device

import android.content.Context

/**
 * 悬浮条的"用户开关".
 *
 * 为什么需要它：Agent 一开始跑就自动显示悬浮条（OverlayService.autoShow）。
 * 如果用户主动关掉了，下一轮任务又弹出来，那"关闭"就没意义了。
 * 所以关闭 = 记住一个偏好，autoShow 尊重它。
 */
object OverlayPrefs {

    private const val PREF = "chinai3"
    private const val KEY = "overlay_enabled"

    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }
}
