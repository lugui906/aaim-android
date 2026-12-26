package com.chinai3.android.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val TAG = "A11y"

/**
 * The agent's HANDS.
 *
 * On Android there is exactly one unrooted, non-instrumented way to inject a
 * touch — AccessibilityService.dispatchGesture. This is structurally the same
 * role AT-SPI played on the desktop, but note the deliberate asymmetry with the
 * desktop design: we do NOT use the node tree as the primary way to understand
 * the screen (see ScreenCapture + Ocr). The tree is an optional aid only, so
 * that revoking this permission degrades precision input, not the whole agent.
 *
 * Every method is a no-op-with-result when the service is disabled, never a crash.
 */
class AgentAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance?.let { it.enabled } == true

        fun ctx(): Context? = instance?.applicationContext
    }

    var enabled: Boolean = false
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        enabled = true
        Log.i(TAG, "accessibility service connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        enabled = false
        instance = null
        Log.i(TAG, "accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    // ---------------------------------------------------------------- gestures

    suspend fun tap(x: Int, y: Int, durationMs: Long = 60): Boolean {
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(p, 0L, durationMs)
    }

    suspend fun longPress(x: Int, y: Int, durationMs: Long = 800): Boolean {
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(p, 0L, durationMs)
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 320): Boolean {
        val p = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return dispatch(p, durationMs, durationMs)
    }

    suspend fun scroll(x: Int, y: Int, direction: String, amount: Float = 0.55f): Boolean {
        val h = screenHeight()
        val dy = (h * amount).toInt().coerceAtLeast(120)
        val cx = x.coerceIn(1, screenWidth() - 1)
        val down = direction.equals("down", true) || direction.equals("up", true) &&
                direction.equals("forward", true)
        // "scroll down the page" = content moves up = finger moves up
        val from = if (down) cy2() + dy else cy2() - dy
        val to = if (down) cy2() - dy else cy2() + dy
        val p = Path().apply {
            moveTo(cx.toFloat(), from.toFloat())
            lineTo(cx.toFloat(), to.toFloat())
        }
        return dispatch(p, 300L, 300L)
    }

    private fun cy2() = screenHeight() / 2

    private suspend fun dispatch(path: Path, willContinueMs: Long, totalMs: Long): Boolean {
        val svc = instance ?: return false
        if (!svc.enabled) return false
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, totalMs.coerceAtLeast(50)))
            .build()
        return withTimeoutOrNull(2500L) {
            suspendCancellableCoroutine { cont ->
                val cb = object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) { cont.resume(true) }
                    override fun onCancelled(g: GestureDescription?) { cont.resume(false) }
                }
                @Suppress("DEPRECATION")
                val ok = svc.dispatchGesture(gesture, cb, Handler(Looper.getMainLooper()))
                if (!ok) cont.resume(false)
            }
        } ?: false
    }

    // ------------------------------------------------------------ global keys

    fun globalAction(which: String): Boolean {
        val svc = instance ?: return false
        val id = when (which.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_menu" -> GLOBAL_ACTION_POWER_DIALOG
            else -> return false
        }
        return svc.performGlobalAction(id)
    }

    // --------------------------------------------------------------- tree aid

    /**
     * OPTIONAL aid only. Returns a flat, depth-limited dump of the current window.
     * The agent prompt treats this as a hint, never as ground truth.
     */
    fun dumpTree(maxNodes: Int = 220): String {
        val root = activeRoot() ?: return "[]"
        val sb = StringBuilder()
        var count = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || count >= maxNodes || depth > 14) return
            count++
            val id = n.viewIdResourceName
            val text = n.text?.toString().orEmpty()
            val desc = n.contentDescription?.toString().orEmpty()
            val clickable = n.isClickable
            val editable = n.isEditable
            val checked = n.isChecked
            val pkg = n.packageName?.toString().orEmpty()
            val cls = n.className?.toString().orEmpty()
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (id.isNotEmpty() || text.isNotEmpty() || desc.isNotEmpty() || clickable || editable) {
                sb.append("  ".repeat(depth))
                sb.append(cls.substringAfterLast('.'))
                if (id.isNotEmpty()) sb.append(" #").append(id.substringAfterLast('/'))
                if (text.isNotEmpty()) sb.append(" text=\"").append(text.take(80)).append('"')
                if (desc.isNotEmpty()) sb.append(" desc=\"").append(desc.take(80)).append('"')
                if (clickable) sb.append(" [clickable]")
                if (editable) sb.append(" [editable]")
                if (checked) sb.append(" [checked]")
                if (r.width() > 0) sb.append(" @(").append(r.centerX()).append(',').append(r.centerY()).append(')')
                if (pkg.isNotEmpty()) sb.append(" pkg=").append(pkg)
                sb.append('\n')
            }
            for (i in 0 until n.childCount) {
                walk(n.getChild(i), depth + 1)
                if (count >= maxNodes) break
            }
        }
        walk(root, 0)
        return sb.toString()
    }

    fun screenWidth(): Int = instance?.resources?.displayMetrics?.widthPixels ?: 1080
    fun screenHeight(): Int = instance?.resources?.displayMetrics?.heightPixels ?: 1920

    /** Result of [readScreen]: the text plus how informative the tree was. */
    data class ScreenReading(
        val text: String,
        val nodeCount: Int,
        val actionableCount: Int,
        val textCount: Int,
        /** 因为节点数/字数上限被截断了。调用方必须把这件事告诉模型。 */
        val truncated: Boolean = false,
        /** 实际写进 text 的控件行数。 */
        val emitted: Int = 0,
    ) {
        /**
         * Whether the tree is worth trusting for this screen. A canvas game, a
         * video player or a WebView that renders to one node yields almost
         * nothing, and the caller should fall back to the screenshot instead.
         */
        val isInformative: Boolean
            get() = textCount >= 3 || actionableCount >= 3
    }

    /**
     * Reads the screen through the accessibility tree — the agent's PRIMARY
     * eyes, because it is exact: real labels, real bounds, real clickability.
     *
     * Output is deliberately compact and action-oriented: every line that can be
     * tapped is marked, and coordinates are the tap point. A screenshot costs a
     * vision round-trip and a megabyte; this costs a string.
     */
    /**
     * @param maxNodes 访问上限。纯容器节点也计数，所以它只是个粗糙的保险丝。
     * @param maxChars 输出字数上限——**真正的成本在这里**，按它截断比按节点数公平。
     */
    fun readScreen(maxNodes: Int = 1200, maxChars: Int = 20_000): ScreenReading {
        val root = activeRoot()
            ?: return ScreenReading("", 0, 0, 0)
        val sb = StringBuilder()
        var nodes = 0
        var actionable = 0
        var texts = 0
        var emitted = 0
        var truncated = false

        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 20) return
            if (nodes >= maxNodes || sb.length >= maxChars) {
                truncated = true
                return
            }
            nodes++

            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            val label = text.ifBlank { desc }
            val clickable = n.isClickable || n.isLongClickable
            val editable = n.isEditable
            val scrollable = n.isScrollable
            val checked = n.isChecked
            val r = Rect().also { n.getBoundsInScreen(it) }
            val onScreen = r.width() > 1 && r.height() > 1

            val interesting = label.isNotEmpty() || clickable || editable || scrollable
            if (interesting && onScreen) {
                if (label.isNotEmpty()) texts++
                if (clickable) actionable++
                emitted++
                sb.append("  ".repeat(minOf(depth, 8)))
                // Prefer the human label; fall back to the widget role.
                if (label.isNotEmpty()) {
                    sb.append('"').append(label.take(70)).append('"')
                } else {
                    sb.append(n.className?.toString()?.substringAfterLast('.') ?: "节点")
                }
                if (clickable) sb.append(" [可点]")
                if (editable) sb.append(" [可输入]")
                if (scrollable) sb.append(" [可滚动]")
                if (checked) sb.append(" [已选]")
                if (n.isEnabled) Unit else sb.append(" [禁用]")
                sb.append(" @(").append(r.centerX()).append(',').append(r.centerY()).append(')')
                sb.append('\n')
            }

            for (i in 0 until n.childCount) {
                walk(n.getChild(i), depth + 1)
                if (nodes >= maxNodes || sb.length >= maxChars) {
                    truncated = true
                    break
                }
            }
        }

        walk(root, 0)
        return ScreenReading(sb.toString(), nodes, actionable, texts, truncated, emitted)
    }

    /**
     * 当前"真正的"活动窗口根节点.
     *
     * 悬浮小窗是本应用的 `TYPE_APPLICATION_OVERLAY`，它会成为 active window，
     * 于是 `rootInActiveWindow` 可能返回**我们自己的小窗**（空壳）。
     *
     * 注意：**不能按包名过滤**——ChinAI3 自己的主界面也是这个包，按包名跳过会把
     * "AI 读自己的 App" 一并禁掉。判断依据改成"这个窗口有没有可读内容"：
     * 浮窗的 WebView 被标记为不参与无障碍，取到的根节点是空的，跳过它即可。
     */
    fun activeRoot(): AccessibilityNodeInfo? {
        val svc = instance ?: return null
        val active = runCatching { svc.rootInActiveWindow }.getOrNull()
        if (active != null && hasContent(active)) return active

        val wins = runCatching { svc.windows }.getOrDefault(emptyList())
        // Application windows first: a bare `windows` walk can land on the status
        // bar or the notification shade, which is never what the agent meant.
        val ordered = wins.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION } +
            wins.filter { it.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
        val better = ordered.asSequence()
            .mapNotNull { w -> runCatching { w.root }.getOrNull() }
            .firstOrNull { hasContent(it) }
        return better ?: active
    }

    private fun hasContent(n: AccessibilityNodeInfo): Boolean =
        n.childCount > 0 ||
            !n.text.isNullOrEmpty() ||
            !n.contentDescription.isNullOrEmpty()

    /** Foreground app package, straight from the tree. */    /** Foreground app package, straight from the tree. */
    fun foregroundPackage(): String =
        runCatching { activeRoot()?.packageName?.toString().orEmpty() }
            .getOrDefault("")

    /** A tappable thing found in the accessibility tree. */
    data class NodeHit(
        val label: String,
        val x: Int,
        val y: Int,
        val clickable: Boolean,
    )

    /**
     * Finds a node by its visible label — exact match first, then substring.
     *
     * This is why the tree beats OCR for tapping: the label is the app's own
     * string (no recognition error), and the bounds are the real widget bounds,
     * so the tap lands on the centre of the control rather than the centre of a
     * text blob. When the label sits on a non-clickable child, the nearest
     * clickable ancestor is used, because that is what actually receives taps.
     */
    fun findNodeByText(needle: String): NodeHit? {
        val root = activeRoot() ?: return null
        val want = needle.trim()
        if (want.isEmpty()) return null

        var exact: NodeHit? = null
        var partial: NodeHit? = null

        fun labelOf(n: AccessibilityNodeInfo): String =
            n.text?.toString()?.trim().orEmpty()
                .ifBlank { n.contentDescription?.toString()?.trim().orEmpty() }

        fun visit(n: AccessibilityNodeInfo?) {
            if (n == null || exact != null) return
            val label = labelOf(n)
            if (label.isNotEmpty()) {
                val target = nearestClickable(n) ?: n
                val r = Rect().also { target.getBoundsInScreen(it) }
                if (r.width() > 1 && r.height() > 1) {
                    val hit = NodeHit(label, r.centerX(), r.centerY(), target.isClickable)
                    when {
                        label.equals(want, ignoreCase = true) -> exact = hit
                        partial == null && label.contains(want, ignoreCase = true) -> partial = hit
                    }
                }
            }
            for (i in 0 until n.childCount) visit(n.getChild(i))
        }
        visit(root)
        return exact ?: partial
    }

    /**
     * Types [text] into the first editable node in the active window.
     *
     * Used by the keyguard password field. Returns false when there is no
     * editable node — a PIN pad is a grid of buttons, not a text field, so the
     * caller falls back to tapping digits.
     */
    fun setTextOnEditable(text: String): Boolean {
        val root = activeRoot() ?: return false
        var target: AccessibilityNodeInfo? = null

        fun visit(n: AccessibilityNodeInfo?) {
            if (n == null || target != null) return
            if (n.isEditable) {
                target = n
                return
            }
            for (i in 0 until n.childCount) visit(n.getChild(i))
        }
        visit(root)

        val node = target ?: return false
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text,
            )
        }
        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
    }

    /**
     * Presses the confirm/enter key of whatever input is on screen.
     *
     * The keyguard's labels differ per OEM and locale, so this tries the common
     * ones and then falls back to the IME enter action on the focused field.
     */
    suspend fun pressConfirm(): Boolean {
        for (label in listOf("确认", "完成", "确定", "解锁", "Enter", "Done", "OK", "→", "✓", "⏎")) {
            val hit = runCatching { findNodeByText(label) }.getOrNull() ?: continue
            if (runCatching { tap(hit.x, hit.y) }.getOrDefault(false)) return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val root = activeRoot() ?: return false
            var editable: AccessibilityNodeInfo? = null
            fun visit(n: AccessibilityNodeInfo?) {
                if (n == null || editable != null) return
                if (n.isEditable) { editable = n; return }
                for (i in 0 until n.childCount) visit(n.getChild(i))
            }
            visit(root)
            return runCatching {
                editable?.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id,
                ) ?: false
            }.getOrDefault(false)
        }
        return false
    }

    /** Bounds of the nearest clickable ancestor (or own bounds) in screen coords. */
    private fun nearestClickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) return cur
            cur = cur.parent
            depth++
        }
        return null
    }
}