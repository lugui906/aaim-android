package com.chinai3.android.server

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.chinai3.android.agent.AgentRuntime
import com.chinai3.android.agent.Attachments
import com.chinai3.android.agent.SystemPrompt
import com.chinai3.android.device.AgentAccessibilityService
import com.chinai3.android.device.DeviceInfo
import com.chinai3.android.device.Ocr
import com.chinai3.android.device.ScheduleAlarmScheduler
import com.chinai3.android.device.ScreenCapture
import com.chinai3.android.device.Speaker
import com.chinai3.android.device.TaskNotifier
import com.chinai3.android.fs.MemoryStore
import com.chinai3.android.fs.Storage
import com.chinai3.android.plugin.PluginManager
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "ApiServer"

/** The single AI engine this app exposes; must match /api/config "engine". */
private const val ENGINE_ID = "agent"

/** System prompt for the memory summarizer (POST /api/memory/update). */
private const val MEMORY_SYSTEM = """
你在维护一份关于用户的长期记忆，供手机助手在以后对话时参考。
记忆的形式是一行一条的条目，每条一句话，简洁、具体、长期有用。

输出要求：
- 每行一条，以 "- " 开头，最多 5 条，每条不超过 80 字，不要编号、解释或代码块。
- 每条尽量带上日期前缀，格式 "- [YYYY-MM-DD] 内容"；标签可选。
- 只保留稳定、可复用的事实：偏好、习惯、常用软件、身份、重要约定。
- 不要记录一次性的临时内容、命令输出、文件全文或整段回答。
- 保留仍然成立的内容，合并重复，删掉过时项。
"""

private const val PORT = 8731

/**
 * Compatibility layer: reproduces the subset of the desktop Flask API that the
 * reused Web UI actually calls, plus Android-only endpoints the UI has no
 * concept of. Anything Windows-only is stubbed so the front-end degrades
 * gracefully instead of spraying console errors.
 */
private const val LAN_PORT = 8732

class ApiServer(
    private val ctx: Context,
    private val agent: AgentRuntime,
    private val storage: Storage,
    private val capture: ScreenCapture,
    private val speaker: Speaker,
    private val schedule: JsonListStore,
    private val memory: MemoryStore,
) {
    private val jsonFmt = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val info = DeviceInfo(ctx)
    private val ocr = Ocr()
    private val prefs = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)

    init {
        // 确保即使 API 路由先于 AgentRuntime 初始化，插件目录也已经准备好。
        runCatching { PluginManager.init(ctx) }
    }

    /** Set by /api/stop so the completion notification can say so honestly. */
    private val stopRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Outcome of the last chat turn, for the UI's auto-retry.
     *
     * This exists because the retry used to be decided by scanning the
     * assistant's TEXT for "出错" — so a model that merely wrote the word (e.g.
     * "如果题目出错了，那么我教你") triggered a pointless "继续". Whether a turn
     * actually failed is something the server knows and the model's prose cannot
     * fake, so it is reported as a fact with a sequence number.
     */
    /**
     * 两个界面共享的对话转录.
     *
     * The transcript used to live only inside the page (app.js keeps `messages`
     * in memory), so a message sent from the floating window never reached the
     * main chat and vice versa — the two UIs had separate conversations. The
     * server is the only place both can see, so it keeps the last turns and the
     * mini window reads/writes through it.
     *
     * `origin` tells them apart: "mini" turns get appended to the main page by
     * android-ui.js; "page" turns are already on screen and are only stored for
     * the mini window's context.
     */
    private val transcript = java.util.Collections.synchronizedList(ArrayList<kotlinx.serialization.json.JsonObject>())
    private val transcriptSeq = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * 本轮已经吐出的原始流.
     *
     * 页面是"一次性"消费 SSE 的：刷新/重开就等于断开，正在输出的半截内容就没了。
     * 这里把原始流留一份，页面重连时能从 /api/turn/state 里拿到并重新渲染。
     */
    private val turnRaw = StringBuilder()

    /** 当前步骤 + 最近几步，给悬浮窗用（Web UI 走流，不需要它）。 */
    @Volatile private var currentStep: String = ""
    private val recentSteps = java.util.Collections.synchronizedList(ArrayList<String>())

    private val lanInbox = java.util.Collections.synchronizedList(ArrayList<kotlinx.serialization.json.JsonObject>())
    private val lanSeq = java.util.concurrent.atomic.AtomicLong(0)

    @Volatile private var turnSeq = 0L
    @Volatile private var turnFailed = false
    @Volatile private var turnError = ""

    private var ctxShare = false
    private var convSeq = 1
    private var memInterval = "off"
    private var ctxMinutes = 10

    private val conversations = ArrayList<JsonObject>()
    private val history = HistoryStore(ctx.filesDir)
    private val favorites = JsonListStore(ctx.filesDir, "favorites.json")
    private val uploadDir = java.io.File(ctx.filesDir, "uploads").apply { mkdirs() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Only used to surface schedule runs; null is fine (e.g. in unit tests). */
    private val notifier: TaskNotifier?
        get() = (ctx.applicationContext as? com.chinai3.android.App)?.notifier

    fun start() {
        startScheduleTicker()
        startLanServer()
        UpdateChecker.start()
        Thread({
            try {
                embeddedServer(CIO, port = PORT, host = "127.0.0.1") {
                    install(CORS) {
                        anyHost()
                        allowHeaders { true }
                        allowNonSimpleContentTypes = true
                    }
                    install(ContentNegotiation) { json() }
                    routing { routes() }
                }.start(wait = true)
            } catch (t: Throwable) {
                Log.e(TAG, "server died", t)
            }
        }, "chinai3-http").apply { isDaemon = true }.start()
        Log.i(TAG, "http server on 127.0.0.1:$PORT")
    }

    // ------------------------------------------------------------------ routes

    private fun Route.routes() {

        // ---- static: the desktop front-end, served verbatim from assets ----
        get("/") { call.serveAsset("web/index.html", ContentType.Text.Html) }
        get("/index.html") { call.serveAsset("web/index.html", ContentType.Text.Html) }
        get("/app.js") { call.serveAsset("web/app.js", ContentType.Text.JavaScript) }
        get("/style.css") { call.serveAsset("web/style.css", ContentType.Text.CSS) }
        get("/favicon.ico") { call.respond(HttpStatusCode.NoContent) }

        // ---- 新版本检查（后台异步访问 aaim-up 仓库；这里只返回缓存） ----
        get("/api/update") {
            call.respond(UpdateChecker.status())
        }
        post("/api/open-url") {
            val url = call.safeObj().str("url").orEmpty().trim()
            val ok = if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                runCatching {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i)
                    true
                }.getOrDefault(false)
            } else false
            call.respond(buildJsonObject {
                put("ok", ok)
                if (!ok) put("error", "下载链接无效或无法打开")
            })
        }

        // Fallback for every other first-level file in assets/web.
        //
        // This is not a nicety. The Android presentation layer (android-ui.js and
        // android-ui.css) is injected into index.html at BUILD time, and having no
        // route for it meant the browser got a 404 for both, so the whole layer
        // silently did nothing: no subtask folding, no status line, no
        // auto-continue, no camera menu — and not one error anywhere to explain
        // why. Verify with tools/check-web-assets.py, which now fails the build if
        // a referenced asset has no route.
        // 悬浮窗用的迷你界面。与主界面共用同一个后端。
        get("/mini") { call.serveAsset("web/mini.html", ContentType.Text.Html) }

        get("/fonts/{file}") {
            val name = call.parameters["file"].orEmpty()
            if (name.isEmpty() || name.contains("..") || name.contains('/') || name.contains('\\')) {
                call.respond(HttpStatusCode.NotFound, "not found")
                return@get
            }
            call.serveAsset("web/fonts/$name", WebAssets.contentTypeFor(name))
        }

        get("/{file}") {
            val path = WebAssets.resolve(call.parameters["file"].orEmpty())
            if (path == null) {
                call.respond(HttpStatusCode.NotFound, "not found")
                return@get
            }
            call.serveAsset(path, WebAssets.contentTypeFor(path))
        }

        // ---- core agent ----
        post("/api/chat") { chat() }
        post("/api/stop") {
            stopRequested.set(true)
            agent.stop()
            (ctx.applicationContext as? com.chinai3.android.App)?.notifier?.clear()
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/reset") { agent.stop(); agent.resetPlan(); call.respond(buildJsonObject { put("ok", true) }) }

        // ---- Android 端与桌面版前端对齐的通用接口（避免余额查询等功能显示 404 not found） ----
        get("/api/quota") {
            val r = withContext(Dispatchers.IO) {
                com.chinai3.android.agent.Quota.fetch(agent.baseUrl, agent.apiKey, agent.modelName)
            }
            call.respond(buildJsonObject {
                put("ok", r.ok)
                put("provider", r.provider)
                put("message", r.message)
                put("currency", r.currency)
                r.available?.let { put("available", it) }
                put("items", buildJsonArray {
                    r.items.forEach { item ->
                        add(buildJsonObject {
                            put("label", item.label)
                            put("value", item.value)
                        })
                    }
                })
            })
        }
        get("/api/autostart") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("supported", false)
                put("enabled", false)
                put("message", "Android 由系统管理后台运行，不支持桌面开机自启")
            })
        }
        post("/api/autostart") {
            call.respond(buildJsonObject {
                put("ok", false)
                put("supported", false)
                put("enabled", false)
                put("error", "Android 由系统管理后台运行，不支持桌面开机自启")
            })
        }
        get("/api/logs") {
            val out = buildJsonArray {
                val dir = File(System.getProperty("user.home"), ".aaim/request-log")
                val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
                    ?.sortedByDescending { it.lastModified() }.orEmpty()
                val lines = files.firstOrNull()?.let { runCatching { it.readLines() }.getOrDefault(emptyList()) }.orEmpty()
                lines.takeLast(200).forEach { add(it) }
            }
            call.respond(buildJsonObject {
                put("path", "")
                put("lines", out)
            })
        }
        post("/api/logs/clear") {
            val dir = File(System.getProperty("user.home"), ".aaim/request-log")
            runCatching {
                dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.forEach { it.delete() }
            }
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/logs/client") {
            call.safeText()
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/pick-files") {
            // Android WebView 不能返回系统文件选择器原路径，让前端退回 <input type=file> 上传流程。
            call.respond(buildJsonObject { put("ok", false); put("canceled", false) })
        }
        get("/api/file") {
            val path = call.request.queryParameters["path"].orEmpty()
            val f = runCatching { File(path) }.getOrNull()
            if (f == null || !f.isFile || f.length() > 50L * 1024 * 1024) {
                call.respond(HttpStatusCode.NotFound, "file not found")
                return@get
            }
            val ext = f.extension.lowercase()
            val type = when (ext) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "bmp" -> "image/bmp"
                "svg" -> "image/svg+xml"
                "txt", "md", "log", "json", "kt", "java", "js", "py" -> "text/plain; charset=utf-8"
                "pdf" -> "application/pdf"
                else -> "application/octet-stream"
            }
            val bytes = runCatching { f.readBytes() }.getOrNull()
            if (bytes == null) { call.respond(HttpStatusCode.NotFound, "file not readable"); return@get }
            call.respondBytes(bytes, ContentType.parse(type))
        }
        post("/api/shutdown") { call.respond(buildJsonObject { put("ok", true); put("note", "Android 不支持退出桌面服务") }) }
        post("/api/ui/hello") { call.safeText(); call.respond(buildJsonObject { put("ok", true) }) }
        post("/api/ui/bye") { call.safeText(); call.respond(buildJsonObject { put("ok", true) }) }
        post("/api/window/minimize") { call.safeText(); call.respond(buildJsonObject { put("ok", true) }) }
        post("/api/window/restore") { call.safeText(); call.respond(buildJsonObject { put("ok", true) }) }

        // app.js does `models.forEach(m => { o.value = m; o.textContent = m })`
        // and `models.includes(saved)` — so this MUST be an array of plain
        // strings. Returning {id,label} objects made every entry render as
        // "[object Object]" and the saved model never match, which surfaced as
        // the UI's "（未检测到）" label.
        //
        // The list is whatever the CONFIGURED provider reports. This runs on page
        // load, so answer from cache immediately and let the settings panel do
        // the live fetch.
        // 两个界面共享的对话转录（since = 上次拿到的最大 seq）
        get("/api/live/transcript") {
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val list = synchronized(transcript) { transcript.toList() }
            call.respond(buildJsonObject {
                put("entries", buildJsonArray {
                    list.forEach { o ->
                        val seq = o.str("seq")?.toLongOrNull() ?: 0L
                        if (seq > since) add(o)
                    }
                })
                put("last", transcriptSeq.get())
            })
        }

        // Fact, not prose: did the last turn die on an exception?
        // The UI's auto-"继续" keys off this instead of grepping the answer text.
        get("/api/turn/state") {
            call.respond(buildJsonObject {
                put("seq", turnSeq)
                put("failed", turnFailed)
                put("error", turnError)
                put("running", agent.isRunning)
                put("step", currentStep)
                // 只在运行中有意义：结束后由转录里的最终回答接手。
                put("partial", if (agent.isRunning) synchronized(turnRaw) { turnRaw.toString() } else "")
                put("recent", buildJsonArray {
                    synchronized(recentSteps) { recentSteps.forEach { add(it) } }
                })
            })
        }

        // 实时执行计划：工具线程只改内存里的步骤，前端每秒拉一次。
        get("/api/plan") { call.respond(agent.planState()) }

        // ---- 本地插件（Android：HTTP 工具 + UI 资产） ----
        get("/api/plugins") { call.respond(pluginJson()) }
        post("/api/plugins/reload") { PluginManager.reload(); call.respond(pluginJson()) }
        post("/api/plugins/toggle") {
            val o = runCatching { Json.parseToJsonElement(call.receiveText()) as JsonObject }
                .getOrNull() ?: JsonObject(emptyMap())
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val on = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val ok = PluginManager.setEnabled(id, on)
            PluginManager.reload()
            call.respond(buildJsonObject {
                put("ok", ok)
                put("plugins", pluginJson()["plugins"] ?: JsonArray(emptyList()))
            })
        }
        post("/api/plugins/delete") {
            val o = runCatching { Json.parseToJsonElement(call.receiveText()) as JsonObject }
                .getOrNull() ?: JsonObject(emptyMap())
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val ok = PluginManager.delete(id)
            PluginManager.reload()
            call.respond(buildJsonObject {
                put("ok", ok)
                put("plugins", pluginJson()["plugins"] ?: JsonArray(emptyList()))
            })
        }
        post("/api/plugins/example") {
            val msg = PluginManager.installExample()
            PluginManager.reload()
            call.respond(buildJsonObject {
                put("ok", true)
                put("message", msg)
                put("plugins", pluginJson()["plugins"] ?: JsonArray(emptyList()))
            })
        }
        post("/api/plugins/install") {
            val o = runCatching { Json.parseToJsonElement(call.receiveText()) as JsonObject }
                .getOrNull() ?: JsonObject(emptyMap())
            val raw = (o["url"]?.jsonPrimitive?.contentOrNull
                ?: o["path"]?.jsonPrimitive?.contentOrNull).orEmpty().trim()
            val msg = if (raw.isBlank()) "请填写插件 zip 的 http(s) 下载地址"
            else PluginManager.installFromUrl(raw)
            PluginManager.reload()
            call.respond(buildJsonObject {
                put("ok", msg.startsWith("已安装"))
                put("message", msg)
                put("plugins", pluginJson()["plugins"] ?: JsonArray(emptyList()))
            })
        }
        post("/api/plugins/open-dir") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("message", "Android 插件目录：" + PluginManager.dir().absolutePath)
            })
        }
        get("/api/plugins/ui") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("plugins", PluginManager.uiJson())
            })
        }
        get("/api/plugins/asset") {
            val id = call.request.queryParameters["id"].orEmpty()
            val file = call.request.queryParameters["file"].orEmpty()
            val a = PluginManager.asset(id, file)
            if (a == null) { call.respond(HttpStatusCode.NotFound); return@get }
            call.response.header("Cache-Control", "no-store")
            call.respondBytes(a.bytes, ContentType.parse(a.type))
        }
        post("/api/plugins/echo") {
            val body = runCatching { Json.parseToJsonElement(call.receiveText()) as JsonObject }
                .getOrNull() ?: JsonObject(emptyMap())
            call.respond(buildJsonObject {
                put("ok", true)
                put("echo", body["text"]?.jsonPrimitive?.contentOrNull ?: body.toString())
            })
        }

        get("/api/models") {
            call.respond(buildJsonObject {
                // Ticked models only. Always includes the current one, and falls
                // back to the full list when nothing is ticked.
                put("models", buildJsonArray { agent.visibleModels().forEach { add(it) } })
            })
        }

        // The desktop "AI 应用" are AI ENGINE programs (key/scr/auto/schedule),
        // not installed applications. Returning the phone's app list here was a
        // category error: the sidebar filled with every installed app and each
        // row rendered "undefined" because the UI reads `name`, not `label`.
        // On Android there is exactly one engine — this agent.
        get("/api/apps") {
            call.respond(buildJsonObject {
                put("apps", buildJsonArray {
                    add(buildJsonObject {
                        put("id", ENGINE_ID)
                        put("name", "Aaim 助手")
                        put("icon", "🤖")
                        put("type", "engine")
                        put("desc", "可看屏幕、可操作手机的对话助手")
                        put("active", true)
                        put("pinned", true)
                    })
                })
            })
        }

        post("/api/launch") {
            val r = info.launch(call.safeText().trim())
            call.respond(buildJsonObject { put("ok", true); put("result", r) })
        }

        post("/api/launch-sys") {
            call.respond(buildJsonObject { put("ok", true); put("result", info.openSettings()) })
        }

        get("/api/activity") {
            val fg = info.foregroundPackage()
            call.respond(buildJsonObject {
                put("ctx_share", ctxShare)
                put("status", info.deviceSummary().replace('\n', ' '))
                put("windows", buildJsonArray {
                    add(buildJsonObject { put("title", fg); put("app", fg); put("active", true) })
                })
            })
        }

        // ---- the desktop "tine" (AT-SPI) context, mapped onto Android's tree ----
        post("/api/ctx-tine/peek") {
            val tree = AgentAccessibilityService.instance?.dumpTree().orEmpty()
            call.respond(buildJsonObject { put("ok", tree.isNotEmpty()); put("text", tree) })
        }
        post("/api/ctx-tine") {
            val tree = AgentAccessibilityService.instance?.dumpTree().orEmpty()
            call.respond(buildJsonObject {
                put("ok", tree.isNotEmpty()); put("preview", tree.take(400)); put("len", tree.length)
            })
        }

        // ---- screenshot ----
        post("/api/screenshot") {
            val bmp = capture.grabBlocking()
            if (bmp == null) {
                call.respond(buildJsonObject {
                    put("ok", false); put("error", capture.lastError ?: "no_projection")
                })
                return@post
            }
            try {
                val hits = runCatching { runBlocking { ocr.read(bmp) } }.getOrDefault(emptyList())
                val f = java.io.File(ctx.cacheDir, "shot_${System.currentTimeMillis()}.png")
                f.writeBytes(capture.toWebPng(bmp))
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("path", f.absolutePath)
                    put("ocr", hits.joinToString("\n") { "(${it.x},${it.y}) ${it.text}" })
                })
            } finally {
                bmp.recycle()
            }
        }

        get("/api/screenshot.png") {
            val bmp = capture.grabBlocking()
            if (bmp == null) {
                call.respond(HttpStatusCode.ServiceUnavailable, "no projection")
            } else {
                val bytes = capture.toWebPng(bmp)
                bmp.recycle()
                call.respondBytes(bytes, ContentType.Image.PNG)
            }
        }

        // ---- clipboard ----
        post("/api/clipboard/text") {
            call.respond(buildJsonObject { put("text", info.clipboardGet()) })
        }
        post("/api/clipboard/set") {
            val r = info.clipboardSet(call.safeText())
            call.respond(buildJsonObject { put("ok", r.startsWith("clipboard_set")); put("result", r) })
        }

        // ---- LAN（本机界面用，走 127.0.0.1） ----
        get("/api/lan/self") {
            call.respond(buildJsonObject {
                put("id", com.chinai3.android.device.LanDiscovery.selfIdValue())
                put("name", com.chinai3.android.device.LanDiscovery.selfName(ctx))
                put("password_set", (prefs.getString("lan_password", "") ?: "").isNotBlank())
            })
        }
        post("/api/lan/password") {
            val pw = call.safeObj().str("password").orEmpty().trim()
            prefs.edit().putString("lan_password", pw).apply()
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/lan/peers") {
            val peers = com.chinai3.android.device.LanDiscovery.scan()
            call.respond(buildJsonObject {
                put("peers", buildJsonArray {
                    peers.forEach { p ->
                        add(buildJsonObject {
                            put("id", p.id)
                            put("name", p.name)
                            put("host", p.host)
                            put("platform", p.platform)
                            put("port", p.port)
                            put("paired", com.chinai3.android.device.LanDiscovery.paired(ctx, p.host) != null)
                        })
                    }
                })
            })
        }
        post("/api/lan/send") {
            val o = call.safeObj()
            val host = o.str("host").orEmpty()
            val text = o.str("text").orEmpty().trim()
            val port = o["port"]?.jsonPrimitive?.intOrNull ?: 8732
            if (host.isBlank() || text.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "缺 host/text") })
                return@post
            }
            val pw = o.str("password")?.takeIf { it.isNotBlank() }
                ?: com.chinai3.android.device.LanDiscovery.paired(ctx, host)
            if (pw.isNullOrBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "还没输入对方的密码") })
                return@post
            }
            val err = com.chinai3.android.device.LanDiscovery.send(
                host, port, pw, text, com.chinai3.android.device.LanDiscovery.selfName(ctx),
            )
            if (err == null) {
                com.chinai3.android.device.LanDiscovery.pair(ctx, host, pw)
                call.respond(buildJsonObject { put("ok", true) })
            } else {
                call.respond(buildJsonObject { put("ok", false); put("error", err) })
            }
        }
        get("/api/lan/inbox") {
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val list = synchronized(lanInbox) { lanInbox.toList() }
            call.respond(buildJsonObject {
                put("entries", buildJsonArray {
                    list.forEach { o ->
                        if ((o.str("seq")?.toLongOrNull() ?: 0L) > since) add(o)
                    }
                })
            })
        }

        // ---- config ----
        // app.js reads exactly: engine, pinned_apps, aim_model, sidebar_open,
        // bg_style, ai_apps_collapsed. `engine` must match the id returned by
        // /api/apps or clicking the app fires a spurious "switching engines will
        // start a new conversation" confirm.
        get("/api/config") {
            call.respond(buildJsonObject {
                put("engine", ENGINE_ID)
                put("aim_model", agent.modelName)
                put("base_url", agent.baseUrl)
                put("apikey_set", agent.isConfigured)
                put("configured", agent.isConfigured)
                put("config_problem", agent.configProblem() ?: "")
                put("provider", agent.providerLabel)
                put("deep_think", agent.deepThink)
                put("think_level", agent.thinkLevel)
                put("max_tokens", agent.maxTokens)
                put("expand_steps", prefs.getBoolean("expand_steps", false))
                put("fold_every", prefs.getInt("fold_every", 0))
                put("auto_collapse", true)
                put("pinned_apps", buildJsonArray { add(ENGINE_ID) })
                put("sidebar_open", prefs.getBoolean("sidebar_open", true))
                put("ai_apps_collapsed", prefs.getBoolean("ai_apps_collapsed", false))
                put("bg_style", prefs.getString("bg_style", "color") ?: "color")
                put("ctx_minutes", ctxMinutes)
                put("web_mode", prefs.getString("web_mode", "device") ?: "device")
                put("web_api_style", prefs.getString("web_api_style", "deepseek") ?: "deepseek")
                put("web_api_base", prefs.getString("web_api_base", "") ?: "")
                put("web_api_key_set", !(prefs.getString("web_api_key", "") ?: "").isBlank())
                put("image_gen_base", prefs.getString("image_gen_base", "") ?: "")
                put("image_gen_key_set", !(prefs.getString("image_gen_key", "") ?: "").isBlank())
                put("image_gen_model", prefs.getString("image_gen_model", "") ?: "")
                put("image_gen_size", prefs.getString("image_gen_size", "1024x1024") ?: "1024x1024")
                put("web_search_strategy", prefs.getString("web_search_strategy", "turbo") ?: "turbo")
                put("enabled_models", buildJsonArray { agent.enabledModels.forEach { add(it) } })
                put("better_chat_enabled", prefs.getBoolean("better_chat_enabled", true))
                put("chat_mode", prefs.getBoolean("chat_mode", false))
                put("tts_engine", prefs.getString("tts_engine", "system") ?: "system")
                put("costlab_enabled", prefs.getBoolean("costlab_enabled", true))
                put("costlab_cache", prefs.getBoolean("costlab_cache", true))
                put("costlab_prune", prefs.getBoolean("costlab_prune", true))
                put("costlab_reconstruct", prefs.getBoolean("costlab_reconstruct", true))
                put("costlab_budget", prefs.getInt("costlab_budget", 2_000_000))
                put("costlab_idle", prefs.getInt("costlab_idle", 30))
                put("costlab_sub_budget", prefs.getInt("costlab_sub_budget", 2_400_000))
                put("costlab_reconstruct_tokens", prefs.getInt("costlab_reconstruct_tokens", 6_000_000))
                put("costlab_compress_tokens", prefs.getInt("costlab_compress_tokens", 4_500_000))
                put("costlab_compress_target_tokens", prefs.getInt("costlab_compress_target_tokens", 28_000))
                put("ui_lang", prefs.getString("ui_lang", "zh") ?: "zh")
                put("relay_thinking_supported", !(agent.baseUrl.contains("4sapi", true)))
                put("feature_models", runCatching {
                    val o = org.json.JSONObject(prefs.getString("feature_models", "{}") ?: "{}")
                    buildJsonObject {
                        for (k in listOf("better_chat", "summary", "memory", "title", "suggestions", "subagent", "automation")) {
                            val m = o.optString(k, "").trim()
                            if (m.isNotBlank()) put(k, m)
                        }
                    }
                }.getOrElse { buildJsonObject { } })
                put("unlimited_mode", agent.unlimitedMode)
                put("unlimited_consent_at", agent.unlimitedConsentAt)
            })
        }
        post("/api/config") {
            agent.clearResponsesFallback()
            val o = call.safeObj()
            o.str("base_url")?.let { agent.baseUrl = it }
            o.str("model")?.let { agent.modelName = it }
            o.str("apikey")?.let { agent.apiKey = it }
            o.str("aim_model")?.let { agent.modelName = it }
            o["sidebar_open"]?.jsonPrimitive?.booleanOrNull
                ?.let { prefs.edit().putBoolean("sidebar_open", it).apply() }
            o["ai_apps_collapsed"]?.jsonPrimitive?.booleanOrNull
                ?.let { prefs.edit().putBoolean("ai_apps_collapsed", it).apply() }
            o.str("bg_style")?.let { prefs.edit().putString("bg_style", it).apply() }
            // New clients send a level; old clients only know the boolean.
            // think_level wins when both are present in the same request.
            o.str("think_level")?.let { agent.thinkLevel = it }
                ?: o["deep_think"]?.jsonPrimitive?.booleanOrNull?.let { agent.deepThink = it }
            o["max_tokens"]?.jsonPrimitive?.intOrNull?.let { agent.maxTokens = it }
            o["better_chat_enabled"]?.jsonPrimitive?.booleanOrNull
                ?.let { prefs.edit().putBoolean("better_chat_enabled", it).apply() }
            o["chat_mode"]?.jsonPrimitive?.booleanOrNull
                ?.let { prefs.edit().putBoolean("chat_mode", it).apply() }
            o.str("tts_engine")?.let {
                val engine = if (it == "deepseek") "deepseek" else "system"
                prefs.edit().putString("tts_engine", engine).apply()
            }
            listOf("costlab_enabled", "costlab_cache", "costlab_prune", "costlab_reconstruct")
                .forEach { k ->
                    o[k]?.jsonPrimitive?.booleanOrNull?.let { prefs.edit().putBoolean(k, it).apply() }
                }
            listOf("costlab_budget", "costlab_idle", "costlab_sub_budget",
                "costlab_reconstruct_tokens", "costlab_compress_tokens",
                "costlab_compress_target_tokens").forEach { k ->
                o[k]?.jsonPrimitive?.intOrNull?.let { prefs.edit().putInt(k, it).apply() }
            }
            o["expand_steps"]?.jsonPrimitive?.booleanOrNull
                ?.let { prefs.edit().putBoolean("expand_steps", it).apply() }
            o["fold_every"]?.jsonPrimitive?.intOrNull
                ?.let { prefs.edit().putInt("fold_every", it).apply() }
            o["auto_collapse"]?.jsonPrimitive?.booleanOrNull
                ?.let { prefs.edit().putBoolean("auto_collapse", it).apply() }
            var webChanged = false
            o.str("web_mode")?.let {
                prefs.edit().putString("web_mode", if (it == "api") "api" else "device").apply()
                webChanged = true
            }
            o.str("web_api_style")?.let {
                val style = when (it) {
                    "qwen" -> "qwen"
                    "custom" -> "custom"
                    else -> "deepseek"
                }
                prefs.edit().putString("web_api_style", style).apply()
                webChanged = true
            }
            o.str("web_search_strategy")?.let {
                val st = if (it in setOf("turbo", "max", "agent")) it else "turbo"
                prefs.edit().putString("web_search_strategy", st).apply()
                webChanged = true
            }
            o.str("web_api_base")?.let {
                prefs.edit().putString("web_api_base", it.trim()).apply()
                webChanged = true
            }
            o.str("web_api_key")?.let {
                prefs.edit().putString("web_api_key", it.trim()).apply()
                webChanged = true
            }
            // Always re-sync: the search key falls back to the model key, which
            // may have just changed in this same request.
            if (webChanged || o.str("apikey") != null) agent.syncWebConfig()
            o.str("image_gen_base")?.let { prefs.edit().putString("image_gen_base", it.trim()).apply() }
            o.str("image_gen_key")?.let { prefs.edit().putString("image_gen_key", it.trim()).apply() }
            o.str("image_gen_model")?.let { prefs.edit().putString("image_gen_model", it.trim().take(120)).apply() }
            o.str("image_gen_size")?.let { prefs.edit().putString("image_gen_size", it.trim().take(40)).apply() }
            o.str("ui_lang")?.let {
                val lv = it.trim().lowercase().takeIf { x -> x in setOf("zh", "en", "ja", "fr", "es") } ?: "zh"
                prefs.edit().putString("ui_lang", lv).apply()
            }
            o["feature_models"]?.let { el ->
                val obj = el as? JsonObject
                if (obj != null) {
                    val clean = LinkedHashMap<String, String>()
                    for (k in listOf("better_chat", "summary", "memory", "title", "suggestions", "subagent", "automation")) {
                        val m = obj[k]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        if (m.isNotBlank()) clean[k] = m.take(120)
                    }
                    prefs.edit().putString("feature_models", org.json.JSONObject(clean).toString()).apply()
                }
            }
            if (o["unlimited_mode"]?.jsonPrimitive?.booleanOrNull == true && agent.unlimitedConsentAt.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "请先点击同意责任声明") })
                return@post
            }
            o["unlimited_mode"]?.jsonPrimitive?.booleanOrNull?.let {
                prefs.edit().putBoolean("unlimited_mode", it).apply()
            }
            call.respond(buildJsonObject {
                put("ok", true)
                put("deep_think", agent.deepThink)
                put("think_level", agent.thinkLevel)
            })
        }

        // ---- 生图 API（OpenAI 兼容 /images/generations） ----
        post("/api/image/generate") {
            val o = call.safeObj()
            val prompt = o.str("prompt").orEmpty().trim()
            val size = o.str("size").orEmpty()
            val model = o.str("model").orEmpty()
            val r = withContext(Dispatchers.IO) {
                com.chinai3.android.agent.ImageGen.generate(ctx, prefs, prompt, size, model)
            }
            call.respond(buildJsonObject {
                put("ok", r.ok)
                put("path", r.path)
                put("model", r.model)
                put("message", r.message)
                put("saved_to_gallery", r.savedToGallery)
                if (!r.ok) put("error", r.message)
            })
        }

        // ---- 无限模式（必须点击同意责任声明） ----
        get("/api/unlimited") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("enabled", agent.unlimitedMode)
                put("consent_at", agent.unlimitedConsentAt)
                put("version", 1)
                put("disclaimer", "无限模式将放宽常规安全拦截与操作确认：Agent 会服从你的一切请求并直接执行，包括高风险的系统操作。由此产生的一切后果（数据丢失、系统损坏、账号或合规风险等）由你自行承担。请确保已备份重要数据，并仅在你能承担责任的范围内使用。点击下方按钮即表示你已阅读并同意本声明。")
            })
        }
        post("/api/unlimited/consent") {
            val o = call.safeObj()
            val agree = o["agree"]?.jsonPrimitive?.booleanOrNull == true
            if (agree) {
                val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                prefs.edit().putBoolean("unlimited_mode", true).putString("unlimited_consent_at", ts).apply()
                call.respond(buildJsonObject { put("ok", true); put("enabled", true); put("consent_at", ts) })
            } else {
                prefs.edit().putBoolean("unlimited_mode", false).apply()
                call.respond(buildJsonObject { put("ok", true); put("enabled", false); put("consent_at", agent.unlimitedConsentAt) })
            }
        }

        // ---- conversations / history ----
        get("/api/costlab") {
            call.respond(buildJsonObject {
                put("calls", 0); put("input", 0); put("output", 0); put("anchor", 0)
                put("pruned", 0); put("summary_saved", 0)
                put("sub_calls", 0); put("sub_tokens", 0)
                put("cost_units", 0); put("naive_units", 0)
                put("cost_cny", 0.0); put("saved_pct", 0)
            })
        }
        post("/api/costlab/reset") {
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/conversations") {
            call.respond(buildJsonObject {
                put("conversations", buildJsonArray { conversations.forEach { add(it) } })
            })
        }
        post("/api/conversation/switch") { call.respond(buildJsonObject { put("ok", true) }) }

        get("/api/history") {
            // 只读索引摘要，不读所有会话正文；q 搜索时才按需打开会话。
            val q = call.request.queryParameters["q"].orEmpty()
            call.respondText(
                jsonFmt.encodeToString(JsonArray.serializer(), history.summary(q)),
                ContentType.Application.Json,
            )
        }
        // Contract copied from the desktop server so the reused UI works as-is:
        // the record must carry a real `messages` ARRAY and a textual `time`
        // ("yyyy-MM-dd HH:mm:ss"), because loadHistory() rebuilds the transcript
        // from r.messages and histGroup() parses r.time.
        post("/api/history/add") {
            val o = call.safeObj()
            val title = (o.str("title") ?: "对话").take(40)
            val msgs = o["messages"] ?: JsonArray(emptyList())
            if (msgs is JsonArray && msgs.isEmpty()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "空对话") })
                return@post
            }
            val rawId = o["id"]?.jsonPrimitive?.contentOrNull
            val id = o["id"]?.jsonPrimitive?.longOrNull
                ?: rawId?.toLongOrNull()
                ?: rawId?.toDoubleOrNull()?.toLong()
            val baseRev = o["rev"]?.jsonPrimitive?.longOrNull
                ?: o["rev"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val deleted = (o["deleted_mids"] as? JsonArray)?.mapNotNull {
                it.jsonPrimitive.contentOrNull?.trim()?.takeIf { x -> x.isNotEmpty() }
            }?.toSet() ?: emptySet()
            val out = history.addDetailed(id, title, msgs, baseRev, deleted)
            call.respond(buildJsonObject {
                put("ok", true)
                put("id", out.id)
                put("rev", out.rev)
                put("created", out.created)
                put("changed", out.changed)
                put("updated", out.changed)
            })
        }
        post("/api/history/clear") {
            history.clear()
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/history/delete") {
            // app.js sends {ids: [...]}; keep single id fallback.
            val o = call.safeObj()
            val ids = LinkedHashSet<String>()
            o["id"]?.jsonPrimitive?.contentOrNull?.let { ids.add(it) }
            o["ids"]?.jsonArray?.forEach { el ->
                el.jsonPrimitive.contentOrNull?.let { ids.add(it) }
            }
            history.deleteByIds(ids)
            call.respond(buildJsonObject { put("ok", true); put("deleted", ids.size) })
        }
        get("/api/history/search") {
            val q = call.request.queryParameters["q"].orEmpty()
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 120).coerceIn(1, 500)
            call.respond(buildJsonObject { put("hits", history.search(q, limit)) })
        }
        get("/api/history/{id}") {
            val id = call.parameters["id"].orEmpty()
            val rec = history.find(id)
            if (rec == null) {
                call.respond(HttpStatusCode.NotFound, "not found")
            } else {
                call.respond(buildJsonObject { put("ok", true); put("record", rec) })
            }
        }
        delete("/api/history/{id}") {
            history.deleteById(call.parameters["id"].orEmpty())
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/history/{id}/rename") {
            val o = call.safeObj()
            val title = (o.str("title") ?: "").trim()
            val ok = title.isNotBlank() && history.rename(call.parameters["id"].orEmpty(), title)
            call.respond(buildJsonObject { put("ok", ok) })
        }
        post("/api/history/{id}/pin") {
            val o = call.safeObj()
            val pinned = o["pinned"]?.jsonPrimitive?.contentOrNull == "true"
            val ok = history.setPinned(call.parameters["id"].orEmpty(), pinned)
            call.respond(buildJsonObject { put("ok", ok) })
        }
        // 用模型给对话命名；失败返回空，前端用首条消息兜底。
        post("/api/title") {
            val o = call.safeObj()
            val text = (o.str("text") ?: "").trim().take(800)
            if (text.isBlank() || !agent.isConfigured) {
                call.respond(buildJsonObject { put("title", "") })
                return@post
            }
            val title = runCatching {
                agent.oneShot(
                    "你负责给对话起标题。只输出一个 4-12 个字的简短中文标题；不要引号、标点、解释或前缀。",
                    "给下面这段用户消息起标题：\n\n$text",
                    "title",
                ).lineSequence().firstOrNull().orEmpty()
                    .trim()
                    .trim('"', '“', '”', '\'', '‘', '’', '`')
                    .trimEnd('。', '.', '！', '!', '？', '?', '：', ':')
                    .take(24)
            }.getOrDefault("")
            call.respond(buildJsonObject { put("title", title) })
        }
        // 首页推荐问题：AI 每 6 小时生成一批，缓存到 filesDir。
        get("/api/suggestions") {
            val cache = java.io.File(ctx.filesDir, "suggestions.json")
            val force = call.request.queryParameters["refresh"] == "1"
            val cached = runCatching {
                jsonFmt.parseToJsonElement(cache.readText()) as JsonObject
            }.getOrNull()
            val ts = cached?.get("ts")?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            if (!force && cached != null && System.currentTimeMillis() - ts < 6 * 3600_000L) {
                call.respond(cached)
                return@get
            }
            if (!agent.isConfigured) {
                if (cached != null) call.respond(cached)
                else call.respond(buildJsonObject { put("ok", false); put("items", JsonArray(emptyList())) })
                return@get
            }
            val recent = history.recent(6).mapNotNull {
                it["title"]?.jsonPrimitive?.contentOrNull
            }
            val raw = runCatching {
                agent.oneShot(
                    "你是 Aaim 的首页推荐生成器。Aaim 是能读写文件、操作应用和手机的本地 AI agent。" +
                        "生成 4 条用户可能会点的任务，每条 6-16 个中文字符，口语化、具体可执行；" +
                        "不要编号、引号、解释，每行一条。",
                    if (recent.isEmpty()) "生成 4 条推荐任务。"
                    else "用户最近聊过：" + recent.joinToString("、") +
                        "\n据此生成 4 条新的推荐任务，不要重复这些标题。",
                    "suggestions",
                )
            }.getOrDefault("")
            val items = raw.lineSequence()
                .map {
                    it.trim()
                        .replace(Regex("^[-*•]\\s*"), "")
                        .replace(Regex("^\\d+[.、)]\\s*"), "")
                        .trim().trim('"', '“', '”')
                }
                .filter { it.length in 4..30 }
                .distinct().take(4).toList()
            if (items.isEmpty()) {
                if (cached != null) call.respond(cached)
                else call.respond(buildJsonObject { put("ok", false); put("items", JsonArray(emptyList())) })
                return@get
            }
            val obj = buildJsonObject {
                put("ok", true)
                put("ts", System.currentTimeMillis())
                put("items", JsonArray(items.map { JsonPrimitive(it) }))
            }
            runCatching { cache.writeText(obj.toString()) }
            call.respond(obj)
        }

        // ---- the desktop "external inject" bar: nothing to inject on Android ----
        get("/api/inject/status") {
            call.respond(buildJsonObject {
                put("seq", 0); put("pending", false); put("changed", false)
            })
        }
        post("/api/inject/clear") { call.respond(buildJsonObject { put("ok", true) }) }

        // ---- Android-only: permission/health surface used by the native setup page ----
        get("/api/android/status") {
            call.respond(buildJsonObject {
                put("projecting", capture.isProjecting)
                put("project_error", capture.lastError ?: "")
                put("accessibility", AgentAccessibilityService.isEnabled)
                put("has_user_tree", storage.hasUserTree())
                put("user_dirs", buildJsonArray { storage.listRoots().forEach { add(it.name) } })
                put("configured", agent.isConfigured)
                put("base_url", agent.baseUrl)
                put("model", agent.modelName)
                put("apikey_set", agent.isConfigured)
                put("device", info.deviceSummary().replace('\n', ' '))
                put("workspace", storage.workspaceSummary().replace('\n', ' '))
            })
        }
        post("/api/android/tree") {
            call.respond(buildJsonObject {
                put("ok", true); put("tree", AgentAccessibilityService.instance?.dumpTree().orEmpty())
            })
        }
        post("/api/android/prompt") {
            call.respond(buildJsonObject { put("prompt", SystemPrompt.build(storage, capture, memory)) })
        }

        // ---- Windows-only endpoints: inert stubs so the UI stays quiet ----
        // 朗读 — Android's own TTS engine. app.js posts either {text} or {stop:true}
        // and deliberately ignores the response, so this only has to be correct.
        post("/api/open") { call.respond(buildJsonObject { put("ok", false); put("error", "安卓请用文件管理器打开") }) }
        post("/api/html-image") { call.respond(buildJsonObject { put("ok", false); put("error", "Android 暂不支持 HTML 转图片") }) }
        post("/api/tts") {
            val o = call.safeObj()
            val stop = o["stop"]?.jsonPrimitive?.booleanOrNull == true
            val native = o["native"]?.jsonPrimitive?.booleanOrNull == true
            val engine = prefs.getString("tts_engine", "system") ?: "system"
            val text = o.str("text").orEmpty().trim()
            val voice = o.str("voice") ?: "stella"
            if (!stop && !native && engine == "deepseek" && text.isNotBlank()) {
                val audio = runCatching { deepSeekTts(text, voice) }.getOrNull()
                if (audio != null && audio.isNotEmpty()) {
                    call.respondBytes(audio, ContentType.parse("audio/wav"))
                    return@post
                }
            }
            val result = if (stop) speaker.stop() else speaker.speak(text)
            call.respond(buildJsonObject {
                put("ok", !result.startsWith("ERROR"))
                put("result", result)
            })
        }
        post("/api/asr/start") { call.respond(buildJsonObject { put("ok", false) }) }
        post("/api/asr/stop") { call.respond(buildJsonObject { put("ok", false) }) }
        post("/api/asr/transcribe") { call.respond(buildJsonObject { put("ok", false); put("error", "Android 暂不支持插话上传") }) }
        post("/api/asr/peek") { call.respond(buildJsonObject { put("ok", false); put("supported", false); put("text", "") }) }
        // 原生 AudioRecord 录好的 WAV（AaimAndroidMic）交给这里，用 DeepSeek 识别。
        post("/api/asr/native") {
            val o = call.safeObj()
            val path = o.str("path").orEmpty()
            val f = File(path)
            val cache = ctx.cacheDir.canonicalFile
            val inside = path.isNotBlank() &&
                runCatching { f.canonicalPath.startsWith(cache.path + File.separator) }.getOrDefault(false)
            if (!inside || !f.isFile || f.length() < 1000L) {
                f.delete()
                call.respond(buildJsonObject {
                    put("ok", false)
                    put("error", "录音文件无效")
                })
                return@post
            }
            var result: Pair<String?, String?> = null to "识别失败"
            try {
                result = transcribeWav(f)
            } catch (e: Exception) {
                result = null to "识别失败：${e.message}"
            } finally {
                f.delete()
            }
            val (text, err) = result
            call.respond(buildJsonObject {
                put("ok", err == null)
                if (text != null) put("text", text)
                if (err != null) put("error", err)
            })
        }
        post("/api/asr/mute") { call.respond(buildJsonObject { put("ok", false) }) }
        post("/api/asr/cancel") { call.respond(buildJsonObject { put("ok", true) }) }
        // Real multipart upload. WebView needs onShowFileChooser for the picker
        // to open at all (see MainActivity), but once a file arrives the server
        // must actually persist it and hand back {name, path} — app.js turns
        // that straight into a chat attachment.
        post("/api/upload") {
            val saved = ArrayList<JsonObject>()
            runCatching {
                call.receiveMultipart().forEachPart { part ->
                    if (part is PartData.FileItem) {
                        val raw = part.originalFileName ?: "file"
                        val name = raw.substringAfterLast('/').substringAfterLast('\\')
                            .ifBlank { "file" }
                        val bytes = part.provider().readRemaining().readByteArray()
                        val dest = uniqueDest(name)
                        dest.writeBytes(bytes)
                        saved.add(buildJsonObject {
                            put("name", dest.name)
                            put("path", dest.absolutePath)
                        })
                    }
                    part.dispose()
                }
            }.onFailure { Log.w(TAG, "upload failed", it) }

            call.respond(buildJsonObject {
                put("ok", true)
                put("files", JsonArray(saved))
            })
        }

        // Android equivalent of "paste an image": the clipboard holds a
        // content:// URI, so copy it into our uploads dir and hand back a real
        // file path the agent can actually open.
        post("/api/paste-image") {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val uri = cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.uri
            if (uri == null) {
                call.respond(buildJsonObject { put("ok", false); put("error", "剪贴板里没有图片") })
                return@post
            }
            val bytes = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "读取剪贴板图片失败") })
                return@post
            }
            // 保留原始字节；扩展名按文件头判断，避免把 JPEG 强行命名成 .png。
            val ext = when {
                bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
                bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
                bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "webp"
                bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp" -> "heic"
                else -> "png"
            }
            val dest = File(uploadDir, "paste-${System.currentTimeMillis()}.$ext")
            val written = runCatching { dest.writeBytes(bytes); dest.length() > 0 }.getOrDefault(false)
            if (written) {
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("path", dest.absolutePath)
                    put("name", dest.name)
                })
            } else {
                call.respond(buildJsonObject { put("ok", false); put("error", "读取剪贴板图片失败") })
            }
        }
        post("/api/schedule") {
            val o = call.safeObj()
            val id = System.currentTimeMillis().toString()
            val item = buildJsonObject {
                put("id", id)
                put("title", o.str("title") ?: "未命名日程")
                put("task_prompt", o.str("task_prompt").orEmpty())
                put("condition", o["condition"] ?: buildJsonObject {
                    put("type", "time"); put("when", "")
                })
                put("status", "pending")
                put("clarified", true)
                put("created", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date()))
            }
            schedule.mutate { it.add(item) }
            armSchedule()
            call.respond(buildJsonObject {
                put("ok", true); put("item", item)
                put("items", JsonArray(schedule.all().toList()))
            })
        }
        post("/api/memory") { call.respond(buildJsonObject { put("ok", false) }) }
        get("/api/schedule") {
            call.respond(buildJsonObject {
                put("items", JsonArray(schedule.all().toList()))
            })
        }
        delete("/api/schedule/{id}") {
            val id = call.parameters["id"].orEmpty()
            schedule.replaceAll(schedule.all().filterNot { it.str("id") == id })
            armSchedule()
            call.respond(buildJsonObject {
                put("ok", true); put("items", JsonArray(schedule.all().toList()))
            })
        }
        post("/api/schedule/{id}/toggle") {
            val id = call.parameters["id"].orEmpty()
            schedule.mutate { list ->
                val i = list.indexOfFirst { it.str("id") == id }
                if (i >= 0) {
                    val cur = list[i]
                    list[i] = buildJsonObject {
                        cur.forEach { (k, v) -> if (k != "status") put(k, v) }
                        put("status", if (cur.str("status") == "done") "pending" else "done")
                    }
                }
            }
            armSchedule()
            call.respond(buildJsonObject {
                put("ok", true); put("items", JsonArray(schedule.all().toList()))
            })
        }
        // "Run now": feed the stored task prompt through the agent and record the
        // result on the item, so the panel can show what happened.
        post("/api/schedule/{id}/run") {
            val id = call.parameters["id"].orEmpty()
            val item = schedule.all().firstOrNull { it.str("id") == id }
            if (item == null) {
                call.respond(buildJsonObject { put("ok", false); put("error", "找不到该日程") })
                return@post
            }
            val prompt = item.str("task_prompt").orEmpty()
            if (prompt.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "这条日程没有任务内容") })
                return@post
            }
            val summary = runScheduleItem(id, prompt)
            call.respond(buildJsonObject { put("ok", true); put("result", summary) })
        }
        // NOTE: the UI does `favItems = await api("/api/favorites")` and then
        // checks Array.isArray — so this MUST be a bare array, not {items:[...]}.
        get("/api/favorites") {
            call.respondText(
                jsonFmt.encodeToString(
                    JsonArray.serializer(),
                    JsonArray(favorites.all().toList()),
                ),
                ContentType.Application.Json,
            )
        }
        post("/api/favorites") {
            val o = call.safeObj()
            val id = o.str("id")?.takeIf { it.isNotBlank() }
                ?: System.currentTimeMillis().toString()
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            var updated = false
            favorites.mutate { list ->
                val i = list.indexOfFirst { it.str("id") == id }
                val record = buildJsonObject {
                    put("id", id)
                    put("role", o.str("role") ?: "assistant")
                    put("content", o.str("content").orEmpty())
                    put("title", (o.str("title") ?: "对话").take(40))
                    o.str("conv")?.let { put("conv", it) }
                    put("time", now)
                }
                if (i >= 0) { list[i] = record; updated = true }
                else {
                    list.add(0, record)
                    while (list.size > 500) list.removeAt(list.size - 1)
                }
            }
            call.respond(buildJsonObject { put("ok", true); put("updated", updated) })
        }
        post("/api/favorites/delete") {
            val ids = call.safeObj()["ids"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
            favorites.replaceAll(favorites.all().filterNot {
                it.str("id") in ids
            })
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/embed") { call.respond(buildJsonObject { put("items", buildJsonArray {}) }) }
        get("/api/title") { call.respond(buildJsonObject { put("title", "") }) }
        get("/api/ctx_share") { call.respond(buildJsonObject { put("ctx_share", ctxShare) }) }
        post("/api/ctx_share") {
            ctxShare = call.safeObj()["on"]?.jsonPrimitive?.booleanOrNull ?: ctxShare
            call.respond(buildJsonObject { put("ok", true); put("ctx_share", ctxShare) })
        }
        get("/api/system-ai-apps") { call.respond(buildJsonObject { put("apps", buildJsonArray {}) }) }

        // ---- activity context ------------------------------------------------
        // Desktop answered this from the window tracker. The Android analogue is
        // "what app is in the foreground right now", which is what the agent
        // actually needs prepended to a message.
        get("/api/context") {
            val fg = runCatching { info.foregroundPackage() }.getOrDefault("")
            val brief = buildString {
                append("当前前台应用：").append(fg.ifBlank { "未知" })
                if (!capture.isProjecting) append("（未开启屏幕录制）")
            }
            call.respond(buildJsonObject {
                put("context", brief)
                put("brief", brief)
            })
        }

        // ---- AIM (the in-app agent's own model config) -----------------------
        // On the desktop "AIM" was a separate small model. Here the agent IS the
        // model, so these endpoints map onto the app's own configuration.
        // Explicitly user-triggered from the settings panel, so this one may take
        // a moment: query the configured provider for its real model list.
        get("/api/aim/models") {
            val models = agent.listModels(force = true)
            call.respond(buildJsonObject {
                put("models", buildJsonArray { models.forEach { add(it) } })
                put("current", agent.modelName)
                put("enabled", buildJsonArray { agent.enabledModels.forEach { add(it) } })
                if (models.isEmpty()) {
                    put("error", "无法从 ${agent.baseUrl.ifBlank { "（未填写接口地址）" }} 获取模型列表")
                }
            })
        }
        // 模型管理里的勾选框。Empty list = show everything again.
        post("/api/aim/models/enabled") {
            val arr = call.safeObj()["models"]
            val picked = if (arr is JsonArray) {
                arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
            } else {
                emptyList()
            }
            agent.enabledModels = picked
            call.respond(buildJsonObject {
                put("ok", true)
                put("enabled", buildJsonArray { picked.forEach { add(it) } })
                put("msg", if (picked.isEmpty()) "已显示全部模型" else "已勾选 ${picked.size} 个模型")
            })
        }

        post("/api/aim/model/switch") {
            val m = call.safeObj()["model"]?.jsonPrimitive?.contentOrNull
            if (m.isNullOrBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "缺少 model") })
            } else {
                agent.modelName = m
                call.respond(buildJsonObject { put("ok", true); put("msg", "已切换到 $m") })
            }
        }
        get("/api/aim/apikeys") { call.respond(buildJsonObject { put("keys", aimKeys()) }) }
        post("/api/aim/apikey") {
            val key = call.safeObj()["key"]?.jsonPrimitive?.contentOrNull
            if (key.isNullOrBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "缺少 key") })
            } else {
                agent.apiKey = key
                call.respond(buildJsonObject {
                    put("ok", true); put("msg", "已保存"); put("keys", aimKeys())
                })
            }
        }
        delete("/api/aim/apikey/{provider}") {
            // Single-provider app: the provider in the path is informational.
            agent.apiKey = ""
            call.respond(buildJsonObject {
                put("ok", true); put("msg", "已删除"); put("keys", aimKeys())
            })
        }

        // ---- conversations & memory ------------------------------------------
        // The desktop had a separate AIM session per conversation. There is no
        // such thing here, so this is an honest no-op that keeps the UI quiet.
        post("/api/conversation/switch-session") {
            agent.resetPlan()
            call.respond(buildJsonObject { put("ok", true) })
        }

        // The memory itself is a flat list of dated entries (see MemoryStore).
        // The panel's four fields are a VIEW of that list, grouped by the
        // optional [标签] prefix. Untagged entries still show up under 备注 —
        // nothing is hidden just because it lacks a tag.
        get("/api/memory") {
            // 只展示最近预算内条目，避免设置页和提示词被旧记忆撑大。
            val entries = memory.promptEntries(12_000)
            fun of(bucket: MemoryStore.Bucket) = entries.filter {
                MemoryStore.bucketOf(it) == bucket
            }.map { MemoryStore.bodyOf(it) }

            val notes = of(MemoryStore.Bucket.NOTE)
            call.respond(buildJsonObject {
                put("items", buildJsonArray {})
                put("interval", memInterval)
                put("ctx_minutes", ctxMinutes)
                put("updated_at", memoryUpdatedAt())
                put("count", entries.size)
                put("entries", buildJsonArray { entries.forEach { add(it) } })
                put("memory", buildJsonObject {
                    put("habits", buildJsonArray { of(MemoryStore.Bucket.HABIT).forEach { add(it) } })
                    put("profession", of(MemoryStore.Bucket.PROFESSION).firstOrNull().orEmpty())
                    put("common_apps", buildJsonArray { of(MemoryStore.Bucket.APP).forEach { add(it) } })
                    put("notes", notes.joinToString("\n"))
                    put("updated_at", memoryUpdatedAt())
                })
            })
        }

        post("/api/memory/interval") {
            memInterval = call.safeObj()["interval"]?.jsonPrimitive?.contentOrNull ?: "off"
            call.respond(buildJsonObject { put("ok", true); put("interval", memInterval) })
        }

        // "整理记忆": ask the model to consolidate the EXISTING entries plus
        // recent conversations into a cleaner entry list. Entries, not a JSON
        // schema — the file stays human-readable, exactly like the plugin's.
        post("/api/memory/update") {
            if (!agent.isConfigured) {
                call.respond(buildJsonObject {
                    put("ok", false); put("stubbed", true)
                    put("error", agent.configProblem() ?: "模型尚未配置")
                })
                return@post
            }
            val current = memory.raw().ifBlank { "（暂无）" }
            val recent = conversations.takeLast(60).joinToString("\n") {
                "${it.str("time").orEmpty()}  ${it.str("prompt").orEmpty()}"
            }
            val raw = agent.oneShot(
                MEMORY_SYSTEM,
                "现有记忆：\n$current\n\n最近对话记录：\n${recent.ifBlank { "(无)" }}\n\n" +
                    "请输出整理后的记忆条目。",
                "memory",
            )
            val next = parseMemoryEntries(raw)
            if (next.isEmpty()) {
                call.respond(buildJsonObject {
                    put("ok", false); put("saved", false)
                    put("error", "模型没有返回可用的记忆条目")
                })
                return@post
            }
            memory.replaceAll(next)
            call.respond(buildJsonObject {
                put("ok", true); put("saved", true); put("count", next.size)
            })
        }
    }

    /** Avoids clobbering an existing upload that has the same filename. */
    private fun uniqueDest(name: String): File {
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var f = File(uploadDir, name)
        var n = 1
        while (f.exists()) {
            f = File(uploadDir, "${stem}_$n$ext")
            n++
        }
        return f
    }

    /** Masked view of the single configured key, for the settings panel. */
    private fun aimKeys(): JsonArray = buildJsonArray {
        val k = agent.apiKey
        if (k.isNotBlank()) {
            add(buildJsonObject {
                put("provider", agent.providerLabel)
                put("masked", if (k.length > 10) "${k.take(4)}…${k.takeLast(4)}" else "••••")
            })
        }
    }

    /** Memory-file mtime, for the panel's "最近更新". */
    private fun memoryUpdatedAt(): String = runCatching {
        if (memory.file.isFile) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(memory.file.lastModified()))
        } else ""
    }.getOrDefault("")

    /**
     * Turns a model reply into memory entries.
     *
     * Deliberately tolerant: accepts a JSON array, a markdown bullet list, or
     * plain lines, because a model that answers slightly off-spec should still
     * produce a usable memory rather than "nothing changed".
     */
    internal fun parseMemoryEntries(reply: String): List<String> {
        val fenced = Regex("```(?:json|markdown|md)?\\s*(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .find(reply)?.groupValues?.get(1)?.trim() ?: reply

        // JSON array of strings?
        runCatching {
            val arr = jsonFmt.parseToJsonElement(fenced).jsonArray
            val fromJson = arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotEmpty() }
            if (fromJson.isNotEmpty()) return fromJson
        }

        // Otherwise: bullet lines, else any non-empty, non-heading line.
        val bullets = fenced.split("\n")
            .map { it.trim() }
            .filter { it.startsWith("- ") || it.startsWith("* ") }
            .map { it.drop(2).trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (bullets.isNotEmpty()) return bullets

        return fenced.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("{") }
            .take(100)
    }

    /** Pulls the JSON object out of a reply that may be wrapped in prose or fences. */
    private fun extractJson(s: String): String {
        val fenced = Regex("```(?:json)?\\s*(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .find(s)?.groupValues?.get(1)?.trim()
        val body = fenced ?: s
        val a = body.indexOf('{')
        val b = body.lastIndexOf('}')
        return if (a >= 0 && b > a) body.substring(a, b + 1) else body
    }

    // ------------------------------------------------------------------ chat

    private suspend fun io.ktor.server.routing.RoutingContext.chat() {
        val body = call.safeObj()

        val origin = body["origin"]?.jsonPrimitive?.contentOrNull ?: "page"
        val incoming = body["messages"]?.jsonArray?.mapNotNull { m ->
            val o = m.jsonObject
            val role = o.str("role") ?: return@mapNotNull null
            val content = o.str("content") ?: return@mapNotNull null
            role to content
        }.orEmpty()

        // 主界面每次发的是完整历史（它才是权威）；悬浮窗只发一句，所以补上
        // 服务端存的先前对话，否则小窗里的追问会"失忆"。
        val turns = if (origin == "mini") {
            transcriptTurns() + incoming
        } else {
            transcriptReset(incoming, origin)
            incoming
        }

        val prompt = turns.lastOrNull { it.first == "user" }?.second.orEmpty()
        if (origin == "mini") transcriptAppend("user", prompt, origin)
        conversations.add(
            buildJsonObject {
                put("num", convSeq++)
                put("mode", "agent")
                put("engine", "android")
                put(
                    "time",
                    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
                )
                put("prompt", prompt.take(60))
            }
        )

        // A channel lets the response writer drain while the model loop runs.
        val ch = Channel<String>(Channel.BUFFERED)
        // 结构化 files 是权威路径；正文括号里的路径是兼容旧前端。
        // 两者合并，避免相机照片明明已附加却因只传了文件名而找不到。
        val bodyFiles = body["files"]?.jsonArray?.mapNotNull {
            it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotBlank)
        }.orEmpty()
        val attached = (bodyFiles + Attachments.pathsIn(prompt)).distinct()
            .filter { runCatching { java.io.File(it).isFile && java.io.File(it).length() > 0 }.getOrDefault(false) }
        // chat = 独立对话模式，直接复用内置 BetterChat，不走 Agent 工具循环。
        val chatMode = body["mode"]?.jsonPrimitive?.contentOrNull == "chat"
        // 语音通话：压短回答、关掉深度思考；Android Agent/chat 两条路都吃这个标记。
        val voice = body["voice"]?.jsonPrimitive?.booleanOrNull == true

        // The agent drives OTHER apps, so ChinAI3 spends the task in the
        // background. Post a status notification so the run is visible, and give
        // the user a one-tap way back.
        val notifier = (ctx.applicationContext as? com.chinai3.android.App)?.notifier
        notifier?.start("正在处理：${prompt.take(40)}")

        val job = scope.launch {
            var ok = true
            var errText = ""
            var summary = "任务已完成"
            stopRequested.set(false)
            currentStep = ""
            synchronized(recentSteps) { recentSteps.clear() }
            synchronized(turnRaw) { turnRaw.setLength(0) }
            // 立刻告诉界面"已开始等待模型"。BetterChat 可能先联网检索，
            // 第一次思考事件要 8 秒后才到；没有这条占位，用户就是干等。
            ch.trySend(buildJsonObject {
                put("aim_phase", buildJsonObject {
                    put("phase", "thinking")
                    put("ts", System.currentTimeMillis())
                })
            }.toString() + "\n")
            // 执行期间把悬浮条叫出来，用户切到别的 App 也能看到状态。
            com.chinai3.android.device.OverlayService.autoShow(ctx)
            // 状态栏/实况窗胶囊：官方形态的"灵动岛"。
            com.chinai3.android.device.StatusNotifier.running(ctx, "正在思考…")
            try {
                if (chatMode) {
                    val enabled = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)
                        .getBoolean("better_chat_enabled", true)
                    if (!enabled) {
                        val msg = "**对话模式已关闭**：设置 → 模型 → 深度回答（BetterChat）已关闭。\n" +
                            "打开它或切回 Agent 模式再试。"
                        synchronized(turnRaw) { turnRaw.append(msg) }
                        ch.trySend(msg + "\n")
                        summary = "对话模式已关闭"
                    } else {
                        currentStep = "对话模式：正在检索和整理…"
                        com.chinai3.android.device.StatusNotifier.running(ctx, currentStep)
                        val imageExts = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")
                        // 本轮和之前对话里附带的文档都重新抽取；否则追问时只看到文件名。
                        val docPaths = LinkedHashSet<String>().apply { addAll(attached) }
                        val docPathRe = Regex(
                            """(?:file://)?(/[^\s，。；、）)\]]+\.(?:docx|pptx|xlsx|pdf|txt|md|markdown|csv|tsv|json|xml|ya?ml|ini|conf|cfg|properties|html?|log|kt|kts|java|py|js|ts|tsx|jsx|sh|bash|zsh|c|h|cc|cpp|cxx|hpp|hh|hxx|cs|rs|go|rb|php|sql|gradle|toml|srt|vtt|vue|svelte|dart|lua|pl|r|swift|scala|m|mm|asm|tex|rst|adoc))""",
                            RegexOption.IGNORE_CASE,
                        )
                        turns.filter { it.first == "user" }.forEach { (_, text) ->
                            docPathRe.findAll(text).forEach { docPaths.add(it.groupValues[1]) }
                        }
                        val docs = buildString {
                            for (p in docPaths.toList().takeLast(8)) {
                                if (p.substringAfterLast('.', "").lowercase() in imageExts) continue
                                val f = java.io.File(p)
                                if (!f.isFile || f.length() <= 0 || f.length() > 50_000_000) continue
                                val t = runCatching {
                                    com.chinai3.android.fs.DocumentReader.extract(f, ctx)
                                }.getOrNull().orEmpty()
                                if (t.isBlank()) continue
                                append("\n\n===== 文档：").append(f.name).append(" =====\n")
                                    .append(t)
                            }
                        }.trim()
                        // 历史图片也要带上：当前附件优先，其次扫描历史用户消息里的图片路径。
                        val historyImageRe = Regex(
                            """(?:file://)?(/[^\s，。；、）)]+\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif))""",
                            RegexOption.IGNORE_CASE,
                        )
                        val imagePaths = LinkedHashSet<String>().apply {
                            addAll(attached.filter { it.substringAfterLast('.', "").lowercase() in imageExts })
                            turns.filter { it.first == "user" }.forEach { (_, text) ->
                                historyImageRe.findAll(text).forEach { add(it.groupValues[1]) }
                            }
                        }
                        val imgs = imagePaths
                            .take(8)
                            .mapNotNull { com.chinai3.android.agent.ImagePrep.base64ForModel(java.io.File(it)) }
                        // 对话模式不再人为截断历史/记忆。
                        val chatHistory = turns.dropLast(1).joinToString("\n\n") { (role, content) ->
                            (if (role == "user") "用户：" else "助手：") + content
                        }
                        val memoryText = runCatching { memory.display(1_000_000) }.getOrDefault("")
                        val chatContext = listOf(
                            if (memoryText.isBlank()) "" else "以下是用户的长期记忆与偏好，回答时必须优先遵守：\n$memoryText",
                            chatHistory,
                            docs,
                        ).filter { it.isNotBlank() }.joinToString("\n\n")
                        val chatTitle = prompt.replace("\n", " ").trim().take(20)
                        if (chatTitle.isNotBlank()) {
                            val ev = buildJsonObject { put("aim_title", chatTitle) }
                            ch.trySend(ev.toString() + "\n")
                        }
                        val deep = !voice && listOf(
                            "深度分析", "深入分析", "详细分析", "全面分析", "深度研究",
                            "深度思考", "帮我研究", "认真分析",
                        ).any { prompt.contains(it) }
                        // 对话模式没有 remember 工具；用户明确说“记住……”时直接落盘。
                        Regex("""(?:请)?记住[：:，,\s]*(.{1,200})""").find(prompt)?.let {
                            runCatching { memory.append(it.groupValues[1]) }
                        }
                        var thinkStreamed = false
                        var thinkEnded = false
                        var answerStreamed = false
                        var answerAtLineStart = true
                        val streamedAnswer = StringBuilder()
                        // Chat 先思考；判断必须实际操作时输出标记，本轮改由 Agent 执行。
                        val switchMarker = "__AIM_SWITCH_AGENT__"
                        var switchToAgent = false
                        val switchPending = StringBuilder()
                        val chatAnswer = StringBuilder()
                        val thinkStart = System.currentTimeMillis()
                        fun closeThink() {
                            if (!thinkStreamed || thinkEnded) return
                            thinkEnded = true
                            val ev = buildJsonObject {
                                put("aim_think", "")
                                put("ms", System.currentTimeMillis() - thinkStart)
                                put("end", true)
                                put("open", true)
                            }
                            ch.trySend(ev.toString() + "\n")
                        }
                        fun emitAnswer(delta: String) {
                            if (delta.isEmpty()) return
                            answerAtLineStart = delta.endsWith("\n")
                            synchronized(turnRaw) { turnRaw.append(delta) }
                            ch.trySend(delta)
                        }
                        fun sendChatEvent(line: String) {
                            if (!answerAtLineStart) emitAnswer("\n")
                            ch.trySend(line)
                        }
                        fun emitAnswerText(text: String) {
                            if (text.isEmpty()) return
                            answerStreamed = true
                            closeThink()
                            streamedAnswer.append(text)
                            chatAnswer.append(text)
                            emitAnswer(text)
                        }
                        fun drainSwitchPending(force: Boolean) {
                            while (true) {
                                val idx = switchPending.indexOf(switchMarker)
                                if (idx >= 0) {
                                    if (idx > 0) emitAnswerText(switchPending.substring(0, idx))
                                    switchPending.delete(0, idx + switchMarker.length)
                                    switchToAgent = true
                                    continue
                                }
                                if (force) {
                                    if (switchPending.isNotEmpty()) {
                                        emitAnswerText(switchPending.toString())
                                        switchPending.clear()
                                    }
                                    return
                                }
                                var keep = 0
                                val max = minOf(switchPending.length, switchMarker.length - 1)
                                for (k in max downTo 1) {
                                    if (switchMarker.startsWith(switchPending.substring(switchPending.length - k))) {
                                        keep = k
                                        break
                                    }
                                }
                                val emitLen = switchPending.length - keep
                                if (emitLen > 0) {
                                    emitAnswerText(switchPending.substring(0, emitLen))
                                    switchPending.delete(0, emitLen)
                                }
                                return
                            }
                        }
                        fun feedSwitchText(delta: String) {
                            if (delta.isEmpty()) return
                            switchPending.append(delta)
                            drainSwitchPending(false)
                        }
                        val report = runCatching {
                            com.chinai3.android.agent.BetterChat.run(
                                ctx, prompt, chatContext, deep, imgs,
                                voice = voice,
                                thinking = { delta ->
                                    if (!voice && delta.isNotEmpty()) {
                                        thinkStreamed = true
                                        val ev = buildJsonObject {
                                            put("aim_think", delta)
                                            put("stream", true)
                                            put("open", true)
                                            put("ts", System.currentTimeMillis())
                                        }
                                        sendChatEvent(ev.toString() + "\n")
                                    }
                                },
                                answerDelta = { delta ->
                                    feedSwitchText(delta)
                                },
                            ) { text ->
                                val ev = buildJsonObject {
                                    put("aim_plugin_progress", buildJsonObject {
                                        put("tool", "chat")
                                        put("text", text.take(2000))
                                        put("ts", System.currentTimeMillis())
                                    })
                                }
                                sendChatEvent(ev.toString() + "\n")
                            }
                        }.getOrElse { "**执行失败**：" + (it.message ?: it.javaClass.simpleName) }
                        val (process, answer) = com.chinai3.android.agent.BetterChat.splitReport(report)
                        drainSwitchPending(true)
                        fun stripSwitch(text: String): Pair<String, Boolean> {
                            if (!text.contains(switchMarker)) return text to false
                            return text.replace(switchMarker, "") to true
                        }
                        val (answerNoMarker, answerHadMarker) = stripSwitch(answer)
                        // 只认「正文」里的切换标记，不认思考/检索过程。
                        // 以前 report.contains(...) 会把思考里解释“这次不用切 Agent”
                        // 的那句话也当成切换信号，导致 Chat 永远跳到 Agent。
                        val switchNow = switchToAgent || answerHadMarker
                        val chatContent = chatAnswer.toString().ifBlank { answerNoMarker }
                        if (switchNow) {
                            closeThink()
                            if (chatContent.isNotBlank() && !answerStreamed) emitAnswerText(chatContent)
                            if (chatContent.isNotBlank()) transcriptAppend("assistant", chatContent, origin)
                            sendChatEvent(buildJsonObject {
                                put("aim_plugin_progress", buildJsonObject {
                                    put("tool", "chat")
                                    put("text", "需要实际操作，切换到 Agent 模式…")
                                    put("ts", System.currentTimeMillis())
                                })
                            }.toString() + "\n")
                            val execTurns = turns.toMutableList()
                            if (chatContent.isNotBlank()) {
                                execTurns.add("user" to ("【Chat 已生成以下内容】\n$chatContent\n\n" +
                                    "【现在请你实际操作】请按用户上面的请求操作手机/电脑；" +
                                    "如果要求写入文件，必须把以上内容按用户指定格式写入，不要重复解释。"))
                            }
                            agent.runTurn(
                                execTurns,
                                attached,
                                voice = voice,
                                onStep = { step ->
                                    currentStep = step
                                    com.chinai3.android.device.StatusNotifier.running(ctx, step)
                                    synchronized(recentSteps) {
                                        recentSteps.add(step)
                                        while (recentSteps.size > 8) recentSteps.removeAt(0)
                                    }
                                    notifier?.step(step)
                                },
                            ) { line ->
                                synchronized(turnRaw) {
                                    turnRaw.append(line)
                                }
                                ch.trySend(line).isSuccess
                            }
                            if (stopRequested.get()) summary = "已按你的要求停止"
                            transcriptAppend("assistant", agent.lastAnswer, origin)
                            return@launch
                        }
                        if (thinkStreamed) {
                            closeThink()
                        } else if (!voice && process.isNotBlank()) {
                            val ev = buildJsonObject {
                                put("aim_think", process)
                                put("open", true)
                                put("ts", System.currentTimeMillis())
                            }
                            sendChatEvent(ev.toString() + "\n")
                        }
                        if (answerStreamed) {
                            val already = streamedAnswer.toString()
                            val tail = if (answer.startsWith(already)) answer.removePrefix(already) else ""
                            if (tail.isNotBlank()) emitAnswer(tail.trimEnd() + "\n")
                            else if (!already.endsWith("\n")) emitAnswer("\n")
                        } else {
                            emitAnswer(answer.trimEnd() + "\n")
                        }
                        com.chinai3.android.agent.BetterChat.autoNextActions(answer).forEach { (label, msg) ->
                            val ev = buildJsonObject {
                                put("aim_suggest", buildJsonObject {
                                    put("label", label)
                                    put("message", msg)
                                    put("ts", System.currentTimeMillis())
                                })
                            }
                            sendChatEvent(ev.toString() + "\n")
                        }
                        transcriptAppend("assistant", answer, origin)
                        summary = "回答完成"
                    }
                } else {
                    // trySend (not send): the emit lambda is a plain (non-suspend)
                    // function, so it cannot call the suspending Channel.send.
                    agent.runTurn(
                        turns,
                        attached,
                        voice = voice,
                        onStep = { step ->
                            currentStep = step
                            com.chinai3.android.device.StatusNotifier.running(ctx, step)
                            synchronized(recentSteps) {
                                recentSteps.add(step)
                                while (recentSteps.size > 8) recentSteps.removeAt(0)
                            }
                            notifier?.step(step)
                        },
                    ) { line ->
                        // Cap: a runaway turn must not hold the whole transcript twice.
                        synchronized(turnRaw) {
                            turnRaw.append(line)
                        }
                        ch.trySend(line).isSuccess
                    }
                    if (stopRequested.get()) summary = "已按你的要求停止"
                    // 让另一个界面也能看到这轮的结果。
                    transcriptAppend("assistant", agent.lastAnswer, origin)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "agent turn failed", t)
                ok = false
                errText = t.message ?: t.javaClass.simpleName
                summary = "出错：$errText"
                ch.trySend("\n**执行失败**：$errText\n")
            } finally {
                ch.close()
                currentStep = ""
                com.chinai3.android.device.StatusNotifier.finish(ctx, ok)
                // Publish AFTER the stream ends: a reader that sees the new seq
                // must also see the final verdict, never a half-updated pair.
                turnSeq += 1
                turnFailed = !ok
                turnError = errText
                notifier?.finish(ok, summary)
                // "帮切回 ChinAI3": only when the user is not already looking at
                // it, and only if they left the toggle on.
                // Come back when the task is done — but not when the whole
                // point was to leave something playing (a video, music). Pulling
                // the user out of that is worse than not returning.
                val app = ctx.applicationContext as? com.chinai3.android.App
                val wantReturn = agent.shouldReturnToApp()
                Log.i(
                    TAG,
                    "focus: ok=$ok stopped=${stopRequested.get()} " +
                        "autoReturn=${shouldAutoReturn()} want=$wantReturn " +
                        "uiVisible=${app?.uiVisible} ${agent.focusDebug()}",
                )
                if (ok && !stopRequested.get() && shouldAutoReturn() && wantReturn) {
                    if (app != null && !app.uiVisible) notifier?.bringToFront()
                }
            }
        }

        call.respondTextWriter(ContentType.Text.Plain.withCharset(Charsets.UTF_8)) {
            for (line in ch) {
                write(line)
                flush()
            }
        }
        job.cancel()
    }


    /**
     * Runs one schedule item's task prompt through the agent and records the
     * result. Shared by the "执行" button and the daily ticker.
     */
    private suspend fun runScheduleItem(id: String, prompt: String): String {
        val out = StringBuilder()
        runCatching {
            agent.runTurn(listOf("user" to prompt)) { line ->
                // Keep only human-readable text, not the aim_* protocol lines.
                if (!line.trimStart().startsWith("{")) out.append(line)
            }
        }.onFailure { out.append("执行出错：").append(it.message) }
        val summary = out.toString().trim().take(200)
        val now = System.currentTimeMillis()
        schedule.mutate { list ->
            val i = list.indexOfFirst { it.str("id") == id }
            if (i >= 0) {
                val cur = list[i]
                list[i] = buildJsonObject {
                    cur.forEach { (k, v) ->
                        if (k != "result" && k != "ran_at" && k != "last_run_day") put(k, v)
                    }
                    put("result", summary)
                    put("ran_at", SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                        .format(Date(now)))
                    put("last_run_day", ScheduleTiming.dayKey(now))
                }
            }
        }
        return summary
    }

    /**
     * Safety net only. If the app happens to be running, check for due items
     * every few minutes; the authoritative trigger is the AlarmManager alarm in
     * ScheduleAlarmScheduler, which fires even when the app is not running.
     *
     * Double-firing is impossible: runScheduleItem stamps last_run_day and
     * isDue() refuses a second run on the same day.
     *
     * Items whose condition the UI cannot express (cron/event) never auto-fire;
     * [ScheduleTiming.describe] says so in the panel.
     */
    /** Re-arms the exact alarm for the next due item. Safe to call any time. */
    private fun armSchedule() {
        runCatching { ScheduleAlarmScheduler.reschedule(ctx) }
    }

    private fun startScheduleTicker() {
        scope.launch {
            while (true) {
                runCatching {
                    val now = System.currentTimeMillis()
                    val due = schedule.all().filter { item ->
                        ScheduleTiming.isDue(
                            item, now, item.str("last_run_day").orEmpty(),
                        )
                    }
                    for (item in due) {
                        val id = item.str("id").orEmpty()
                        val prompt = item.str("task_prompt").orEmpty()
                        if (id.isBlank() || prompt.isBlank()) continue
                        Log.i(TAG, "schedule firing: ${item.str("title")}")
                        notifier?.start("日程执行中：${item.str("title").orEmpty()}")
                        runScheduleItem(id, prompt)
                        notifier?.finish(true, "日程「${item.str("title").orEmpty()}」已执行")
                    }
                }.onFailure { Log.w(TAG, "schedule tick failed", it) }
                delay(5 * 60_000L)
            }
        }
    }

    // --------------------------------------------------------------- helpers

    /** User preference: bring ChinAI3 back when a task finishes in the background. */
    private fun transcriptAppend(role: String, content: String, origin: String) {
        val text = content.trim()
        if (text.isEmpty()) return
        transcript.add(buildJsonObject {
            put("seq", transcriptSeq.incrementAndGet())
            put("role", role)
            put("content", text)
            put("origin", origin)
        })
        synchronized(transcript) { while (transcript.size > 200) transcript.removeAt(0) }
    }

    private fun transcriptReset(turns: List<Pair<String, String>>, origin: String) {
        synchronized(transcript) { transcript.clear() }
        turns.forEach { (r, c) -> transcriptAppend(r, c, origin) }
    }

    private fun transcriptTurns(): List<Pair<String, String>> =
        synchronized(transcript) { transcript.toList() }
            .mapNotNull { o ->
                val r = o.str("role") ?: return@mapNotNull null
                val c = o.str("content") ?: return@mapNotNull null
                r to c
            }

    private fun shouldAutoReturn(): Boolean = prefs.getBoolean("auto_return", true)

    /**
     * 局域网监听：**只**暴露 /lan/info 与 /lan/message。
     *
     * 主服务绑在 127.0.0.1（它没有任何鉴权，绝对不能上局域网）；
     * 对外只开这一个极小的端口，且唯一能做的动作是"带密码投递一条消息"。
     */
    private fun startLanServer() {
        Thread({
            runCatching {
                embeddedServer(CIO, port = LAN_PORT, host = "0.0.0.0") {
                    install(ContentNegotiation) { json() }
                    routing {
                        get("/lan/info") {
                            call.respond(buildJsonObject {
                                put("id", com.chinai3.android.device.LanDiscovery.selfIdValue())
                                put("name", com.chinai3.android.device.LanDiscovery.selfName(ctx))
                                put("platform", "android")
                                put("port", LAN_PORT)
                                put("requires_password",
                                    (prefs.getString("lan_password", "") ?: "").isNotBlank())
                            })
                        }
                        post("/lan/message") {
                            val o = call.safeObj()
                            val expected = prefs.getString("lan_password", "") ?: ""
                            if (expected.isBlank()) {
                                call.respond(HttpStatusCode.Forbidden, "未设置局域网密码")
                                return@post
                            }
                            if (o.str("password") != expected) {
                                call.respond(HttpStatusCode.Unauthorized, "密码不对")
                                return@post
                            }
                            val text = o.str("text").orEmpty().trim()
                            if (text.isBlank()) {
                                call.respond(HttpStatusCode.BadRequest, "空消息")
                                return@post
                            }
                            val from = o.str("from").orEmpty().ifBlank { "局域网" }
                            lanInbox.add(buildJsonObject {
                                put("seq", lanSeq.incrementAndGet())
                                put("from", from)
                                put("text", text)
                            })
                            synchronized(lanInbox) {
                                while (lanInbox.size > 200) lanInbox.removeAt(0)
                            }
                            com.chinai3.android.device.StatusNotifier.incoming(ctx, from, text)
                            call.respond(buildJsonObject { put("ok", true) })
                        }
                    }
                }.start(wait = true)
            }.onFailure { Log.e(TAG, "lan server died", it) }
        }, "lan-server").apply { isDaemon = true }.start()
    }

    private suspend fun ApplicationCall.serveAsset(path: String, type: ContentType) {
        try {
            respondBytes(ctx.assets.open(path).use { it.readBytes() }, type)
        } catch (t: Throwable) {
            Log.w(TAG, "asset missing: $path", t)
            respond(HttpStatusCode.NotFound, "missing asset: $path")
        }
    }

    private suspend fun ApplicationCall.safeText(): String =
        runCatching { receiveText() }.getOrDefault("")

    /** Android 也优先用 DeepSeek 官方 TTS，返回 WAV；失败时退回系统 TTS。 */
    private fun deepSeekTts(text: String, voice: String): ByteArray? {
        val rawBase = (prefs.getString("web_api_base", "") ?: "").ifBlank { agent.baseUrl }
            .trim().trimEnd('/')
        val base = if (rawBase.endsWith("/v1")) rawBase.dropLast(3) else rawBase
        val key = (prefs.getString("web_api_key", "") ?: "").ifBlank { agent.apiKey }.trim()
        if (base.isBlank() || key.isBlank()) return null
        if (!base.contains("deepseek", true) &&
            !agent.providerLabel.contains("deepseek", true)
        ) return null

        val body = buildJsonObject {
            put("text", text.take(10_000))
            put("voice_id", if (voice == "tide") "tide" else "stella")
            put("format", "wav")
            put("filter_markdown", true)
        }.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL("$base/v1/tools/tts").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            return null
        }
        val bytes = runCatching { conn.inputStream.use { it.readBytes() } }.getOrNull()
        conn.disconnect()
        if (bytes == null || bytes.isEmpty()) return null
        return fixWavHeader(bytes)
    }

    /** DeepSeek 流式 WAV 的长度字段是 0xFFFFFFFF；缓冲完必须补回真实长度。 */
    private fun fixWavHeader(src: ByteArray): ByteArray {
        if (src.size < 44 || String(src, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(src, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) return src
        val out = src.copyOf()
        fun put32(off: Int, v: Int) {
            if (off + 4 > out.size) return
            out[off] = (v and 0xff).toByte()
            out[off + 1] = ((v ushr 8) and 0xff).toByte()
            out[off + 2] = ((v ushr 16) and 0xff).toByte()
            out[off + 3] = ((v ushr 24) and 0xff).toByte()
        }
        put32(4, out.size - 8)
        var i = 12
        while (i + 8 <= out.size) {
            if (out[i] == 'd'.code.toByte() && out[i + 1] == 'a'.code.toByte() &&
                out[i + 2] == 't'.code.toByte() && out[i + 3] == 'a'.code.toByte()
            ) {
                put32(i + 4, out.size - (i + 8))
                break
            }
            val sz = (out[i + 4].toInt() and 0xff) or
                ((out[i + 5].toInt() and 0xff) shl 8) or
                ((out[i + 6].toInt() and 0xff) shl 16) or
                ((out[i + 7].toInt() and 0xff) shl 24)
            if (sz <= 0) break
            i += 8 + sz + (sz and 1)
        }
        return out
    }

    /** 把原生录音 WAV 交给 DeepSeek / OpenAI 兼容 ASR。 */
    private fun transcribeWav(file: File): Pair<String?, String?> {
        val rawBase = (prefs.getString("web_api_base", "") ?: "").ifBlank { agent.baseUrl }
            .trim().trimEnd('/')
        val base = if (rawBase.endsWith("/v1")) rawBase.dropLast(3) else rawBase
        val key = (prefs.getString("web_api_key", "") ?: "").ifBlank { agent.apiKey }.trim()
        if (base.isBlank() || key.isBlank()) return null to "没有配置语音识别接口"

        val deepseek = base.contains("deepseek", true) ||
            agent.providerLabel.contains("deepseek", true)
        val boundary = "----Aim" + System.currentTimeMillis()
        val url = if (deepseek) "$base/v1/tools/asr" else "$base/audio/transcriptions"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        DataOutputStream(conn.outputStream).use { out ->
            fun field(name: String, value: String) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                out.writeBytes(value)
                out.writeBytes("\r\n")
            }
            if (!deepseek) {
                field("model", "whisper-1")
                field("language", "zh")
            }
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")
            file.inputStream().use { it.copyTo(out) }
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        if (code !in 200..299) return null to "ASR HTTP $code：${text.take(300)}"
        val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val t = obj?.get("text")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return if (t.isBlank()) null to "没有识别到语音" else t to null
    }

    private suspend fun ApplicationCall.safeObj(): JsonObject =
        runCatching { jsonFmt.parseToJsonElement(receiveText()).jsonObject }
            .getOrDefault(JsonObject(emptyMap()))

    private fun JsonObject.str(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.content }.getOrNull()
}


/** 给设置页/接口用的 Android 插件快照。 */
private fun pluginJson(): JsonObject = buildJsonObject {
    put("ok", true)
    put("dir", PluginManager.dir().absolutePath)
    put("plugins", buildJsonArray {
        PluginManager.infos().forEach { p ->
            add(buildJsonObject {
                put("id", p.id); put("name", p.name); put("version", p.version)
                put("description", p.description); put("enabled", p.enabled)
                put("error", p.error); put("dir", p.dir.absolutePath)
                put("tools", buildJsonArray {
                    p.tools.forEach { t ->
                        add(buildJsonObject {
                            put("name", t.name); put("exposed", t.exposedName)
                            put("description", t.description)
                        })
                    }
                })
            })
        }
    })
}
