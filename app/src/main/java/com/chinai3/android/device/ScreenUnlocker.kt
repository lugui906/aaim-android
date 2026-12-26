package com.chinai3.android.device

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.runBlocking

/**
 * 用用户存下的锁屏密码把屏幕解开.
 *
 * A non-system app cannot ask the OS to unlock with a credential — the only
 * honest way is to *type it on the keyguard* the same way a person would, using
 * the accessibility service. That is what this does.
 *
 * Supports PIN and password keyguards. **Pattern locks are not supported**: there
 * is no text to tap, and drawing the pattern reliably from node bounds is not
 * something to guess at with the user's device.
 */
object ScreenUnlocker {

    private const val TAG = "ScreenUnlocker"

    sealed class Result {
        /** Already unlocked — nothing to do. */
        object NotLocked : Result()

        /** No secure keyguard; a swipe is enough, and the agent can do that itself. */
        object SwipeOnly : Result()

        object Unlocked : Result()

        /** No PIN stored, so the AI has nothing to type. */
        object NoPin : Result()

        data class Failed(val why: String) : Result()
    }

    fun unlock(ctx: Context): Result {
        val km = ctx.getSystemService(KeyguardManager::class.java)
            ?: return Result.Failed("系统没有 KeyguardManager")
        if (!km.isKeyguardLocked) return Result.NotLocked
        if (!km.isDeviceSecure) return Result.SwipeOnly

        val pin = SecureStore.getPin(ctx) ?: return Result.NoPin
        val svc = AgentAccessibilityService.instance
            ?: return Result.Failed("无障碍未开启，点不了锁屏键盘")

        // The keyguard window needs a moment after the screen is turned on.
        SystemClock.sleep(400)

        val typed = if (svc.setTextOnEditable(pin)) {
            // Password-style keyguard: one text field, set it in one go.
            true
        } else {
            // PIN pad: tap the digits in order, like a finger would.
            var ok = true
            for (ch in pin) {
                val hit = runCatching { svc.findNodeByText(ch.toString()) }.getOrNull()
                if (hit == null) { ok = false; break }
                runCatching { runBlocking { svc.tap(hit.x, hit.y, 40) } }
                SystemClock.sleep(110)
            }
            ok
        }
        if (!typed) {
            return Result.Failed("没找到锁屏输入区（可能是图案锁，或不支持这种锁屏）")
        }

        // PIN pads usually auto-submit at the right length; the confirm key is a
        // no-op otherwise, so try it either way.
        runCatching { runBlocking { svc.pressConfirm() } }

        val deadline = SystemClock.uptimeMillis() + 2500
        while (SystemClock.uptimeMillis() < deadline) {
            if (!km.isKeyguardLocked) return Result.Unlocked
            SystemClock.sleep(120)
        }
        Log.w(TAG, "still locked after typing the stored pin")
        return Result.Failed("密码输了但没解开——可能密码不对，或这台机器用的是图案锁")
    }

    /** One-line description for the agent, without ever echoing the PIN. */
    fun describe(r: Result): String = when (r) {
        Result.NotLocked -> "现在是解锁状态，不需要解锁。"
        Result.SwipeOnly -> "锁屏没有密码，直接 swipe 从底部上滑即可解锁，不需要密码。"
        Result.Unlocked -> "已用保存的锁屏密码解锁。"
        Result.NoPin -> "设备设了密码锁屏，但没存过密码。请让用户在「设置 → 权限与设备 → 锁屏解锁」里填一次。"
        is Result.Failed -> "解锁失败：${r.why}"
    }
}
