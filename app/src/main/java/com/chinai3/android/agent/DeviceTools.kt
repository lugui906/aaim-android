package com.chinai3.android.agent

import android.content.Context
import android.content.Intent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.chinai3.android.device.AgentAccessibilityService
import com.chinai3.android.device.ScreenUnlocker
import com.chinai3.android.device.DeviceInfo
import com.chinai3.android.device.Ocr
import com.chinai3.android.device.Phone
import com.chinai3.android.device.ScreenCapture
import com.chinai3.android.fs.DocumentReader
import com.chinai3.android.fs.MemoryStore
import com.chinai3.android.fs.Storage
import dev.langchain4j.agent.tool.P
import dev.langchain4j.agent.tool.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The tool surface handed to the model.
 *
 * Design note on `look()`: a vision screenshot must not be returned as a tool
 * string — it would be shredded into noise by tokenisation and destroyed by the
 * JPEG's binary payload. So `look()` returns *text* (OCR + device state) and
 * stashes the encoded image in [pendingImages]; AgentRuntime then splices those
 * images into the next model turn as real multimodal content parts. The same
 * channel is used by readFile() when the target is an image, so the model can
 * actually SEE a picture from a granted folder instead of being told to look at
 * the screen. The model therefore sees BOTH the pixels and the extracted text.
 *
 * Every parameter is named EXPLICITLY via `@P(name = ...)`. Do not rely on
 * reflection finding the Kotlin parameter name: that needs the MethodParameters
 * attribute to survive kotlinc AND D8, and when it does not, LangChain4j hands
 * the model "arg0"/"arg1" and tool-calling accuracy collapses.
 */
/**
 * One image per turn.
 *
 * Holding 50 decoded screenshots (12 MB each as ARGB) plus their base64 is what
 * crashed the app. The newest image wins; an older frame is stale anyway.
 */
private const val MAX_IMAGES_PER_TURN = 1

/** Long-edge ceiling for zoomed output; beyond this it is all base64, no detail. */
private const val ZOOM_MAX_EDGE = 2048

class DeviceTools(
    private val ctx: Context,
    private val capture: ScreenCapture,
    private val storage: Storage,
    private val memory: MemoryStore,
) {
    private val info = DeviceInfo(ctx)
    private val ocr = Ocr()

    /** One image to hand to the vision model on its next turn. */
    data class ImagePart(val mime: String, val base64: String)

    private val pendingImages =
        java.util.Collections.synchronizedList(ArrayList<ImagePart>())

    /** Better 的实时进度（检索词/阅读链接/思考摘要）往这里推。 */
    @Volatile private var progressSink: ((String) -> Unit)? = null
    fun setProgressSink(sink: ((String) -> Unit)?) { progressSink = sink }

    /** 任务完成后的「下一步」按钮。 */
    @Volatile private var suggestSink: ((String, String) -> Unit)? = null
    fun setSuggestSink(sink: ((String, String) -> Unit)?) { suggestSink = sink }

    /** 当前回合用户附带的图片；主模型调用 betterChat 时随工具一起传入。 */
    fun setTurnImages(images: List<Pair<String, String>>) {
        synchronized(pendingImages) {
            pendingImages.clear()
            images.take(8).forEach { (b64, mime) ->
                pendingImages.add(ImagePart(mime, b64))
            }
        }
    }

    /** Drains the images accumulated by look()/readFile(). */
    fun takeImages(): List<ImagePart> = synchronized(pendingImages) {
        val copy = pendingImages.toList()
        pendingImages.clear()
        copy
    }

    /**
     * Serialises the whole image pipeline (decode -> encode -> base64).
     *
     * The scheduler already keeps readFile ordered, but this is the guarantee
     * that matters: two full-resolution bitmaps in flight at once is enough to
     * OOM on a low-memory device, and this cannot be forgotten by a future
     * scheduler change. Screen/UI calls are covered too — look() and zoom_in()
     * both go through [imageLock].
     */
    private val imageLock = kotlinx.coroutines.sync.Mutex()

    // ---- 内置 Better-chat ----

    @Tool("任务完成后，如果存在不需要用户补充信息的明确下一步，给用户加一个一键发送按钮。label 2-12 字，message 是点击后发送的完整指令；需要用户输入/选择时不要调用。")
    fun suggestNext(
        @P(name = "label", description = "按钮文字，2-12 字") label: String,
        @P(name = "message", description = "点击后发送的完整指令") message: String,
    ): String {
        val l = label.trim().take(20)
        val m = message.trim().take(500)
        if (l.isBlank() || m.isBlank()) return "ERROR: label/message 不能为空"
        val sink = suggestSink ?: return "已记录建议：$l"
        sink(l, m)
        return "已添加下一步按钮：$l"
    }

    @Tool("（内置研究问答）纯知识问答、图片理解、文档问答优先调用。images/documents 直接传路径（文件或文件夹，每行一个），文件夹会递归读取其中的图片/文档；明确是 Better 时不要先 readFile/OCR/看图/读文档。允许分阶段再次调用（如 PDF 先转文本）；每次 question 必须逐字保持用户原意，禁止改写或塞入自己的结论/草稿；返回后信任并原文转交，不要编造或替它改结论。")
    fun betterChat(
        @P(name = "question", description = "用户原问题，逐字复制，不要扩写") question: String,
        @P(name = "context", description = "可选原始材料：代码、报错、粘贴文本") context: String = "",
        @P(name = "deepThink", description = "图片/作业/复杂推理建议 true；普通问答 false") deepThink: Boolean = false,
        @P(name = "images", description = "要一起看的图片路径，每行一个；不要先 readFile") images: String = "",
        @P(name = "documents", description = "要作为材料的文档路径，每行一个；支持 txt/md/docx/pptx/xlsx/pdf，以及 .c/.h/.py/.js/.json 等通用文本") documents: String = "",
    ): String {
        if (!ctx.getSharedPreferences("chinai3", android.content.Context.MODE_PRIVATE).getBoolean("better_chat_enabled", true)) {
            return "ERROR: 深度回答（BetterChat）已在设置中关闭，请直接回答或改用其他工具。"
        }
        val docs = loadDocuments(documents)
        val fullContext = listOf(context.trim(), docs.trim()).filter { it.isNotBlank() }.joinToString("\n\n")
        val imgs = if (images.isNotBlank()) loadImages(images) else takeImages().map { it.base64 to it.mime }
        return BetterChat.cleanForDisplay(BetterChat.run(ctx, question, fullContext, deepThink, imgs) { line ->
            progressSink?.invoke(line)
        })
    }

    private fun splitPaths(s: String): List<String> =
        s.split('\n', ',', '，', ';', '；').map { it.trim() }.filter { it.isNotBlank() }

    private fun loadImages(paths: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val imageExts = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")
        val files = ArrayList<java.io.File>()
        for (raw in splitPaths(paths)) {
            val f = java.io.File(raw)
            when {
                f.isDirectory -> f.walkTopDown().maxDepth(4)
                    .filter { it.isFile && it.length() in 1..50_000_000 && it.extension.lowercase() in imageExts }
                    .take(160).sortedBy { it.absolutePath }.take(32).forEach { files.add(it) }
                f.isFile -> files.add(f)
            }
            if (files.size >= 32) break
        }
        for (f in files) {
            if (out.size >= 8) break
            if (!f.isFile || f.length() <= 0 || f.length() > 50_000_000) continue
            ImagePrep.base64ForModel(f)?.let { out.add(it) }
        }
        return out
    }

    private fun loadDocuments(paths: String): String {
        val sb = StringBuilder()
        val files = ArrayList<java.io.File>()
        for (raw in splitPaths(paths)) {
            val f = java.io.File(raw)
            when {
                f.isDirectory -> f.walkTopDown().maxDepth(4)
                    .filter { it.isFile && !it.name.startsWith(".") && it.length() in 1..50_000_000 }
                    .take(240).sortedBy { it.absolutePath }.take(80).forEach { files.add(it) }
                f.isFile -> files.add(f)
            }
            if (files.size >= 80) break
        }
        for (f in files) {
            if (!f.isFile || f.length() <= 0 || f.length() > 50_000_000) continue
            val t = runCatching {
                com.chinai3.android.fs.DocumentReader.extract(f, ctx)
            }.getOrNull().orEmpty()
            if (t.isBlank()) continue
            sb.append("\n\n===== 文档：").append(f.name).append(" =====\n").append(t.take(150_000))
            if (sb.length >= 240_000) break
        }
        return sb.toString().trim()
    }

    // ---- 会话内执行计划（不落盘，新建对话即失效） ----
    private data class PlanStep(val text: String, var status: String = "todo", var note: String = "")
    private val planLock = Any()
    private var planTitle = ""
    private val planSteps = ArrayList<PlanStep>()

    fun resetPlan() {
        synchronized(planLock) {
            planTitle = ""
            planSteps.clear()
        }
    }

    /**
     * 给 Web UI 的实时计划面板用的快照。
     *
     * 工具是阻塞执行的，planSet/planUpdate 没法直接往流里写事件；前端每秒拉一次
     * /api/plan，比给每个工具加 emit 回调更简单，也不会把计划写进对话历史。
     */
    fun planSnapshot(): JsonObject = synchronized(planLock) {
        buildJsonObject {
            put("title", planTitle)
            put("updated", System.currentTimeMillis())
            put("done", planSteps.count { it.status == "done" })
            put("total", planSteps.size)
            put("steps", buildJsonArray {
                planSteps.forEach { s ->
                    add(buildJsonObject {
                        put("text", s.text)
                        put("status", s.status)
                        put("note", s.note)
                    })
                }
            })
        }
    }

    private fun renderPlan(): String {
        if (planSteps.isEmpty()) return "当前没有任务拆解。多步任务先用 planSet 拆解。"
        val head = if (planTitle.isBlank()) "任务拆解" else "任务拆解：$planTitle"
        val body = planSteps.mapIndexed { i, s ->
            val mark = when (s.status) {
                "done" -> "[x]"; "doing" -> "[>]"; "blocked" -> "[!]"; else -> "[ ]"
            }
            val note = if (s.note.isBlank()) "" else " — ${s.note}"
            "$mark ${i + 1}. ${s.text}$note"
        }.joinToString("\n")
        val done = planSteps.count { it.status == "done" }
        return "$head（$done/${planSteps.size}）\n$body"
    }

    private fun offerImage(mime: String, base64: String) {
        synchronized(pendingImages) {
            // Keep only the most recent image: an older frame is stale anyway,
            // and holding several full-resolution screenshots is what ran the
            // app out of memory.
            while (pendingImages.size >= MAX_IMAGES_PER_TURN) {
                pendingImages.removeAt(0)
            }
            pendingImages.add(ImagePart(mime, base64))
        }
    }

    private fun requireA11y(): String? =
        if (AgentAccessibilityService.isEnabled) null
        else "ERROR: 手势服务未启用。请到 设置→无障碍→已安装的服务 里开启「Aaim 屏幕控制」。" +
                "（未开启时 AI 仍可通过截图+文字识别了解屏幕，但无法点击。）"

    // ------------------------------------------------------------ perception

    /**
     * The PRIMARY eye: read the screen through the accessibility tree.
     *
     * Exact labels, exact bounds, real clickability — a few hundred bytes instead
     * of a screenshot plus a vision round-trip. An uninformative reading is the
     * signal to fall back to look().
     */
    @Tool(
        "读取当前屏幕上的所有可点内容（文字、按钮、输入框及其坐标）。" +
            "**这是你的主要眼睛，比截图更快更准，每次动手前优先用它。**" +
            "如果返回内容很少，说明这个界面没有无障碍信息（游戏/视频/自绘界面），再改用 look() 看截图。"
    )
    fun readScreen(): String = readScreenWith(1200, 20_000)

    @Tool(
        "读取**完整**的无障碍树（不截断）。只在 read_screen 明确提示「已截断」、" +
            "而你确实需要界面上其余内容时调用——它会很长，会明显占用上下文。"
    )
    fun readScreenAll(): String = readScreenWith(20_000, 120_000)

    private fun readScreenWith(maxNodes: Int, maxChars: Int): String {
        requireA11y()?.let { return it }
        val svc = AgentAccessibilityService.instance
            ?: return "ERROR: 手势服务未启用"
        val r = svc.readScreen(maxNodes, maxChars)
        if (!r.isInformative) {
            return "这个界面几乎没有无障碍信息（读到 ${r.nodeCount} 个节点，" +
                "其中文字 ${r.textCount}、可点 ${r.actionableCount}）。请改用 look() 看截图。"
        }
        return buildString {
            append("foreground=").append(svc.foregroundPackage()).append('\n')
            append("下面是可点内容，坐标可直接用于 tap：\n")
            append(r.text)
            if (r.truncated) {
                // 静默截断会让模型"以为界面上没有这个东西"，所以必须明说，
                // 并给出两条能继续的路。
                append("\n[已截断] 这次只列出了前 ${r.emitted} 个控件")
                append("（访问到 ${r.nodeCount} 个节点就到达上限）。界面上还有内容没显示。\n")
                append("要继续，二选一：\n")
                append("  1) 用 scroll/swipe 把后面的内容滚进视野，再 read_screen()；\n")
                append("  2) 调用 readScreenAll() 一次读取完整界面（很长，谨慎用）。\n")
            }
        }
    }

    /**
     * The FALLBACK eye: screenshot + OCR + a real image for the vision model.
     *
     * Only says "grant screen recording" when that is actually the problem:
     * a transient grab failure used to be reported as a missing permission,
     * which sent the agent off asking the user to re-authorise something that
     * was already working.
     */
    private fun captureFailureMessage(): String {
        val err = capture.lastError
        return if (ScreenCapture.isPermissionProblem(err)) {
            if (AgentAccessibilityService.isEnabled) {
                // 无障碍开着 = 手是好的，只是眼睛没开。AI 自己就能把这个权限申请下来，
                // 不该把一个它做得到的操作甩给用户。
                "ERROR: 未获得屏幕录制权限（$err）。**你现在就能自己开**：" +
                    "调用 requestScreenCapture()，然后用 read_screen() 找到" +
                    "「立即开始」/「允许」/「共享」并 tap。不要叫用户手动操作。"
            } else {
                "ERROR: 未获得屏幕录制权限（$err）。无障碍也没开，你点不了系统弹窗，" +
                    "请让用户在「设置 → 权限与设备」里授予录屏权限。"
            }
        } else {
            "ERROR: 这次没抓到画面（$err，可能是系统繁忙或画面切换瞬间）。" +
                "直接再调用一次 look() 重试即可，不要要求用户重新授权。"
        }
    }

    @Tool("截取当前屏幕图像给视觉模型看。仅在 read_screen 给不出信息时使用（游戏、视频、自绘界面）。同一屏不要连续重复截图；需要细节用 zoomIn 指定区域，最多两次。")
    fun look(): String = runBlocking {
        // One image pipeline at a time: see imageLock. A Mutex (not synchronized)
        // because OCR suspends and Kotlin forbids suspension inside a critial section.
        imageLock.withLock {
            // Ask for a frame newer than the cached one so a look() right after an
            // action can actually observe the change; a static screen falls back to
            // the cache instead of failing.
            // 250ms, not 900: MediaProjection delivers within a frame or two, and if
            // the screen is static the cached frame is the correct one anyway. This
            // was a fixed ~1s tax on every look().
            val bmp = capture.grabFreshBlocking(250L) ?: capture.grabBlocking()
                ?: return@withLock captureFailureMessage()
            try {
                val hits = try { ocr.read(bmp) } catch (t: Throwable) { emptyList() }
                offerImage("image/png", capture.toBase64(capture.toVisionPng(bmp)))

                val sb = StringBuilder()
                sb.append("screen=").append(bmp.width).append('x').append(bmp.height)
                    .append(" density=").append(ctx.resources.displayMetrics.densityDpi).append('\n')
                sb.append("foreground=").append(info.foregroundPackage()).append('\n')
                sb.append("ocr_hits=").append(hits.size).append('\n')
                if (hits.isEmpty()) {
                    val why = ocr.lastError
                    if (why != null) {
                        sb.append("(文字识别失败：").append(why).append(")\n")
                    } else {
                        sb.append("(未识别到文字，可能是纯图片/视频界面，请直接看截图)\n")
                    }
                } else {
                    for (h in hits.take(60)) {
                        sb.append("  @(").append(h.x).append(',').append(h.y)
                            .append(") \"").append(h.text.replace('\n', ' ').take(90)).append("\"\n")
                    }
                }
                if (!AgentAccessibilityService.isEnabled) {
                    sb.append("[a11y=OFF] 手势未启用，只能观察不能操作\n")
                }
                sb.toString()
            } finally {
                bmp.recycle()
            }
        }
    }

    // ------------------------------------------------------------- movement

    @Tool("点击屏幕上的一个坐标点。x/y 是 look() 返回的坐标系中的像素值。")
    fun tap(
        @P(name = "x", description = "横坐标像素") x: Int,
        @P(name = "y", description = "纵坐标像素") y: Int,
    ): String {
        requireA11y()?.let { return it }
        val w = AgentAccessibilityService.instance?.screenWidth() ?: 1080
        val h = AgentAccessibilityService.instance?.screenHeight() ?: 1920
        if (x !in 0..w || y !in 0..h) return "ERROR: 坐标 ($x,$y) 超出屏幕 ${w}x$h"
        runBlocking { AgentAccessibilityService.instance?.tap(x, y) }
        return "tapped ($x,$y)"
    }

    @Tool("按屏幕上的文字点击，优先使用这个而不是坐标点。会先在无障碍控件树里精确定位，找不到再用 OCR。")
    fun tapText(
        @P(name = "text", description = "屏幕上要找的文字，例如“搜索”或“下一步”") text: String,
    ): String {
        requireA11y()?.let { return it }
        val svc = AgentAccessibilityService.instance

        // 1. Accessibility tree: the label is the app's own string and the bounds
        //    are the real widget, so this is exact and needs no screenshot.
        svc?.findNodeByText(text)?.let { hit ->
            runBlocking { svc.tap(hit.x, hit.y) }
            return "tapped \"${hit.label}\" at (${hit.x},${hit.y}) via a11y tree"
        }

        // 2. OCR on a screenshot — the fallback for self-drawn / canvas UIs.
        return runBlocking {
            val bmp = capture.grabFreshBlocking(500L) ?: capture.grabBlocking()
                ?: return@runBlocking captureFailureMessage()
            try {
                val hit = ocr.find(bmp, text)
                    ?: return@runBlocking "ERROR: 屏幕上没找到文字「$text」。" +
                        "先用 read_screen() 或 look() 看看实际有哪些文字。"
                AgentAccessibilityService.instance?.tap(hit.x, hit.y)
                "tapped \"${hit.text}\" at (${hit.x},${hit.y}) via OCR"
            } finally {
                bmp.recycle()
            }
        }
    }

    @Tool("长按屏幕某个坐标点。")
    fun longPress(
        @P(name = "x", description = "横坐标像素") x: Int,
        @P(name = "y", description = "纵坐标像素") y: Int,
    ): String {
        requireA11y()?.let { return it }
        runBlocking { AgentAccessibilityService.instance?.longPress(x, y) }
        return "long-pressed ($x,$y)"
    }

    @Tool("在两个坐标点之间滑动，例如从下往上滑就是翻到下一页。")
    fun swipe(
        @P(name = "x1", description = "起点横坐标") x1: Int,
        @P(name = "y1", description = "起点纵坐标") y1: Int,
        @P(name = "x2", description = "终点横坐标") x2: Int,
        @P(name = "y2", description = "终点纵坐标") y2: Int,
    ): String {
        requireA11y()?.let { return it }
        runBlocking { AgentAccessibilityService.instance?.swipe(x1, y1, x2, y2) }
        return "swiped ($x1,$y1)->($x2,$y2)"
    }

    @Tool("滚动屏幕。direction 取 down(向下看更多) / up(向上看更多) / left / right。")
    fun scroll(
        @P(name = "direction", description = "滚动方向 down/up/left/right") direction: String,
    ): String {
        requireA11y()?.let { return it }
        val svc = AgentAccessibilityService.instance ?: return "ERROR: 手势服务未启用"
        val ok = runBlocking { svc.scroll(svc.screenWidth() / 2, svc.screenHeight() / 2, direction) }
        return if (ok) "scrolled $direction" else "ERROR: 滚动失败 $direction"
    }

    // ----------------------------------------------------------------- keys

    @Tool("按系统按键。key 取 back(返回) / home(桌面) / recents(多任务) / notifications / quick_settings / power_menu。")
    fun press(@P(name = "key", description = "按键名") key: String): String {
        requireA11y()?.let { return it }
        val ok = AgentAccessibilityService.instance?.globalAction(key) ?: false
        return if (ok) "pressed $key" else "ERROR: 不支持的按键 $key"
    }

    @Tool("向当前获得焦点的输入框输入文字。中文请直接传原文。")
    fun typeText(@P(name = "text", description = "要输入的文字") text: String): String {
        requireA11y()?.let { return it }
        val svc = AgentAccessibilityService.instance ?: return "ERROR: 手势服务未启用"
        val root = svc.rootInActiveWindow ?: return "ERROR: 取不到当前窗口"
        val node = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return "ERROR: 当前没有获得焦点的输入框，先 tap_text 点一下输入框"
        val ok = try {
            val args = android.os.Bundle().apply {
                putCharSequence(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text,
                )
            }
            node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (t: Throwable) { false }
        return if (ok) "typed ${text.length} chars" else "ERROR: 输入失败"
    }

    // ----------------------------------------------------------------- apps

    @Tool("列出手机上已安装的可启动应用。")
    fun listApps(): String {
        val apps = info.launcherApps()
        val sb = StringBuilder("installed_apps=${apps.size}\n")
        for (a in apps.take(120)) sb.append("  ").append(a.pkg).append("  ").append(a.label).append('\n')
        return sb.toString()
    }

    @Tool("启动一个应用。app 可以是包名 com.xxx，也可以是应用名里的关键字。")
    fun launchApp(@P(name = "app", description = "包名或应用名关键字") app: String): String {
        val apps = info.launcherApps()
        val direct = apps.firstOrNull { it.pkg == app }
        val hit = direct ?: apps.firstOrNull {
            it.label.contains(app, ignoreCase = true) || app.contains(it.label, ignoreCase = true)
        } ?: return "ERROR: 没找到应用「$app」。先调用 listApps() 看看有哪些。"
        return info.launch(hit.pkg)
    }

    // ------------------------------------------------------------ clipboard

    @Tool("读取剪贴板内容。")
    fun clipboardGet(): String = info.clipboardGet().ifEmpty { "(剪贴板为空)" }

    @Tool("把文字写入剪贴板。")
    fun clipboardSet(@P(name = "text", description = "要复制的文字") text: String): String =
        info.clipboardSet(text)

    // ---------------------------------------------------------------- files

    @Tool(
        "读取文件内容。支持纯文本/代码/csv/json，也支持 Word(.docx)、PPT(.pptx)、Excel(.xlsx)、PDF。" +
            "**图片也可以直接读**——它会被送进视觉模型，你能真的看到它。旧版 .doc/.ppt/.xls 不支持。\n" +
            "默认读取**完整文件，不截断**。只有超大文件（几万字以上）才需要自己传 offset / limit " +
            "分段读；返回里会写明读到的范围。同一文件已读过且未修改，不要重复读。"
    )
    fun readFile(
        @P(name = "path", description = "文件路径") path: String,
        @P(name = "offset", description = "从第几个字符开始读（0 起）。默认 0。") offset: Int = 0,
        @P(name = "limit", description = "最多读多少个字符。0 = 读到文件末尾（默认，不截断）。") limit: Int = 0,
    ): String {
        val f = resolveFile(path)
        val name = f?.name ?: path.substringAfterLast('/')

        // Images go to the vision model rather than being decoded as text. The
        // bytes are read through Storage so this works for files in a granted
        // SAF folder too, not just the app workspace.
        if (DocumentReader.isImage(name)) {
            if (Attachments.mimeOf(name) == null) return "ERROR: 不认识的图片格式：$name"
            // Not a suspend function, so bridge into the shared Mutex with runBlocking.
            return runBlocking { imageLock.withLock {
                val bytes = storage.readBytes(path)
                    ?: return@withLock "ERROR: 读不到图片「$path」。可以先 listDir 确认路径，" +
                        "或让用户重新授权那个文件夹。"
                if (bytes.isEmpty()) return@withLock "ERROR: 图片「$path」是空文件"
                // 原文件字节永远不动；发给模型的副本按 EXIF 摆正、必要时转 PNG，
                // 否则手机竖拍照片会以横躺姿态到达视觉模型。
                val prepared = ImagePrep.base64ForModel(bytes, name)
                    ?: return@withLock "ERROR: 图片「$path」无法读取"
                offerImage(prepared.second, prepared.first)
                "已把图片「$name」（原文件 ${bytes.size / 1024} KB，${prepared.second}）作为图像发给你了；" +
                    "原文件未被修改，副本已按 EXIF 摆正。下一轮你就能看到它。"
            } }
        }

        if (f != null && f.isFile) {
            val extracted = DocumentReader.extract(f, ctx)
            if (extracted != null) {
                return "${f.name} 的内容：\n\n" + sliceRead(extracted, offset, limit)
            }
            val ext = DocumentReader.extOf(f.name).lowercase()
            if (ext in setOf("doc", "ppt", "xls")) {
                return "ERROR: 旧版 .$ext 二进制格式无法解析。请让用户另存为 .docx/.pptx/.xlsx 再试。"
            }
            // 视频/音频/压缩包等不是文本。以前会把整段二进制按 UTF-8 读成
            // 一坨乱码，几十 MB 文件甚至卡住几十秒；直接说明不要用 readFile。
            if (ext in setOf("mp4", "mov", "mkv", "avi", "webm", "mp3", "wav", "m4a", "aac",
                    "zip", "rar", "7z", "gz", "tar", "apk", "exe", "dll", "so", "bin")) {
                return "ERROR: readFile 不读二进制/媒体文件（.$ext）。需要分析视频/音频请先提取文字或截图。"
            }
        }
        // Fall back to the SAF tree / workspace text reader.
        val text = storage.read(path)
        if (text.startsWith("ERROR:")) return text
        return sliceRead(text, offset, limit)
    }

    /**
     * 显式分段，而不是静默截断。
     *
     * 默认 (offset=0, limit=0) 返回全文；只有调用方主动要范围时才切片，并在
     * 末尾说明读了哪一段、还剩多少。这样模型永远知道文件有没有被读完。
     */
    private fun sliceRead(text: String, offset: Int, limit: Int): String {
        val from = offset.coerceIn(0, text.length)
        if (from == 0 && limit <= 0) return text
        val to = if (limit > 0) (from + limit).coerceAtMost(text.length) else text.length
        if (from == 0 && to >= text.length) return text
        val body = text.substring(from, to)
        val tail = if (to < text.length) "；继续读请把 offset 设为 $to" else "；已到文件末尾"
        return body + "\n\n[读取范围：第 ${from + 1}–$to 字，共 ${text.length} 字$tail]"
    }

    @Tool(
        "写入文件。content 是完整内容（默认覆盖）。\n" +
            "**支持生成真正的 Office 文件**，按扩展名自动选择格式：\n" +
            "  .docx —— 一行一段，空行是空段落，`#` 开头的行加粗；\n" +
            "  .xlsx —— 一行一表，优先按 Tab 分列，其次逗号，再次竖线；\n" +
            "  .pptx —— 用 `# 标题` 或单独一行 `---` 分页，其余行是该页正文；\n" +
            "  .pdf —— 自动排版成 A4 PDF 并分页；\n" +
            "  其它扩展名（.md/.txt/.json/.csv…）按纯文本写入。\n" +
            "所以用户要 Word / Excel / PPT 时直接 writeFile 到 .docx/.xlsx/.pptx，" +
            "**不要说只能写文本**。\n" +
            "工具本身不限制内容长度；在模型单次输出上限内可一次写完，超长再用 appendFile 从断点续写。docx/xlsx/pptx 不要用 appendFile 分段。"
    )
    fun writeFile(
        @P(name = "path", description = "文件路径") path: String,
        @P(name = "content", description = "完整文件内容，不限长度") content: String,
    ): String = storage.write(path, content)

    @Tool("把内容追加到文件末尾。内容不限长度；只用于纯文本，docx/xlsx/pptx 不要用 appendFile。")
    fun appendFile(
        @P(name = "path", description = "文件路径") path: String,
        @P(name = "content", description = "要追加的内容") content: String,
    ): String = storage.write(path, content, append = true)

    @Tool(
        "读取 Office 文档的**结构化内容**：docx 按段落（标题带 [H1]/[B] 标记）、" +
            "xlsx 按单元格（A1: 值）、pptx 按每页（标题 + 正文）。\n" +
            "读 docx/xlsx/pptx **先用它**，不要用 readFile 去读二进制。"
    )
    fun readDocument(
        @P(name = "path", description = "文档路径（.docx / .xlsx / .pptx）") path: String,
    ): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        if (!com.chinai3.android.fs.DocumentModel.supports(ext)) {
            return "ERROR: 只支持 docx/xlsx/pptx（当前 .$ext）"
        }
        val bytes = storage.readBytes(path)
            ?: return "ERROR: 读不到文件：$path"
        return com.chinai3.android.fs.DocumentModel.read(bytes, ext)
    }

    @Tool(
        "**增量编辑**已有的 Office 文档（不重写整篇）。ops 是 JSON 数组：\n" +
            "  docx: {\"paragraph\":{\"text\":\"…\",\"style\":\"h1|h2|h3|bullet|normal\"}}  （追加到末尾）\n" +
            "  xlsx: {\"cell\":{\"ref\":\"B2\",\"value\":\"42\"}}                        （改一个单元格）\n" +
            "  pptx: {\"slide\":{\"title\":\"…\",\"bullets\":[\"a\",\"b\"]}}               （末尾加一页）\n" +
            "例：`[{\"paragraph\":{\"text\":\"结论\",\"style\":\"h1\"}},{\"paragraph\":{\"text\":\"甲\",\"style\":\"bullet\"}}]`"
    )
    fun editDocument(
        @P(name = "path", description = "文档路径（.docx / .xlsx / .pptx）") path: String,
        @P(name = "ops", description = "JSON 数组，见工具说明") ops: String,
    ): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        if (!com.chinai3.android.fs.DocumentModel.supports(ext)) {
            return "ERROR: 只支持 docx/xlsx/pptx（当前 .$ext）"
        }
        val bytes = storage.readBytes(path)
            ?: return "ERROR: 读不到文件：$path"
        val (out, msg) = com.chinai3.android.fs.DocumentModel.edit(bytes, ext, ops)
        if (msg.startsWith("ERROR")) return msg
        val wrote = storage.writeBytes(path, out)
        return if (wrote.startsWith("wrote")) "$msg -> $path" else wrote
    }

    @Tool(
        "用**你自己设计的模板/主题**生成 PPT。spec 是 JSON：\n" +
            "{\"theme\":{\"bg\":\"0F1720\",\"title\":\"FFFFFF\",\"body\":\"C9D1D9\"," +
            "\"title_size\":40,\"body_size\":20,\"font\":\"Microsoft YaHei\"},\n" +
            " \"slides\":[{\"title\":\"封面\",\"layout\":\"title\"},\n" +
            "           {\"title\":\"要点\",\"bullets\":[\"甲\",\"乙\"],\"layout\":\"bullets\"}]}\n" +
            "可选 \"template\": \"<已有 pptx 路径>\" 用它的母版/版式当底板。\n" +
            "颜色是 6 位十六进制（不带 #）；layout 可选 title / bullets / section。"
    )
    fun makePptx(
        @P(name = "path", description = "输出的 .pptx 路径") path: String,
        @P(name = "spec", description = "JSON：theme + slides（+ 可选 template）") spec: String,
    ): String {
        val root = runCatching {
            Json.parseToJsonElement(spec) as JsonObject
        }.getOrNull() ?: return "ERROR: spec 不是合法的 JSON 对象"

        val tplPath = (root["template"] as? JsonPrimitive)?.contentOrNull

        val template: ByteArray = if (!tplPath.isNullOrBlank()) {
            storage.readBytes(tplPath)
                ?: return "ERROR: 读不到底板文件：$tplPath"
        } else {
            ctx.resources.openRawResource(com.chinai3.android.R.raw.pptx_template)
                .use { it.readBytes() }
        }

        val out = com.chinai3.android.fs.OfficeFiles.pptxFromSpec(template, spec)
            ?: return "ERROR: spec 里没有可用的 slides（或底板不是 pptx）"
        val wrote = storage.writeBytes(path, out)
        return if (wrote.startsWith("wrote")) "已生成 PPT（${out.size} 字节）：$path" else wrote
    }

    @Tool("列出目录内容。path 为空表示根目录。")
    fun listDir(@P(name = "path", description = "目录路径，空表示根目录") path: String = ""): String =
        storage.list(path)

    @Tool("创建目录（父目录会自动创建）。")
    fun mkdir(@P(name = "path", description = "目录路径") path: String): String = storage.mkdir(path)

    @Tool("重命名或移动文件/目录。from 是现有路径，to 是新路径（可以只改名字，也可以换目录）。")
    fun renameFile(
        @P(name = "from", description = "现有路径") from: String,
        @P(name = "to", description = "新路径或新文件名") to: String,
    ): String = storage.rename(from, to)

    @Tool("复制文件或目录。目录会递归复制。")
    fun copyFile(
        @P(name = "from", description = "源路径") from: String,
        @P(name = "to", description = "目标路径") to: String,
    ): String = storage.copy(from, to)

    @Tool("删除文件或目录。这是不可逆操作，删除前必须先向用户确认。")
    fun deleteFile(@P(name = "path", description = "路径") path: String): String = storage.delete(path)

    private fun resolveFile(path: String): java.io.File? {
        runCatching { java.io.File(path).takeIf { it.isFile } }.getOrNull()?.let { return it }
        return runCatching { storage.workspaceFile(path).takeIf { it.isFile } }.getOrNull()
    }

    // ------------------------------------------------------- 执行计划（会话内）

    @Tool(
        "（任务拆解）多步任务先拆成 3–7 个可验证步骤：steps 用换行分隔。只在本对话有效、不写文件。\n" +
            "用户能在输入框上方的计划面板里实时看到每一格的状态，不要只在正文里重复清单。"
    )
    fun planSet(
        @P(name = "title", description = "计划目标，一句话") title: String,
        @P(name = "steps", description = "步骤，用换行分隔") steps: String,
    ): String {
        val items = steps.split('\n', '；', ';')
            .map { it.trim().trimStart('-', '*', '·', ' ') }
            .filter { it.isNotBlank() }
        if (items.isEmpty()) return "ERROR: 计划为空"
        synchronized(planLock) {
            planTitle = title.trim()
            planSteps.clear()
            items.forEach { planSteps.add(PlanStep(it)) }
        }
        return renderPlan()
    }

    @Tool(
        "（任务拆解）更新某一步：index 从 1 开始，status = todo/doing/done/blocked，" +
            "note 填验收证据（看到什么、读到了什么、文件内容）。"
    )
    fun planUpdate(
        @P(name = "index", description = "第几步，从 1 开始") index: Int,
        @P(name = "status", description = "todo / doing / done / blocked") status: String = "done",
        @P(name = "note", description = "验收证据，可留空") note: String = "",
    ): String {
        synchronized(planLock) {
            if (index < 1 || index > planSteps.size) {
                return "ERROR: index 越界（1..${planSteps.size}）"
            }
            val s = planSteps[index - 1]
            s.status = when (status.lowercase()) {
                "done", "doing", "blocked", "todo" -> status.lowercase()
                else -> "done"
            }
            if (note.isNotBlank()) s.note = note.trim()
        }
        return renderPlan()
    }

    @Tool("（任务拆解）查看当前任务拆解和完成情况。")
    fun planStatus(): String = synchronized(planLock) { renderPlan() }

    @Tool("（任务拆解）清空当前任务拆解（任务结束或换话题时）。")
    fun planClear(): String {
        resetPlan()
        return "计划已清空"
    }

    // ------------------------------------------------------------- long-term memory

    @Tool(
        "保存一条长期记忆：只写一句 ≤80 字的稳定偏好/环境事实/项目状态。" +
            "不要写临时任务、命令输出、文件全文或整段回答。可以在内容前加可选标签：[习惯] / [职业] / [App]。"
    )
    fun remember(
        @P(name = "content", description = "要记住的内容，用一句简洁的话描述") content: String,
    ): String {
        val body = content.trim()
        if (body.isEmpty()) return "内容不能为空。"
        memory.append(body)
        return "已记住（当前 ${memory.entries().size} 条）。"
    }

    @Tool(
        "删除一条或多条长期记忆。按内容关键词做包含匹配，" +
            "所以给一个关键词就能删掉所有提到它的条目。记忆过时或记错时用它。"
    )
    fun forget(
        @P(name = "content", description = "要删除的内容里包含的关键词") content: String,
    ): String {
        val needle = content.trim()
        if (needle.isEmpty()) return "关键词不能为空。"
        val n = memory.remove(needle)
        return if (n > 0) "已删除 $n 条包含「$needle」的记忆。"
        else "没找到包含「$needle」的记忆。"
    }

    @Tool("查看目前保存的全部长期记忆。")
    fun memories(): String = memory.display(12_000).ifBlank { "（暂无记忆）" }

    // ----------------------------------------------------------------- zoom

    @Tool(
        "把图像的某个区域放大后再看。**看不清小字时（金额、时间、设置项、验证码）先用它**，" +
            "比反复 look() 有效得多。path 留空表示当前屏幕；x/y/width/height 留空表示整幅；" +
            "scale 是放大倍数（1–4，默认 2）。放大后的图像会直接送给你的视觉模型。" +
            "同一区域最多放大一次；仍看不清就说明原因，不要继续放大。"
    )
    fun zoomIn(
        @P(name = "path", description = "图片文件路径；留空=当前屏幕") path: String = "",
        @P(name = "x", description = "区域左上角横坐标（源图像素）；-1=整幅") x: Int = -1,
        @P(name = "y", description = "区域左上角纵坐标；-1=整幅") y: Int = -1,
        @P(name = "width", description = "区域宽度；0=到右边界") width: Int = 0,
        @P(name = "height", description = "区域高度；0=到下边界") height: Int = 0,
        @P(name = "scale", description = "放大倍数 1–4，默认 2") scale: Int = 2,
    ): String = runBlocking {
        // Same lock as look(): never two full-resolution bitmaps in flight.
        imageLock.withLock {
            val src: android.graphics.Bitmap = if (path.isBlank()) {
                (capture.grabFreshBlocking(250L) ?: capture.grabBlocking())
                    ?: return@withLock captureFailureMessage()
            } else {
                val bytes = storage.readBytes(path)
                    ?: return@withLock "ERROR: 读不到图片「$path」"
                val opts = android.graphics.BitmapFactory.Options().apply {
                    // Decode at a bounded size: a 12-megapixel photo is 48 MB as an
                    // ARGB bitmap, which alone can OOM the app.
                    inSampleSize = sampleSizeFor(bytes.size)
                }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    ?: return@withLock "ERROR: 「$path」不是能解码的图片"
            }

            try {
                val w = src.width
                val h = src.height
                val left = if (x < 0) 0 else x.coerceIn(0, w - 1)
                val top = if (y < 0) 0 else y.coerceIn(0, h - 1)
                val cw = if (width <= 0) w - left else width.coerceIn(1, w - left)
                val ch = if (height <= 0) h - top else height.coerceIn(1, h - top)

                val factor = scale.coerceIn(1, 4)
                val region = android.graphics.Bitmap.createBitmap(src, left, top, cw, ch)

                // Cap the long edge: a 4x blow-up of a full screen would be tens of
                // megabytes of base64 and would gain nothing the model can use.
                val capped = minOf(factor.toDouble(), ZOOM_MAX_EDGE.toDouble() / maxOf(region.width, region.height))
                val outW = (region.width * capped).toInt().coerceAtLeast(1)
                val outH = (region.height * capped).toInt().coerceAtLeast(1)
                val scaled = if (outW != region.width || outH != region.height) {
                    android.graphics.Bitmap.createScaledBitmap(region, outW, outH, true)
                } else region
                if (scaled !== region) region.recycle()

                val png = capture.toVisionPng(scaled)
                if (scaled !== src) scaled.recycle()
                offerImage("image/png", capture.toBase64(png))

                val effective = if (capped < factor) capped else factor.toDouble()
                "已放大区域 (${left},${top}) ${cw}x${ch} ×${"%.1f".format(effective)}" +
                    "（输出 ${outW}x${outH}，${png.size / 1024} KB），图像已发给你。" +
                    (if (capped < factor) "（倍数被 ${ZOOM_MAX_EDGE}px 上限压到 ${"%.1f".format(capped)}×）" else "")
            } finally {
                src.recycle()
            }
        }
    }

    /** Powers of two only, per BitmapFactory: keep the decoded bitmap sane. */
    private fun sampleSizeFor(byteCount: Int): Int = when {
        byteCount > 12_000_000 -> 4
        byteCount > 4_000_000 -> 2
        else -> 1
    }

    // ------------------------------------------------------------- 局域网

    @Tool(
        "扫描同一 Wi-Fi 下的其他 Aaim（电脑/手机）。返回名称、平台、地址，" +
            "以及是否已经配过密码。**发消息前先用它**。"
    )
    fun lanPeers(): String {
        val peers = com.chinai3.android.device.LanDiscovery.scan()
        if (peers.isEmpty()) {
            return "没发现设备。确认对方开着 Aaim、和本机在同一 Wi-Fi、且允许局域网访问。"
        }
        return peers.joinToString("\n") { p ->
            val paired = com.chinai3.android.device.LanDiscovery.paired(ctx, p.host) != null
            "- ${p.name}（${p.platform}）${p.host}:${p.port}  " + if (paired) "[已配对]" else "[需要用户输入对方密码]"
        }
    }

    @Tool(
        "给局域网里的**已配对**设备发一条消息。to 填设备名或地址；没配过会失败——" +
            "这时请让用户在「设置 → 权限与设备 → 局域网」里输入一次对方的密码，**你不要索要密码**。"
    )
    fun sendLanMessage(
        @P(name = "to", description = "设备名或 IP 地址") to: String,
        @P(name = "text", description = "要发送的内容") text: String,
    ): String {
        val target = to.trim()
        if (target.isBlank() || text.isBlank()) return "ERROR: to/text 不能为空"
        val peers = com.chinai3.android.device.LanDiscovery.scan()
        val peer = peers.firstOrNull { it.host == target || it.name.equals(target, true) }
            ?: return "ERROR: 没找到「$target」。先调用 lanPeers 看有哪些设备。"
        val pw = com.chinai3.android.device.LanDiscovery.paired(ctx, peer.host)
            ?: return "ERROR: 还没配对「${peer.name}」。请让用户在设置里输入一次对方的密码。"
        val err = com.chinai3.android.device.LanDiscovery.send(
            peer.host, peer.port, pw, text,
            com.chinai3.android.device.LanDiscovery.selfName(ctx),
        )
        return if (err == null) "已发送给 ${peer.name}（${peer.host}）" else "ERROR: 发送失败：$err"
    }

    // ------------------------------------------------------- 文件夹授权

    @Tool(
        "申请文件夹授权（AI 读写文件需要）。会切到 Aaim 并弹出系统的文件夹选择器；" +
            "然后用 read_screen() 找到目标文件夹点进去，再点「使用此文件夹」/「允许」。\n" +
            "读不到用户提到的文件时先用它，不要直接说没权限。"
    )
    fun requestFolderAccess(): String {
        val c = ctx.applicationContext
        val intent = Intent(c, com.chinai3.android.MainActivity::class.java).apply {
            action = com.chinai3.android.MainActivity.ACTION_REQUEST_FOLDER
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val opened = runCatching { c.startActivity(intent); true }.getOrDefault(false)
        val a11y = AgentAccessibilityService.isEnabled
        return buildString {
            if (opened) append("已打开文件夹选择器。\n") else append("系统阻止了后台打开界面。\n")
            if (a11y) {
                append("现在用 read_screen() 看这个选择器：点进目标文件夹 → 再点「使用此文件夹」" +
                    "（或「允许」）。授权一次后会一直有效。")
            } else {
                append("无障碍未开启，你点不了系统选择器——请让用户手动选择文件夹。")
            }
        }
    }

    // ------------------------------------------------------------ 锁屏解锁

    @Tool(
        "解锁锁屏。**设备设有密码锁屏、无障碍开不了时用它**：App 会用用户存下的密码" +
            "在系统锁屏界面输入（PIN 或密码）。\n" +
            "密码由 App 直接用，**不经过你、也不会出现在返回结果里**——不要向用户索要密码。\n" +
            "如果用户没存过密码，会返回提示，让 Ta 去「设置 → 权限与设备 → 锁屏解锁」填一次。"
    )
    fun unlockScreen(): String {
        val r = ScreenUnlocker.unlock(ctx)
        return ScreenUnlocker.describe(r)
    }

    // ------------------------------------------------------------ 录屏授权

    @Tool(
        "申请屏幕录制权限（AI 的眼睛）。look() 报「未获得屏幕录制权限」时**先调用它**：" +
            "会把 Aaim 切到前台并弹出系统录屏授权框。然后立刻用 read_screen() 找到" +
            "「立即开始」/「允许」/「共享」按钮并 tap，不要叫用户自己点。"
    )
    fun requestScreenCapture(): String {
        if (capture.isProjecting) return "录屏已经开启，不用再申请。"
        val a11y = AgentAccessibilityService.isEnabled
        val c = ctx.applicationContext
        val intent = Intent(c, com.chinai3.android.MainActivity::class.java).apply {
            action = com.chinai3.android.MainActivity.ACTION_REQUEST_PROJECTION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val opened = runCatching { c.startActivity(intent); true }.getOrDefault(false)

        return buildString {
            if (opened) {
                append("已切到 Aaim 并请求弹出录屏授权框。\n")
            } else {
                append("系统阻止了后台打开界面，授权框可能没弹出来。\n")
            }
            if (a11y) {
                append("现在用 read_screen() 看当前界面：找到「立即开始」/「允许」/「共享屏幕」" +
                    "按钮并 tapText 点它。Android 14+ 可能先让你选「整个屏幕」，选完再点「共享」。\n")
                append("点完等 1–2 秒，再用 look() 验证是否真的能看到画面。")
            } else {
                append("无障碍未开启，你点不了系统弹窗：请让用户手动点「立即开始」。")
            }
        }
    }

    // ----------------------------------------------------------------- focus

    /**
     * The model's explicit answer to "should we come back to Aaim?".
     *
     * null = it never answered (crash, manual stop, empty reply). The caller then
     * falls back to the old heuristic instead of guessing in the UI.
     */
    @Volatile var focusDecision: Boolean? = null
        private set
    @Volatile var focusReason: String = ""
        private set

    fun resetFocusDecision() {
        focusDecision = null
        focusReason = ""
    }

    @Tool(
        "**真的切回 Aaim**——这是执行，不是判断。收尾前这两种情况**必须调用**：" +
            "① 任务完成，让用户看到结果；② 你要问用户问题、等他确认、或被权限/界面/信息卡住。\n" +
            "调用后 App 会立刻切到前台，用户马上能看到你的话。"
    )
    fun returnToChinai(
        @P(name = "reason", description = "一句话理由，会显示给用户") reason: String = "",
    ): String {
        focusDecision = true
        focusReason = reason.trim()
        val moved = runCatching {
            (ctx as? com.chinai3.android.App)?.notifier?.bringToFront() ?: false
        }.getOrDefault(false)
        // 返回中性结果：写"已切回 Aaim"会被模型原样转述给用户，而这个动作
        // 应该是隐形的（用户只看到 App 自己到了前台）。
        return if (moved) "ok" else "ok（系统拦住了前台切换，已在通知栏留了入口）"
    }

    @Tool(
        "**留在当前应用**（不切回）。只有用户明确表示要在当前应用继续看/听" +
            "（视频、音乐、直播）时才调用；其余情况一律用 returnToChinai。"
    )
    fun stayInCurrentApp(
        @P(name = "reason", description = "一句话理由，会显示给用户") reason: String = "",
    ): String {
        focusDecision = false
        focusReason = reason.trim()
        return "ok"
    }

    // ---------------------------------------------------------------- phone

    private val phone = Phone(ctx)

    @Tool(
        "在拨号盘里填入号码给用户按拨号键。没有权限风险，用户还会自己确认一次。" +
            "不知道号码时先用 findContact 按姓名查。"
    )
    fun dial(
        @P(name = "number", description = "电话号码，可带空格或横线") number: String,
    ): String = phone.dial(number)

    @Tool(
        "直接拨打电话（会真的拨出去，不可撤销）。**只有在用户明确要求“打给他/拨号”时才用**，" +
            "并且要先向用户复述号码确认。没有拨号权限时改用 dial。"
    )
    fun call(
        @P(name = "number", description = "电话号码") number: String,
    ): String = phone.call(number)

    @Tool("按姓名在通讯录里查电话号码。用户说“打给张三”时先用它。")
    fun findContact(
        @P(name = "name", description = "联系人姓名或其中一部分") name: String,
    ): String = phone.findNumber(name)

    // -------------------------------------------------------------- 电话控制

    private val calls get() = (ctx as? com.chinai3.android.App)?.calls

    @Tool(
        "查看当前通话：空闲 / 响铃 / 通话中，以及是**系统电话**还是**应用内通话（微信等）**，" +
            "外加自动接听、权限、扬声器状态。"
    )
    fun callState(): String = calls?.summary() ?: "ERROR: 电话模块未初始化"

    @Tool(
        "接听当前来电（系统电话或微信语音/视频通话都行）。有权限用系统接听，" +
            "应用内通话则用无障碍点它的「接听」按钮。"
    )
    fun answerCall(): String = calls?.answer() ?: "ERROR: 电话模块未初始化"

    @Tool("挂断当前通话（系统电话或微信通话）。")
    fun hangUpCall(): String = calls?.hangUp() ?: "ERROR: 电话模块未初始化"

    // ------------------------------------------------------------------ web

    @Tool("联网搜索。编码时查技术文档/API、临时性快速查证可以直接用。同一查询已有结果后不要重复搜。")
    fun webSearch(
        @P(name = "query", description = "搜索关键词") query: String,
    ): String = runBlocking(Dispatchers.IO) { WebTools.search(query) }

    @Tool("AI 生图（文生图）：根据提示词调用已配置的生图 API 生成图片，保存到本机并返回图片路径。支持 OpenAI 兼容 /v1/images/generations 接口（如 gpt-image-1 / dall-e-3 / Flux / SiliconFlow 等）；用户要求画图、生成图片、做海报/插画时使用。")
    fun generateImage(
        @P(name = "prompt", description = "图片描述提示词，越具体越好（主体、场景、风格、光线等）") prompt: String,
        @P(name = "size", description = "可选尺寸，如 1024x1024、1024x1536、512x512；留空用设置里的默认尺寸", required = false) size: String = "",
        @P(name = "model", description = "可选生图模型；留空用设置里的默认模型", required = false) model: String = "",
    ): String = runBlocking(Dispatchers.IO) {
        val prefs = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)
        val r = ImageGen.generate(ctx, prefs, prompt, size, model)
        if (!r.ok) "ERROR: ${r.message}"
        else buildString {
            append("已生成图片（模型 ${r.model}）\n")
            append("保存路径：${r.path}\n")
            append("图片：${r.path}")
            if (r.savedToGallery) append("\n同时已保存到系统相册 Pictures/Aaim")
        }
    }

    @Tool("DeepSeek 图片搜索（支持以文搜图 text_to_image 与以图搜图 image_to_image，可附带区域 region 相对坐标 JSON）。返回图片临时链接（7天有效）、来源与摘要。")
    fun imageSearch(
        @P(name = "mode", description = "text_to_image 或 image_to_image", required = false) mode: String = "text_to_image",
        @P(name = "query", description = "搜索词；以图搜图可选", required = false) query: String = "",
        @P(name = "image_path", description = "以图搜图的本地图片路径（与 image_url 二选一）", required = false) imagePath: String = "",
        @P(name = "image_url", description = "以图搜图的图片 URL（与 image_path 二选一）", required = false) imageUrl: String = "",
        @P(name = "region", description = "可选区域 JSON，如 {\"x_min\":0.1,\"y_min\":0.1,\"x_max\":0.9,\"y_max\":0.9}", required = false) region: String = "",
        @P(name = "count", description = "返回条数 1–50，默认 10", required = false) count: Int = 10,
    ): String = runBlocking(Dispatchers.IO) {
        if (WebTools.mode != "api" || WebTools.style != "deepseek") {
            return@runBlocking "ERROR: 图片搜索需要 DeepSeek 风格工具 API（设置→接口与密钥→工具 API 选择 deepseek，联网方式=api，并配置地址/Key）"
        }
        if (mode == "image_to_image" && imagePath.isNotBlank() && imageUrl.isBlank()) {
            val bytes = storage.readBytes(imagePath)
                ?: return@runBlocking "ERROR: 读不到图片：$imagePath"
            if (bytes.size > 32 * 1024 * 1024) return@runBlocking "ERROR: 查询图片不能超过 32 MiB"
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            WebTools.imageSearch(mode, query, b64, "", region, count)
        } else {
            WebTools.imageSearch(mode, query, "", imageUrl, region, count)
        }
    }

    @Tool("抓取一个网页并提取可读正文（自动去掉 HTML 标签和脚本）。编码时读技术文档/API、已知具体 URL、临时性查证可以直接用。同一 URL 已有正文后不要重复抓取。")
    fun fetchUrl(
        @P(name = "url", description = "完整网址，必须带 http:// 或 https://") url: String,
    ): String = runBlocking(Dispatchers.IO) { WebTools.fetch(url) }

    @Tool("用系统浏览器打开一个网址给用户看（不是抓取内容）。")
    fun openUrl(@P(name = "url", description = "网址，必须带 http:// 或 https://") url: String): String =
        info.openUrl(url)

    // ----------------------------------------------------------------- misc

    @Tool("等待若干毫秒，用于页面加载或动画结束后再看屏幕。")
    fun wait(@P(name = "ms", description = "毫秒，建议 800-2000") ms: Int): String {
        val clamped = ms.coerceIn(0, 15_000)
        runCatching { Thread.sleep(clamped.toLong()) }
        return "waited ${clamped}ms"
    }

    @Tool("获取设备信息：型号、Android 版本、屏幕分辨率、手势服务与录屏状态。")
    fun deviceInfo(): String = info.deviceSummary() + storage.workspaceSummary()
}
