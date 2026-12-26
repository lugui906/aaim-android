package com.chinai3.android

import android.app.Application
import com.chinai3.android.agent.AgentRuntime
import com.chinai3.android.device.CallController
import com.chinai3.android.device.ScreenCapture
import com.chinai3.android.device.ScheduleAlarmScheduler
import com.chinai3.android.device.Speaker
import com.chinai3.android.device.TaskNotifier
import com.chinai3.android.fs.MemoryStore
import com.chinai3.android.fs.Storage
import com.chinai3.android.server.JsonListStore
import com.chinai3.android.server.ApiServer

/**
 * Manual service-locator instead of Hilt: keeps the dependency graph visible and
 * avoids an annotation processor in an already-constrained build.
 */
class App : Application() {

    lateinit var storage: Storage
    lateinit var capture: ScreenCapture
    lateinit var agent: AgentRuntime
    lateinit var server: ApiServer
    lateinit var notifier: TaskNotifier
    lateinit var speaker: Speaker

    /** 接听 / 挂断 / 通话中说话。 */
    lateinit var calls: CallController

    /** Shared with the alarm receiver, which may run with no UI at all. */
    lateinit var schedule: JsonListStore

    /** 长期记忆 — the flat markdown entry list the agent maintains itself. */
    lateinit var memory: MemoryStore

    /**
     * True while MainActivity is resumed. The agent drives other apps, so it is
     * routinely in the background; this is how it knows whether to notify, and
     * whether bringing itself forward is even useful.
     */
    @Volatile
    var uiVisible: Boolean = false

    override fun onCreate() {
        super.onCreate()
        instance = this

        // 崩溃取证：闪退时把栈写进「下载」目录，不用连 adb 也能拿到现场。
        runCatching { CrashLog.install(this) }

        migrateCostControlDefaults()

        storage = Storage(this)
        schedule = JsonListStore(filesDir, "schedule.json")
        memory = MemoryStore(filesDir)
        capture = ScreenCapture(this)
        notifier = TaskNotifier(this)
        speaker = Speaker(this)
        calls = CallController(this)

        agent = AgentRuntime(this, storage, capture, memory)

        server = ApiServer(this, agent, storage, capture, speaker, schedule, memory)
        // Re-arm the schedule alarm: it is what lets a task fire with the
        // app closed, and it is cleared by a reboot.
        if (::schedule.isInitialized) ScheduleAlarmScheduler.reschedule(this)

        server.start()

        // Watch for incoming calls so 自动接听 can fire even when the UI is closed.
        calls.start()

        // 局域网发现：UDP 应答 + 旧数据保留在内存里。
        runCatching { com.chinai3.android.device.LanDiscovery.start(this) }
    }

    /**
     * 配置结构迁移：旧安装/覆盖重装时，一次性把成本控制恢复为默认开启。
     * 迁移写入 config_schema_version=2 后，用户之后在设置里显式关闭会被保留。
     */
    @Suppress("ApplySharedPref")
    private fun migrateCostControlDefaults() {
        val prefs = getSharedPreferences("chinai3", MODE_PRIVATE)
        if (prefs.getInt("config_schema_version", 1) < 2) {
            prefs.edit()
                .putBoolean("costlab_enabled", true)
                .putBoolean("costlab_cache", true)
                .putBoolean("costlab_prune", true)
                .putBoolean("costlab_reconstruct", true)
                .putInt("config_schema_version", 2)
                .commit()
        }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}