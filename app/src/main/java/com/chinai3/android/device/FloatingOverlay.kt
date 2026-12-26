package com.chinai3.android.device

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.chinai3.android.MainActivity
import org.json.JSONObject

/**
 * 悬浮条宿主.
 *
 * 只有一个胶囊：状态点 + 「ChinAI3」按钮。没有面板、没有输入框、没有 WebView。
 * 窗口永远不可聚焦、不参与无障碍树，所以不会影响 AI 读屏。
 */
class FloatingOverlay(private val ctx: Context) {

    private val wm: WindowManager = ctx.getSystemService(WindowManager::class.java)
    private val ui = Handler(Looper.getMainLooper())
    private val poller = Handler(Looper.getMainLooper())

    private var pill: OverlayPill? = null
    private var lp: WindowManager.LayoutParams? = null

    private val prefs = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)

    val visible: Boolean get() = pill != null

    private val baseType: Int =
        if (ctx is android.accessibilityservice.AccessibilityService) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

    fun show() {
        if (pill != null) return
        val view = OverlayPill(ctx).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setOnTouchListener(DragTap())
        }
        val dp = ctx.resources.displayMetrics.density
        val metrics = ctx.resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            baseType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 记住上次的位置（第一次出现时贴右侧、屏幕中部）。
            val savedX = prefs.getInt("pill_x", -1)
            val savedY = prefs.getInt("pill_y", -1)
            x = if (savedX >= 0) savedX.coerceIn(0, metrics.widthPixels - (170 * dp).toInt())
            else (metrics.widthPixels - (170 * dp).toInt()).coerceAtLeast(0)
            y = if (savedY >= 0) savedY.coerceIn(0, metrics.heightPixels - (48 * dp).toInt())
            else (metrics.heightPixels / 2)
        }

        runCatching {
            wm.addView(view, params)
            pill = view
            lp = params
            shown = true
            startPolling()
        }.onFailure {
            Log.e(TAG, "add pill failed", it)
            android.widget.Toast.makeText(
                ctx, "无法显示悬浮条：${it.javaClass.simpleName}",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun hide() {
        stopPolling()
        pill?.let { v -> runCatching { wm.removeView(v) } }
        pill = null
        lp = null
        shown = false
    }

    fun toggle() {
        if (visible) hide() else show()
    }

    /** 拖动整条；没拖动就是"回到 ChinAI3"。 */
    private inner class DragTap : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false

        override fun onTouch(v: View, e: android.view.MotionEvent): Boolean {
            val p = lp ?: return false
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = p.x; startY = p.y
                    moved = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (Math.abs(dx) + Math.abs(dy) > ctx.resources.displayMetrics.density * 8) moved = true
                    val m = ctx.resources.displayMetrics
                    p.x = (startX + dx.toInt()).coerceIn(0, (m.widthPixels - p.width).coerceAtLeast(0))
                    p.y = (startY + dy.toInt()).coerceIn(0, (m.heightPixels - p.height).coerceAtLeast(0))
                    runCatching { wm.updateViewLayout(v, p) }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    // 松手即记住位置；下次（包括重启后）回到原地。
                    prefs.edit().putInt("pill_x", p.x).putInt("pill_y", p.y).apply()
                    if (!moved) openApp()
                }
            }
            return true
        }
    }

    private fun openApp() {
        runCatching {
            ctx.startActivity(
                Intent(ctx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
            )
        }
        // 不收起：回到 App 之后它还在，随时能看到状态、也能再点回主界面。
        // 想移除就点磁贴（磁贴是开关）。
    }

    // ---------------------------------------------------------------- status

    private fun startPolling() {
        stopPolling()
        val tick = object : Runnable {
            override fun run() {
                val v = pill ?: return
                Thread {
                    val st = fetch()
                    ui.post { pill?.setState(st.first, st.second) }
                }.apply { isDaemon = true }.start()
                poller.postDelayed(this, 2500L)
            }
        }
        poller.post(tick)
    }

    private fun stopPolling() = poller.removeCallbacksAndMessages(null)

    private fun fetch(): Pair<Boolean, Boolean> = try {
        val conn = (java.net.URL("http://127.0.0.1:8731/api/turn/state")
            .openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 2000
            readTimeout = 2000
        }
        val body = conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
        val o = JSONObject(body)
        o.optBoolean("running") to o.optBoolean("failed")
    } catch (t: Throwable) {
        false to false
    }

    companion object {
        private const val TAG = "FloatingOverlay"

        /** 磁贴用它决定"显示"还是"收起"（进程内状态，够用）。 */
        @Volatile
        var shown: Boolean = false
    }
}
