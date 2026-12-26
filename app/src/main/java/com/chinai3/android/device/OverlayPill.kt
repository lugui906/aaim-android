package com.chinai3.android.device

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 悬浮条：一个黑色半透明胶囊，里面只有状态点和「ChinAI3」按钮.
 *
 * 这是"简化到不能再简单"的版本：
 *  - 不显示对话、不提供输入框（那些回主界面做）；
 *  - 只回答一件事——现在忙不忙（灰=空闲，绿=运行中，红=失败）；
 *  - 点一下回 ChinAI3。
 *
 * 窗口本身永远是 `FLAG_NOT_FOCUSABLE`，也不参与无障碍树，所以不会抢焦点。
 */
class OverlayPill(ctx: Context) : LinearLayout(ctx) {

    private val dp = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    private val dot = View(ctx)
    private val label = TextView(ctx)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(px(12), px(7), px(14), px(7))
        background = GradientDrawable().apply {
            cornerRadius = px(24).toFloat()
            setColor(0xCC000000.toInt())
            setStroke(px(1), 0x33FFFFFF)
        }

        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF9AA4B5.toInt())
        }
        addView(dot, LayoutParams(px(8), px(8)).apply { rightMargin = px(8) })

        label.text = "Aaim"
        label.setTextColor(0xFFE8EAF0.toInt())
        label.textSize = 12f
        addView(label)
    }

    fun setState(running: Boolean, failed: Boolean) {
        val color = when {
            running -> 0xFF43E07A.toInt()
            failed -> 0xFFFF6B6B.toInt()
            else -> 0xFF9AA4B5.toInt()
        }
        (dot.background as? GradientDrawable)?.let {
            it.setColor(color)
            dot.background = it
        }
    }
}
