package com.chinai3.android.agent

/**
 * Decides whether ChinAI3 should pull itself back to the foreground when a turn
 * finishes.
 *
 * The rule the user asked for: come back, EXCEPT when the point of the task was
 * to leave something running — a video, music, a live stream. Yanking the user
 * out of a video they just started is worse than not returning at all.
 */
object KeepFocus {

    /** Packages whose whole purpose is to keep playing after the task ends. */
    private val MEDIA_PACKAGES = setOf(
        "com.ss.android.ugc.aweme",      // 抖音
        "com.smile.gifmaker",            // 快手
        "tv.danmaku.bili",               // 哔哩哔哩
        "com.tencent.qqlive",            // 腾讯视频
        "com.qiyi.video",                // 爱奇艺
        "com.youku.phone",               // 优酷
        "com.hunantv.imgo.activity",     // 芒果
        "com.netease.cloudmusic",        // 网易云音乐
        "com.tencent.qqmusic",           // QQ 音乐
        "com.ximalaya.ting.android",     // 喜马拉雅
        "com.google.android.youtube",
        "com.android.chrome",            // 视频网站多在浏览器里看
    )

    /** Words that mean "the task ended in playback". */
    private val MEDIA_LABEL_HINTS = listOf(
        "抖音", "快手", "哔哩", "b站", "B站", "视频", "音乐", "播放器", "直播",
        "网易云", "qq音乐", "QQ音乐", "喜马拉雅", "youtube", "YouTube",
    )

    /** Verbs that mean the model believes playback is in progress. */
    private val PLAYING_HINTS = listOf(
        "正在播放", "播放中", "开始播放", "已播放", "playing", "正在播",
    )

    /**
     * @param actions the last few tool calls of the finished turn, as
     *   (tool name, raw arguments JSON)
     */
    fun shouldStay(actions: List<Pair<String, String>>, lastText: String): Boolean {
        for ((name, args) in actions) {
            when (name) {
                "press" -> {
                    // Media transport keys: the user is controlling playback.
                    val k = args.lowercase()
                    if (k.contains("media") || k.contains("play") || k.contains("pause")) {
                        return true
                    }
                }
                "launchApp" -> {
                    val app = field(args, "app") ?: field(args, "pkg") ?: ""
                    if (app.isNotBlank()) {
                        if (MEDIA_PACKAGES.any { app.equals(it, ignoreCase = true) }) return true
                        if (MEDIA_LABEL_HINTS.any { app.contains(it, ignoreCase = true) }) return true
                    }
                }
                "openUrl" -> {
                    val url = (field(args, "url") ?: "").lowercase()
                    if (listOf("youtube", "bilibili", "iqiyi", "youku", "douyin",
                               "music.163", "y.qq.com", "video").any { url.contains(it) }) {
                        return true
                    }
                }
            }
        }
        // The model says it left something playing.
        if (PLAYING_HINTS.any { lastText.contains(it, ignoreCase = true) }) return true
        return false
    }

    /** Reads a flat string field out of a raw arguments JSON, without a parser. */
    private fun field(json: String, key: String): String? {
        val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]*)\"").find(json)
        return m?.groupValues?.get(1)
    }
}

/**
 * Final say on coming back to ChinAI3.
 *
 * The model's own `decide_focus` call wins — it is the only thing that knows
 * whether it stopped to ask a question or hit a wall. The old action/text
 * heuristic is only a fallback for turns that ended without a decision (crash,
 * manual stop, empty reply), where "come back" is the safer default.
 */
internal fun resolveReturnFocus(decision: Boolean?, leftSomethingRunning: Boolean): Boolean =
    decision ?: !leftSomethingRunning
