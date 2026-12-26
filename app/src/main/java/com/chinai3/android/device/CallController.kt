package com.chinai3.android.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import kotlinx.coroutines.runBlocking

/**
 * 接电话 / 挂电话.
 *
 * 只做"接通与挂断"这一层：通话内容由用户自己负责，App 不说话、也不录音。
 *
 *  - **接听**: `TelecomManager.acceptRingingCall()` with ANSWER_PHONE_CALLS, or a
 *    real tap on the system's 接听 button through the accessibility service.
 *  - **挂断**: `TelecomManager.endCall()`, same permission, same fallback.
 *  - **微信等应用内通话**: 没有 TelecomManager 通道，靠无障碍点它自己的按钮。
 *
 * 说话和听话曾经做过，但都只能是声学路径（扬声器→麦克风），且平台不允许把音频
 * 注入别人的通话——用户决定通话内容，这一层就不该假装能参与。
 */
class CallController(private val ctx: Context) {

    enum class State { IDLE, RINGING, OFFHOOK }

    @Volatile
    var state: State = State.IDLE
        private set

    private val telephony: TelephonyManager? =
        ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val telecom: TelecomManager? =
        ctx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
    private val audio: AudioManager? =
        ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val main = Handler(Looper.getMainLooper())

    /** Held so it is not garbage-collected; the type differs by API level. */
    private var listener: Any? = null

    private var answeredThisCall = false

    /**
     * A call that is not a cellular one — 微信语音/视频, WhatsApp, QQ…
     *
     * Two facts make this reliable: the telephony state stays IDLE (the modem is
     * not involved) and the app puts the audio system into MODE_IN_COMMUNICATION.
     */
    val voipActive: Boolean
        get() = state == State.IDLE &&
            runCatching { audio?.mode == AudioManager.MODE_IN_COMMUNICATION }.getOrDefault(false)

    /** True while either a system call or a VoIP call is connected. */
    val inCall: Boolean get() = state == State.OFFHOOK || voipActive

    private val prefs get() = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)

    /** Opt-in: 响铃约 2.6 秒后自己接听（不说话，内容由用户负责）。 */
    var autoAnswer: Boolean
        get() = prefs.getBoolean("call_auto_answer", false)
        set(v) = prefs.edit().putBoolean("call_auto_answer", v).apply()


    // ------------------------------------------------------------------ state

    fun start() {
        val tm = telephony ?: return
        if (listener != null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(s: Int) = applyState(s)
                }
                tm.registerTelephonyCallback(ctx.mainExecutor, cb)
                listener = cb
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        applyState(state)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
                listener = l
            }
        }.onFailure { Log.w(TAG, "cannot watch call state", it) }
    }

    private fun applyState(s: Int) {
        val next = when (s) {
            TelephonyManager.CALL_STATE_RINGING -> State.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> State.OFFHOOK
            else -> State.IDLE
        }
        val previous = state
        state = next
        if (next == State.IDLE) {
            answeredThisCall = false
            return
        }
        if (next == State.RINGING && previous != State.RINGING) {
            answeredThisCall = false
            maybeAutoAnswer()
        }
    }

    private fun maybeAutoAnswer() {
        if (!autoAnswer) return
        main.postDelayed({
            if (state != State.RINGING || answeredThisCall) return@postDelayed
            Log.i(TAG, "auto-answer: ${answer()}")
        }, 2600L)
    }

    // ---------------------------------------------------------------- actions

    fun canAnswer(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            ctx.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) ==
            PackageManager.PERMISSION_GRANTED

    fun canWatchState(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    fun answer(): String {
        if (state != State.RINGING) {
            // VoIP (微信 etc.): telephony state never changes and the audio mode
            // during *ringing* is MODE_RINGTONE, not MODE_IN_COMMUNICATION — so
            // the only reliable test is "is there a 接听 button on screen".
            val tapped = tapAnswerButton()
            if (!tapped.startsWith("ERROR")) return tapped
            return "ERROR: 现在没有可接的来电（当前状态：${label()}）。" +
                "如果刚响过，可能已经挂断或接听了；也可以先 read_screen() 确认界面。"
        }
        if (canAnswer()) {
            val ok = runCatching { telecom?.acceptRingingCall() }.isSuccess
            if (ok) {
                answeredThisCall = true
                return "已接听。"
            }
        }
        // Fallback: tap the system's answer button through accessibility.
        val svc = AgentAccessibilityService.instance
            ?: return "ERROR: 没有接听权限（ANSWER_PHONE_CALLS），无障碍也没开，接不了。"
        val hit = listOf("接听", "接听电话", "Answer", "Accept", "应答")
            .firstNotNullOfOrNull { runCatching { svc.findNodeByText(it) }.getOrNull() }
            ?: return "ERROR: 找不到「接听」按钮。可以先 read_screen() 看看当前界面。"
        runCatching { runBlocking { svc.tap(hit.x, hit.y) } }
        answeredThisCall = true
        return "已通过无障碍点击「${hit.label}」接听。"
    }

    /**
     * VoIP calls have no TelecomManager path — the app draws its own 接听 button.
     * Tapping it is exactly what a finger would do.
     */
    private fun tapAnswerButton(): String {
        val svc = AgentAccessibilityService.instance
            ?: return "ERROR: 无障碍未开启，点不了应用里的「接听」按钮。"
        val hit = listOf("接听", "接受", "Answer", "Accept", "接听电话", "视频通话")
            .firstNotNullOfOrNull { runCatching { svc.findNodeByText(it) }.getOrNull() }
            ?: return "ERROR: 当前界面找不到「接听」按钮。先 read_screen() 看看是什么界面。"
        runCatching { runBlocking { svc.tap(hit.x, hit.y) } }
        return "已通过无障碍点击「${hit.label}」接听。"
    }

    fun hangUp(): String {
        if (state == State.IDLE && !voipActive) return "ERROR: 现在没有通话。"
        if (state == State.OFFHOOK &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && canAnswer()
        ) {
            val ok = runCatching { telecom?.endCall() }.isSuccess
            if (ok) return "已挂断。"
        }
        val svc = AgentAccessibilityService.instance
            ?: return "ERROR: 没有挂断权限，无障碍也没开，挂不了。"
        val hit = listOf("挂断", "结束通话", "挂断电话", "End call", "Hang up")
            .firstNotNullOfOrNull { runCatching { svc.findNodeByText(it) }.getOrNull() }
            ?: return "ERROR: 找不到「挂断」按钮。"
        runCatching { runBlocking { svc.tap(hit.x, hit.y) } }
        return "已通过无障碍点击「${hit.label}」挂断。"
    }

    // ------------------------------------------------------------- diagnostics

    fun label(): String = when (state) {
        State.IDLE -> "空闲"
        State.RINGING -> "响铃（有来电）"
        State.OFFHOOK -> "通话中"
    }

    fun summary(): String = buildString {
        append("状态：").append(label())
        if (voipActive) append("（应用内通话，如微信）")
        append("；自动接听：").append(if (autoAnswer) "开" else "关")
        append("；接听/挂断权限：").append(if (canAnswer()) "有" else "无（用无障碍点按钮）")
        append("；来电状态监听权限：").append(if (canWatchState()) "有" else "无（可能看不到响铃）")
        append("；无障碍：").append(if (AgentAccessibilityService.isEnabled) "开" else "关")

    }

    private companion object {
        const val TAG = "CallController"
        const val DEFAULT_GREETING = "你好，我是机主的 AI 助手，他现在不方便接听，请先说话，我会转达。"
    }
}
