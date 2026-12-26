package com.chinai3.android.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "完成后切回 ChinAI3，但播放类除外" — getting this wrong in either direction is
 * bad: return too eagerly and the user is yanked out of a video they just
 * started; return too rarely and they are left staring at a random app.
 */
class KeepFocusTest {

    private fun act(name: String, args: String = "{}") = name to args

    @Test
    fun `a plain task should hand focus back`() {
        assertFalse(
            KeepFocus.shouldStay(
                listOf(act("launchApp", """{"app":"设置"}"""), act("tapText", """{"text":"电池"}""")),
                "已经打开设置里的电池页面了。",
            )
        )
    }

    @Test
    fun `opening a video app stays put`() {
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("launchApp", """{"app":"抖音"}""")),
                "已打开抖音。",
            )
        )
    }

    @Test
    fun `opening by package name stays put too`() {
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("launchApp", """{"pkg":"tv.danmaku.bili"}""")),
                "已打开。",
            )
        )
    }

    @Test
    fun `media transport keys stay put`() {
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("press", """{"key":"media_play_pause"}""")),
                "已暂停。",
            )
        )
    }

    @Test
    fun `a non-media press does not`() {
        assertFalse(
            KeepFocus.shouldStay(listOf(act("press", """{"key":"back"}""")), "已返回。")
        )
    }

    @Test
    fun `opening a video site in the browser stays put`() {
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("openUrl", """{"url":"https://www.bilibili.com/video/BV1"}""")),
                "已打开。",
            )
        )
    }

    @Test
    fun `an ordinary site does not`() {
        assertFalse(
            KeepFocus.shouldStay(
                listOf(act("openUrl", """{"url":"https://example.com/report"}""")),
                "已打开。",
            )
        )
    }

    @Test
    fun `the model saying it started playback is enough`() {
        assertFalse(
            KeepFocus.shouldStay(
                listOf(act("tapText", """{"text":"播放"}""")),
                "已经播放在放了。",   // no hint word
            )
        )
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("tapText", """{"text":"播放"}""")),
                "视频正在播放，你可以看了。",
            )
        )
    }

    @Test
    fun `a music app by Chinese label stays put`() {
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("launchApp", """{"app":"网易云音乐"}""")),
                "已打开网易云音乐。",
            )
        )
    }

    @Test
    fun `an empty action list with a neutral answer hands focus back`() {
        assertFalse(KeepFocus.shouldStay(emptyList(), "好的，已经完成了。"))
    }

    @Test
    fun `arguments are matched without needing a json parser`() {
        // Deliberately loose: the args come straight off the wire and may carry
        // escapes or extra fields.
        assertTrue(
            KeepFocus.shouldStay(
                listOf(act("launchApp", """{"app": "抖音", "extra": 1}""")),
                "",
            )
        )
    }

    // ---------------------------------------------- 模型自己的决定说了算

    @Test
    fun `the model's explicit return wins over a media heuristic`() {
        // It said come back — even though a video was left playing. Maybe it
        // needs to ask something; that outranks the media guess.
        assertTrue(resolveReturnFocus(decision = true, leftSomethingRunning = true))
    }

    @Test
    fun `the model's explicit stay wins over the default`() {
        assertFalse(resolveReturnFocus(decision = false, leftSomethingRunning = false))
    }

    @Test
    fun `no decision falls back to the old heuristic`() {
        assertTrue(resolveReturnFocus(decision = null, leftSomethingRunning = false))
        assertFalse(resolveReturnFocus(decision = null, leftSomethingRunning = true))
    }

}
