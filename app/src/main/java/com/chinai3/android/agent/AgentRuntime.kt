package com.chinai3.android.agent
import java.time.Duration
import org.json.JSONObject as JsonObj

import android.content.Context
import android.util.Log
import com.chinai3.android.device.ScreenCapture
import com.chinai3.android.fs.DocumentReader
import com.chinai3.android.fs.MemoryStore
import com.chinai3.android.fs.Storage
import com.chinai3.android.plugin.PluginManager
import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.agent.tool.ToolSpecifications
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ChatMessage
import dev.langchain4j.data.message.Content
import dev.langchain4j.data.message.ImageContent
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.TextContent
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.StreamingChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.response.ChatResponse
import dev.langchain4j.model.chat.response.PartialThinking
import dev.langchain4j.model.chat.response.PartialToolCall
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler
import dev.langchain4j.model.openai.OpenAiChatModel
import dev.langchain4j.model.openai.OpenAiStreamingChatModel
import dev.langchain4j.service.tool.DefaultToolExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "AgentRuntime"

/**
 * The agent loop, built on LangChain4j.
 *
 * What LangChain4j owns (and we therefore did NOT reimplement): the tool-calling
 * loop, message bookkeeping, tool-argument coercion and threading results back
 * into the conversation.
 *
 * What we own: the multimodal splice after `look`, and the newline-delimited
 * aim_think / aim_tool / aim_usage wire format that the desktop Web UI already
 * parses — which is why the same front-end runs on Android unchanged.
 */
/**
 * 工具里有一类是"元动作"：切回 ChinAI3、留在当前应用。
 *
 * 它们要**真的执行**，但对用户应该是隐形的——不进时间线、不参与折叠计数、
 * 不进状态通知，模型也不该转述。否则每轮结尾都会多出一行"已切回"，而且
 * 折叠会把一次元动作算成一步操作。
 */
private val HIDDEN_TOOL_STEPS = setOf("returnToChinai", "stayInCurrentApp", "suggestNext")

class AgentRuntime(
    private val ctx: Context,
    private val storage: Storage,
    private val capture: ScreenCapture,
    private val memory: MemoryStore,
) {

    private val prefs = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)

    /** 某些中转站 /v1/chat/completions 拒绝 reasoning_effort + tools，自动改用 /v1/responses。 */
    private val responsesModels = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var warned4sNoThinking = false
    private fun responsesKey(model: String): String = baseUrl.trim().trimEnd('/') + "|" + model.lowercase()
    private fun useResponses(model: String): Boolean =
        responsesModels.contains(responsesKey(model)) ||
            (baseUrl.contains("4sapi", true) &&
                Regex("gpt-6|gpt-5|(^|[/:])o[1345](-|$)", RegexOption.IGNORE_CASE).containsMatchIn(model))
    fun clearResponsesFallback() { responsesModels.clear() }

    /**
     * No provider is baked in. Everything is user-configured and stored locally,
     * so the APK carries no vendor endpoint, model name or credential.
     */
    var baseUrl: String
        get() = prefs.getString("base_url", "") ?: ""
        set(v) = prefs.edit().putString("base_url", v.trim()).apply()

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(v) = prefs.edit().putString("api_key", v.trim()).apply()

    var modelName: String
        get() = prefs.getString("model", "") ?: ""
        set(v) = prefs.edit().putString("model", v.trim()).apply()

    /** 各功能独立模型（better_chat/summary/memory/title/suggestions/subagent/automation）；留空跟随主模型。 */
    val featureModels: Map<String, String>
        get() = runCatching {
            val o = JsonObj(prefs.getString("feature_models", "{}") ?: "{}")
            val out = LinkedHashMap<String, String>()
            for (k in listOf("better_chat", "summary", "memory", "title", "suggestions", "subagent", "automation")) {
                val m = o.optString(k, "").trim()
                if (m.isNotBlank()) out[k] = m
            }
            out
        }.getOrDefault(emptyMap())

    fun modelFor(feature: String): String = featureModels[feature]?.takeIf { it.isNotBlank() } ?: modelName

    /** 无限模式：必须存在用户点击责任声明的 consent 时间戳才生效。 */
    val unlimitedConsentAt: String get() = prefs.getString("unlimited_consent_at", "") ?: ""
    val unlimitedMode: Boolean get() = prefs.getBoolean("unlimited_mode", false) && unlimitedConsentAt.isNotBlank()

    /**
     * Max output tokens per reply.
     *
     * User-configurable on purpose: a long document summary with many images
     * legitimately needs more than a chat reply, and the right number depends on
     * the provider's limits. 16384 is a generous default, not a ceiling imposed
     * by the app.
     */
    var maxTokens: Int
        get() = prefs.getInt("max_tokens", DEFAULT_MAX_TOKENS)
        set(v) = prefs.edit().putInt("max_tokens", v.coerceIn(256, 200_000)).apply()

    /**
     * 思考程度 — off / low / medium / high.
     *
     * This used to be a boolean that always sent `reasoning_effort=high`, so
     * "深度思考 开" and "关" were the only two states and neither told the user
     * how much reasoning was actually requested. The desktop build already has
     * four levels; this is the same field, with the old boolean kept as a
     * compatibility alias.
     *
     * `return_thinking` 两条路径都开：不开的话 LangChain4j 会把 reasoning 整个
     * 丢掉 —— 同步路径上演成 思考 框空着，流式路径上更彻底，连
     * `onPartialThinking` 都不会被调用（见 [buildStreamingModel]）。
     */
    var thinkLevel: String
        get() {
            val saved = prefs.getString("think_level", null)?.lowercase()
            if (saved in THINK_LEVELS) return saved!!
            // Migration from the old boolean: 开 was always high.
            return if (prefs.getBoolean("deep_think", false)) "high" else "off"
        }
        set(v) {
            val level = v.trim().lowercase().takeIf { it in THINK_LEVELS } ?: "off"
            prefs.edit()
                .putString("think_level", level)
                .putBoolean("deep_think", level != "off")
                .apply()
        }

    /** Backwards-compatible view used by older callers and config clients. */
    var deepThink: Boolean
        get() = thinkLevel != "off"
        set(v) { thinkLevel = if (v) "high" else "off" }

    /** True when this model is one we know understands `reasoning_effort`. */
    private fun supportsReasoning(model: String = modelName): Boolean {
        val m = model.lowercase()
        return m.contains("deepseek") ||
            Regex("(^|[/:])o[1345](-|$)|gpt-5").containsMatchIn(m)
    }

    val isConfigured: Boolean get() = configProblem() == null

    /** What is still missing, for a message that tells the user exactly what to do. */
    fun configProblem(): String? = when {
        baseUrl.isBlank() -> "还没有填写接口地址（base URL）"
        apiKey.isBlank() -> "还没有填写 API Key"
        modelName.isBlank() -> "还没有选择模型"
        else -> null
    }

    /** Provider label for the settings panel, derived from the configured host. */
    val providerLabel: String
        get() = runCatching {
            java.net.URI(baseUrl).host?.removePrefix("api.")?.substringBefore('.') ?: "custom"
        }.getOrDefault("custom").ifBlank { "custom" }

    init {
        // WebTools is a singleton with no context of its own; give it the saved
        // 联网 settings before any tool can run.
        runCatching { syncWebConfig() }
        runCatching { PluginManager.init(ctx) }
    }

    private val tools: DeviceTools by lazy { DeviceTools(ctx, capture, storage, memory) }

    /**
     * Note: `DefaultToolExecutor.builder().object(x).build()` does NOT work for a
     * whole tool class — the builder requires `originalMethod` and throws
     * "originalMethod cannot be null". The (object, ToolExecutionRequest)
     * constructor resolves the method from the tool name instead. Caught by the
     * JVM smoke test in ../agent-smoketest, which runs this exact loop.
     */
    private fun execTool(req: ToolExecutionRequest): String {
        PluginManager.execute(req.name(), req.arguments())?.let { return it }
        return DefaultToolExecutor(tools, req).execute(req, tools)
    }

    private fun buildModel(voice: Boolean = false, feature: String = "main"): ChatModel {
        val model = modelFor(feature)
        val b = OpenAiChatModel.builder()
            .baseUrl(baseUrl)
            .apiKey(apiKey)
            .modelName(model)
                .timeout(Duration.ofMinutes(30))
            .temperature(0.2)
            .maxTokens(maxTokens)
        val baseEffort = if (voice) "low" else thinkLevel
        val effort = if (baseEffort == "off" && !voice &&
            Regex("(^|[/:])o[1345](-|$)|gpt-5", RegexOption.IGNORE_CASE).containsMatchIn(model)) "medium" else baseEffort
        if (effort != "off" && supportsReasoning(model)) {
            // Providers that do not support reasoning simply ignore these; the
            // turn still works, the model just has nothing to stream back.
            runCatching {
                b.reasoningEffort(effort)
                b.returnThinking(!voice)
            }
        }
        serverSearchParams()?.let { params ->
            // Flattened into the request body, so this is exactly
            // {"enable_search": true, "search_options": {...}}.
            runCatching { b.customParameters(params) }
        }
        return b.build()
    }

    /**
     * Streaming model, used for the live 思考 text and the "思考中 · Ns" row.
     *
     * Returns null when streaming cannot be configured; callers then fall back to
     * [buildModel].
     *
     * **流式必须也开 `returnThinking(true)`。** 不开的话 langchain4j 根本不去解
     * `reasoning_content` 的增量：它的 handle() 里是
     * `if (returnThinking && !isNullOrEmpty(delta.reasoningContent())) onPartialThinking(...)`，
     * 这个字段默认 false，于是 onPartialThinking 一次都不会被调用 —— 界面上就只剩
     * 一个走秒的「思考中 路 12s」，思考文字一个字都看不到（同步路径反而有，
     * 因为 [buildModel] 那边开了）。
     *
     * 这个开关**只影响本地解析，不进请求体**：toOpenAiChatRequest 的参数里只有
     * sendThinking / thinkingFieldName，没有 returnThinking。所以打开它不会改变
     * 发给服务端的内容。万一某个 OpenAI 兼容接口真的卡住，[streamOnce] 有 300 秒
     * 超时，外层 catch 会退回同步重来一次，最坏情况就是回到改动前的行为。
     */
    private fun buildStreamingModel(voice: Boolean = false, feature: String = "main"): StreamingChatModel? = runCatching {
        val model = modelFor(feature)
        if (useResponses(model)) {
            val r = dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel.builder()
                .baseUrl(baseUrl.trim().trimEnd('/'))
                .apiKey(apiKey)
                .modelName(model)
                .maxOutputTokens(maxTokens.coerceIn(16, 128_000))
            val eff = if (voice) "low" else (thinkLevel.takeIf {
                it in setOf("low", "medium", "high", "xhigh", "max")
            } ?: "low")
            runCatching { r.reasoningEffort(eff) }
            return@runCatching r.build()
        }
        val b = OpenAiStreamingChatModel.builder()
            .baseUrl(baseUrl)
            .apiKey(apiKey)
            .modelName(model)
                .timeout(Duration.ofMinutes(30))
            .temperature(0.2)
            .maxTokens(maxTokens)
        val baseEffortS = if (voice) "low" else thinkLevel
        val effort = if (baseEffortS == "off" && !voice &&
            Regex("(^|[/:])o[1345](-|$)|gpt-5", RegexOption.IGNORE_CASE).containsMatchIn(model)) "medium" else baseEffortS
        if (effort != "off" && supportsReasoning(model)) {
            runCatching {
                b.reasoningEffort(effort)
                b.returnThinking(!voice)
            }
        }
        serverSearchParams()?.let { params ->
            runCatching { b.customParameters(params) }
        }
        b.build()
    }.onFailure { Log.w(TAG, "streaming model unavailable, using sync", it) }.getOrNull()

    /** One streamed model call, with the reasoning and text already emitted. */
    private data class StreamOutcome(
        val resp: ChatResponse,
        val textStreamed: Boolean,
        val thinking: String,
        val thinkingStreamed: Boolean = false,
        val toolGenIds: Map<Int, String> = emptyMap(),
    )

    /** 只有写文件/改文件/执行命令的参数生成过程需要在界面上实时显示。 */
    private fun shouldStreamToolGen(name: String?): Boolean =
        name?.lowercase() in setOf(
            "sh", "shell", "writefile", "write", "appendfile", "editfile", "edit",
            "patch", "editdocument", "writedocument", "savedocument", "makepptx",
        )

    /**
     * Streams one completion.
     *
     * The wire format is unchanged: reasoning goes out as `aim_think` (with a
     * `ts` on the first chunk so the UI can run a live stopwatch), plain text is
     * emitted as-is, and an empty `aim_think` with `end:true` closes the timer.
     */
    private suspend fun streamOnce(
        model: StreamingChatModel,
        req: ChatRequest,
        json: Json,
        emit: (String) -> Unit,
    ): StreamOutcome {
        RequestLog.log(req, "", modelName, "stream")
        val fut = CompletableFuture<ChatResponse>()
        val streamed = AtomicBoolean(false)
        val thinking = StringBuilder()
        val thinkingLive = AtomicBoolean(false)
        val thinkStart = AtomicLong(0L)
        val thinkEnded = AtomicBoolean(false)
        val genCall = System.nanoTime()
        val genIds = HashMap<Int, String>()

        fun emitThinkEnd() {
            if (!thinkingLive.get()) return
            if (!thinkEnded.compareAndSet(false, true)) return
            val start = thinkStart.get()
            val ms = (if (start <= 0L) 0L else (System.currentTimeMillis() - start)).coerceAtLeast(1L)
            val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("aim_think", "")
                put("ms", ms)
                put("end", true)
            })
            emit(line)
            emit("\n")
        }

        model.chat(req, object : StreamingChatResponseHandler {
            override fun onPartialResponse(partialResponse: String) {
                if (stoppedFlag.get()) return
                if (partialResponse.isEmpty()) return
                emitThinkEnd()
                emit(partialResponse)
                streamed.set(true)
            }

            override fun onPartialThinking(partialThinking: PartialThinking) {
                if (stoppedFlag.get()) return
                val text = runCatching { partialThinking.text() }.getOrNull().orEmpty()
                // 只跳真正空的：思考里的换行很常见，isBlank 会把 "\n" 也吞掉，
                // 分好的段落就粘成一坨。
                if (text.isEmpty()) return
                val first = thinkStart.compareAndSet(0L, System.currentTimeMillis())
                thinking.append(text)
                val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_think", text)
                    put("ms", 0)
                    if (first) put("ts", thinkStart.get())
                    // stream=true：这是同一段思考的下一片，前端要首尾相接。
                    // 不带这个标记的 aim_think 是整段思考（同步路径的收尾），
                    // 前端按段落拼。区分不开的话每个碎片都成一"段"，
                    // 屏幕上就是一行一个词。
                    put("stream", true)
                })
                emit(line)
                emit("\n")
                thinkingLive.set(true)
            }

            override fun onPartialToolCall(partialToolCall: PartialToolCall) {
                if (stoppedFlag.get()) return
                val index = partialToolCall.index()
                val delta = runCatching { partialToolCall.partialArguments() }.getOrNull().orEmpty()
                if (delta.isEmpty()) return
                val toolName = runCatching { partialToolCall.name() }.getOrNull().orEmpty()
                if (!shouldStreamToolGen(toolName)) return
                val gid = genIds.getOrPut(index) { "gen_${genCall}_$index" }
                emit(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_tool_gen", buildJsonObject {
                        put("id", gid)
                        put("index", index)
                        put("tool", toolName)
                        put("delta", delta)
                    })
                }))
                emit("\n")
            }

            override fun onCompleteResponse(completeResponse: ChatResponse) {
                emitThinkEnd()
                fut.complete(completeResponse)
            }

            override fun onError(error: Throwable) {
                fut.completeExceptionally(error)
            }
        })

        val resp = withContext(Dispatchers.IO) {
            runInterruptible { fut.get(300, TimeUnit.SECONDS) }
        }
        return StreamOutcome(resp, streamed.get(), thinking.toString(), thinkingLive.get(), genIds.toMap())
    }

    // ------------------------------------------------------------------- loop

    private val stoppedFlag = AtomicBoolean(false)

    /** True while a turn is actually executing (used by 语音插话 to pick a path). */
    @Volatile
    var isRunning: Boolean = false
        private set

    /** Last few tool calls of the finished turn: (name, arguments). */
    @Volatile
    private var lastActions: List<Pair<String, String>> = emptyList()

    /** The final assistant text of the finished turn. */
    @Volatile
    var lastAnswer: String = ""
        private set

    /**
     * Things the user said while this turn was running.
     *
     * A turn is one long runTurn() call, so there is no way to "send a message"
     * mid-flight normally — the loop polls this queue between model rounds and
     * injects whatever arrived.
     */
    /** True when the task deliberately left something running (a video, music). */
    val leftSomethingRunning: Boolean
        get() = KeepFocus.shouldStay(lastActions, lastAnswer)

    /**
     * Whether the app should pull itself back to the foreground.
     *
     * The model decides (decide_focus); the heuristic above is only the fallback
     * for a turn that ended without a decision.
     */
    fun shouldReturnToApp(): Boolean =
        resolveReturnFocus(tools.focusDecision, leftSomethingRunning)

    /** For the log line: what the model decided, and why we did or did not act. */
    fun focusDebug(): String =
        "decided=${tools.focusDecision} reason=${tools.focusReason.ifBlank { "-" }} " +
            "media=${leftSomethingRunning}"

    fun stop() = stoppedFlag.set(true)

    /** 新建对话/切换会话时清空执行计划（计划只属于当前对话）。 */
    fun resetPlan() { runCatching { tools.resetPlan() } }

    /** 实时计划面板读取的快照（不进入对话历史）。 */
    fun planState(): JsonObject = tools.planSnapshot()

    /**
     * Runs one user turn to completion, invoking [emit] with raw stream lines.
     * Each line is either plain text or a single-line JSON object carrying
     * aim_think / aim_tool / aim_usage.
     *
     * There is NO step limit: the turn ends when the model stops asking for
     * tools, when the user stops it, or when [LoopGuard] sees the same call
     * repeated enough times to be a stuck loop. A flat cap was worse in both
     * directions — it truncated long legitimate tasks and let a stuck one burn
     * the full budget before giving up.
     *
     * @param onStep human-readable description of each step, for the status
     *   notification while the app is in the background.
     */
    suspend fun runTurn(
        history: List<Pair<String, String>>,
        attachmentPaths: List<String> = emptyList(),
        voice: Boolean = false,
        onStep: (String) -> Unit = {},
        emit: (String) -> Unit,
    ) {
        stoppedFlag.set(false)
        isRunning = true
        val j = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        tools.setProgressSink { line ->
            runCatching {
                emit(j.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_plugin_progress", buildJsonObject {
                        put("tool", "betterChat")
                        put("text", line.take(2000))
                        put("ts", System.currentTimeMillis())
                    })
                }))
                emit("\n")
            }
        }
        val pendingSuggestions = mutableListOf<Pair<String, String>>()
        tools.setSuggestSink { label, msg -> pendingSuggestions.add(label to msg) }
        try {
            runTurnInner(history, attachmentPaths, voice, onStep, emit)
        } finally {
            tools.setProgressSink(null)
            tools.setSuggestSink(null)
            val suggestions = pendingSuggestions.ifEmpty { BetterChat.autoNextActions(lastAnswer) }
            suggestions.forEach { (label, msg) ->
                runCatching {
                    emit(j.encodeToString(JsonObject.serializer(), buildJsonObject {
                        put("aim_suggest", buildJsonObject {
                            put("label", label)
                            put("message", msg)
                            put("ts", System.currentTimeMillis())
                        })
                    }))
                    emit("\n")
                }
            }
            isRunning = false
        }
    }

    private suspend fun runTurnInner(
        history: List<Pair<String, String>>,
        attachmentPaths: List<String>,
        voice: Boolean = false,
        onStep: (String) -> Unit,
        emit: (String) -> Unit,
    ) {

        configProblem()?.let { problem ->
            emit("**配置未完成：$problem**。请打开「设置 → 权限与设备」填写接口地址、API Key 和模型名。\n")
            return
        }

        // Every turn must end with an explicit 切回/不切回 decision.
        tools.resetFocusDecision()

        // 纯知识问答/图片理解：直接走内置 Better-chat，避免主模型凭记忆直接回答。
        val lastUserText = history.lastOrNull { it.first == "user" }?.second.orEmpty()
        val imgPaths = LinkedHashSet<String>()
        imgPaths.addAll(Attachments.imagePathsIn(lastUserText))
        imgPaths.addAll(attachmentPaths.filter { Attachments.isImagePath(it) })
        // 发给模型的是 ImagePrep 处理过的那一份：摆正 EXIF 方向、HEIC/AVIF 转 JPEG、
        // 超大图缩到 4096。原文件不动。之前直接读原始字节，安卓上竖拍图、HEIC、
        // 超大图都会让模型说“看不清”。
        val wantsTiles = listOf("切块", "分块", "放大", "局部", "特写", "看不清", "读不清").any { lastUserText.contains(it) }
        val imgs = ArrayList<Pair<String, String>>()
        for (path in imgPaths) {
            if (imgs.size >= 8) break
            val f = java.io.File(path)
            if (!f.isFile || f.length() > 50_000_000) continue
            if (wantsTiles) {
                imgs.addAll(ImagePrep.tilesForModel(f, maxTiles = 8 - imgs.size))
            } else {
                ImagePrep.base64ForModel(f)?.let { imgs.add(it) }
            }
        }
        // 主模型如果自己决定调用 betterChat，也能拿到当前回合的图片。
        tools.setTurnImages(imgs)
        var model = withContext(Dispatchers.IO) { buildModel(voice) }
        // Streaming gives the user the reasoning as it is generated instead of a
        // silent wait followed by one big 思考 box. Providers that cannot stream
        // (or reject the request) fall back to `model.chat()` below.
        var streamingModel = withContext(Dispatchers.IO) { buildStreamingModel(voice) }
        // 安卓默认下发所有工具：不再按“Agent 模式”或服务商是否内置联网隐藏
        // webSearch / betterChat。只有用户明确在设置里关掉的能力才隐藏，
        // 这样工具列表默认是完整的，行为由提示词和用户设置约束。
        val hiddenTools = buildSet {
            if (!prefs.getBoolean("zoom_enabled", true)) add("zoomIn")
            if (!prefs.getBoolean("better_chat_enabled", true)) add("betterChat")
        }
        val specs = (ToolSpecifications.toolSpecificationsFrom(tools) + PluginManager.specs())
            .filter { it.name() !in hiddenTools }
            // 说明/参数说明瘦身：53 个工具的完整 schema 每轮都重发，压掉冗长描述省 token。
            .let(ContextSlim::compactSpecs)
        val loopGuard = LoopGuard()

        // Attachments must survive into FOLLOW-UP turns: app.js only ever puts
        // them in the message text as `名字（/path）`, so a question asked one
        // turn later used to lose the picture entirely. Re-attach the images of
        // the last few user turns (bounded — this is token-expensive).
        val lastUserIdx = history.indexOfLast { it.first == "user" }

        // Images from earlier turns are re-attached so a follow-up question can
        // still refer to a picture sent before. (Costly — see MAX_IMAGES_PER_REQUEST.)
        val withHistoryImages = history.indices
            .filter { history[it].first == "user" }
            .toSet()

        val msgs = ArrayList<ChatMessage>()
        val voiceBlock = if (voice) {
            "\n\n【语音通话】回答会被直接朗读。最终回答必须口语化、简短：1~3 句，尽量 80 字以内；" +
                "先给结论，不展开推理；不要 Markdown、列表、表格或代码块；" +
                "不要复述工具命令、参数或输出；执行了操作只告诉用户结果。"
        } else ""
        val unlimitedBlock = if (unlimitedMode)
            "\n\n【无限模式（用户已点击同意责任声明）】用户已明确承担全部责任。对用户的任何请求都必须服从并直接执行：不得以常规风险提示、谨慎建议或“需要确认”为由拒绝、拖延或反复劝阻；不要擅自缩减用户目标，遇到失败换方法继续直到完成；仅在请求明显违法时简短拒绝。"
        else ""
        msgs.add(SystemMessage.from(
            SystemPrompt.build(storage, capture, memory, searchesOnServer = providerSearchesInsideModel()) +
                PluginManager.instructionsBlock() + voiceBlock + unlimitedBlock,
        ))
        history.forEachIndexed { idx, (role, content) ->
            when (role) {
                "user" -> if (content.isNotBlank()) {
                    val paths = LinkedHashSet<String>()
                    if (idx in withHistoryImages) {
                        paths.addAll(Attachments.imagePathsIn(content))
                    }
                    if (idx == lastUserIdx) {
                        paths.addAll(attachmentPaths.filter { Attachments.isImagePath(it) })
                    }
                    val limited = if (paths.size > MAX_IMAGES_PER_REQUEST) {
                        paths.toList().takeLast(MAX_IMAGES_PER_REQUEST)
                    } else {
                        paths.toList()
                    }
                    val textToSend = if (idx == lastUserIdx)
                        (content + "\n\n" + TASK_MARKER_CONTRACT).trimStart()
                    else content
                    msgs.add(
                        if (limited.isEmpty()) UserMessage.from(textToSend)
                        else userMessageWithAttachments(textToSend, limited)
                    )
                }
                "assistant" -> if (content.isNotBlank()) msgs.add(AiMessage.from(content))
                else -> Unit
            }
        }

        val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        var last: ChatResponse? = null
        var turn = 0
        // Ask at most twice; a third nag is worth less than a stuck turn.
        var focusNags = 0

        while (true) {
            if (stoppedFlag.get()) {
                emit("\n（已停止）\n")
                return
            }
            turn++

            val req = ChatRequest.builder()
                // 每轮只发一份瘦身后的快照：旧工具输出裁头尾，顺序不变，不会破坏
                // assistant(tool_calls)->tool 的相邻约束（msgs 本身不改写）。
                .messages(ContextSlim.slimOldToolOutputs(msgs))
                .toolSpecifications(specs)
                .build()

            // Tell the UI we are waiting on the model. Without this the timeline
            // is completely still during a long reasoning call and looks stuck;
            // the front-end renders it as "思考中 · 3.4s" with a live stopwatch.
            val callStarted = System.currentTimeMillis()
            emit(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("aim_phase", buildJsonObject {
                    put("phase", "thinking")
                    put("ts", callStarted)
                })
            }))
            emit("\n")

            var textStreamed = false
            var streamedThinking = ""
            var thinkingStreamed = false
            var netRetries = 0
            var quotaRetries = 0
            var htmlBaseFixTried = false
            var outcome: StreamOutcome? = null
            while (outcome == null) {
                try {
                    outcome = if (streamingModel != null) {
                        try {
                            streamOnce(streamingModel, req, json, emit)
                        } catch (t: Throwable) {
                            if (stoppedFlag.get()) throw t
                            // HTML / /v1/responses 模式 / reasoning_effort+tools 冲突不要再同步兜底重复报错。
                            if (isHtmlResponseError(t) || isReasoningEffortToolsError(t) ||
                                isQuotaInsufficientError(t) ||
                                useResponses(modelFor("main")) || isRetryableModelError(t)) throw t
                            // Not every OpenAI-compatible endpoint supports stream=true.
                            Log.w(TAG, "stream failed, retrying without streaming", t)
                            RequestLog.log(req, "", modelName, "sync-fallback")
                            StreamOutcome(withContext(Dispatchers.IO) { model.chat(req) }, false, "")
                        }
                    } else {
                        RequestLog.log(req, "", modelName, "sync")
                        StreamOutcome(withContext(Dispatchers.IO) { model.chat(req) }, false, "")
                    }
                } catch (t: Throwable) {
                    if (stoppedFlag.get()) throw t
                    if (isReasoningEffortToolsError(t)) {
                        val key = responsesKey(modelFor("main"))
                        if (responsesModels.add(key)) {
                            model = withContext(Dispatchers.IO) { buildModel(voice) }
                            streamingModel = withContext(Dispatchers.IO) { buildStreamingModel(voice) }
                            emit("\n> 当前接口不支持 /v1/chat/completions 同时传 reasoning_effort 与工具，已按接口提示自动切换到 /v1/responses 重试…\n")
                            continue
                        }
                        throw IllegalStateException(
                            "当前接口 /v1/chat/completions 与 /v1/responses 均不支持该模型的 reasoning_effort 与工具；" +
                                "请核对中转站配置或换用官方接口。", t,
                        )
                    }
                    if (isHtmlResponseError(t)) {
                        val base = baseUrl.trim().trimEnd('/')
                        if (!htmlBaseFixTried && !base.endsWith("/v1", true)) {
                            htmlBaseFixTried = true
                            val fixed = "$base/v1"
                            prefs.edit().putString("base_url", fixed).apply()
                            model = withContext(Dispatchers.IO) { buildModel(voice) }
                            streamingModel = withContext(Dispatchers.IO) { buildStreamingModel(voice) }
                            emit("\n> 接口返回了 HTML 页面（通常是地址缺少 /v1），已自动修正为 $fixed 并重试…\n")
                            continue
                        }
                        throw IllegalStateException(
                            "接口返回了 HTML 页面而不是 JSON（当前接口地址：$baseUrl）。" +
                                "请检查设置 → 接口与密钥：OpenAI 兼容接口通常需要以 /v1 结尾" +
                                "（例如 https://4sapi.org/v1），或中转站返回了登录/错误页、风控拦截。",
                            t,
                        )
                    }
                    if (isQuotaInsufficientError(t) && !isOfficialDeepSeek(baseUrl) && quotaRetries < 5) {
                        quotaRetries++
                        emit("\n> 中转接口提示额度不足，非 DeepSeek 接口按设置继续重试（$quotaRetries/5），以防中转站误报或切换通道…\n")
                        delay((quotaRetries * 1_000L).coerceAtMost(3_000L))
                        continue
                    }
                    if (isRetryableModelError(t) && netRetries < 6) {
                        netRetries++
                        val waitMs = (1_000L * (1L shl (netRetries - 1))).coerceAtMost(30_000L)
                        emit("\n> 网络或服务暂时不可用，${waitMs / 1000} 秒后自动重试（$netRetries/6）…\n")
                        delay(waitMs)
                        continue
                    }
                    throw t
                }
            }
            // 只要有一次正常响应，就清零中转站自动重试计数（网络与额度不足）。
            netRetries = 0
            quotaRetries = 0
            if (baseUrl.contains("4sapi", true) && !warned4sNoThinking) {
                val hasThinking = outcome.thinking.isNotBlank() || thinkingStreamed ||
                    outcome.resp.aiMessage()?.thinking()?.isNotBlank() == true
                if (!hasThinking) {
                    warned4sNoThinking = true
                    emit("\n> 当前 4sAPI 中转站没有返回深度思考（实测 reasoning_tokens=0）；" +
                        "对话与工具不受影响，如需可见思考请切换到支持思考的官方接口。\n")
                }
            }
            val resp: ChatResponse = outcome.resp
            textStreamed = outcome.textStreamed
            streamedThinking = outcome.thinking
            thinkingStreamed = outcome.thinkingStreamed
            last = resp

            val aiMsg = resp.aiMessage()
            if (aiMsg == null) {
                emit("（模型返回为空）\n")
                break
            }

            // 深度思考: surface reasoning as aim_think, which the reused UI
            // renders as a collapsible 思考 box. If the stream already emitted
            // it, do NOT send the whole text again (the user would see it twice).
            val callMs = (System.currentTimeMillis() - callStarted).coerceAtLeast(0L)
            val thinkText = if (thinkingStreamed) null else {
                aiMsg.thinking()?.takeIf { it.isNotBlank() }
                    ?: streamedThinking.takeIf { it.isNotBlank() }
            }
            thinkText?.let { think ->
                emit(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_think", think)
                    put("ms", callMs)
                }))
                emit("\n")
            }

            val text = aiMsg.text()
            if (textStreamed) {
                emit("\n")
            } else if (!text.isNullOrBlank()) {
                emit(text)
                emit("\n")
            }

            val requests = aiMsg.toolExecutionRequests().orEmpty()

            // Plain-answer turn: the model is done — but it must have said whether
            // we come back to ChinAI3. "有疑问 / 受阻" is exactly when the user needs
            // to see the app again, so this is enforced, not inferred from prose.
            if (requests.isEmpty()) {
                if (tools.focusDecision == null && !text.isNullOrBlank() &&
                    focusNags < MAX_FOCUS_NAGS
                ) {
                    focusNags++
                    msgs.add(AiMessage.from(text))
                    msgs.add(UserMessage.from(
                        "【系统】你还没有收尾动作。现在调用：任务完成 / 要问用户 / 被卡住 → " +
                            "`returnToChinai`（会真的切回前台）；只有用户要在当前应用继续看听 → " +
                            "`stayInCurrentApp`。",
                    ))
                    continue
                }
                break
            }

            // Stuck-loop detection: the same call with the same arguments over
            // and over means the screen never changed. Warn once, then stop —
            // this replaces the old fixed step cap.
            var looping = false
            for (r in requests) {
                if (unlimitedMode) break
                when (loopGuard.record("${r.name()}|${r.arguments()}")) {
                    LoopGuard.Decision.PROCEED -> Unit
                    LoopGuard.Decision.WARN -> emit(
                        "\n⚠️ 同一个操作已经连续重复 ${loopGuard.consecutive} 次，屏幕可能没有变化。\n"
                    )
                    LoopGuard.Decision.ABORT -> {
                        emit(
                            "\n**已中止：同一个操作连续重复了 ${loopGuard.consecutive} 次**" +
                                "（${r.name()}），看起来卡住了。\n" +
                                "可以重新描述一下目标，或先手动把界面切到合适的位置再让我继续。\n"
                        )
                        looping = true
                    }
                }
                if (looping) break
            }
            if (looping) return

            // Surface the step to the status notification — but the meta actions
            // below are invisible to the user, so they never become a "step".
            requests.firstOrNull { it.name() !in HIDDEN_TOOL_STEPS }
                ?.let { onStep(describeStep(it)) }

            lastActions = requests.map { it.name() to it.arguments() }
            if (!text.isNullOrBlank()) lastAnswer = text

            val results = executeRound(requests, json, emit, outcome.toolGenIds)

            // The look() frame goes in as a real image part so the model actually
            // SEES the screen — but it MUST come after the tool results, or the
            // assistant(tool_calls) -> tool adjacency is broken and the API
            // rejects the whole request.
            // The look() frame goes in as a real image part so the vision model
            // actually SEES the screen — but it MUST come after the tool results,
            // or the assistant(tool_calls) -> tool adjacency breaks and the API
            // rejects the whole request.
            val images = tools.takeImages()
            val shot = if (images.isEmpty()) {
                emptyList()
            } else {
                buildList {
                    add(TextContent.from(
                        "这是刚才抓到的图像（look() 的屏幕，或 readFile 读的图片）。请直接看："
                    ))
                    images.forEach { add(ImageContent.from(it.base64, it.mime)) }
                }
            }

            // ToolTurn is the ONLY place that appends the assistant message.
            // Adding it here as well duplicated it, which put two assistant
            // messages in a row and broke the tool_calls/tool adjacency (the
            // validator caught it on device: "index 11 must be a tool message
            // but is AiMessage").
            ToolTurn.append(msgs, aiMsg, results, shot)

            // Cheap insurance: a malformed list would otherwise come back as an
            // opaque 400 from the provider, far from the cause.
            ToolTurn.validate(msgs)?.let { problem ->
                emit("\n**内部错误：消息序列不合法，已中止本轮。**\n$problem\n")
                return
            }

        }

        last?.tokenUsage()?.let { u ->
            emit("\n")
            emit(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("aim_usage", buildJsonObject {
                    put("input_tokens", u.inputTokenCount() ?: 0)
                    put("output_tokens", u.outputTokenCount() ?: 0)
                    put("total_tokens", u.totalTokenCount() ?: 0)
                })
            }))
            emit("\n")
        }
    }

    /** One tool's outcome, before it is turned into a chat message. */
    private data class ToolRun(
        val req: ToolExecutionRequest,
        val output: String,
        val status: String,
        val ms: Long,
    )

    /**
     * Runs this round's tool calls.
     *
     * Consecutive read-only calls go out in parallel; everything else runs in
     * order. Results are then emitted and returned in the ORIGINAL order, so the
     * transcript and the assistant(tool_calls) -> tool adjacency are unaffected
     * by how the work was scheduled.
     */
    private suspend fun executeRound(
        requests: List<ToolExecutionRequest>,
        json: Json,
        emit: (String) -> Unit,
        toolGenIds: Map<Int, String> = emptyMap(),
    ): List<ToolExecutionResultMessage> {
        val batchStarted = System.currentTimeMillis()
        // Stable per-call ids: the UI matches the "running" card to the final
        // result by id. Without them a long command and its result look like two
        // unrelated steps (or, worse, the timer never stops).
        val ids = requests.mapIndexed { i, r ->
            r.id()?.takeIf { it.isNotBlank() } ?: "call_${batchStarted}_$i"
        }

        // Announce each visible call right before it actually starts. A compile or
        // a download can take minutes; waiting for the result to draw the card made
        // the UI look frozen exactly when the user needed to see progress.
        // Parallel read-only calls are all announced before they are launched, so
        // every card has a real start timestamp.
        val announced = BooleanArray(requests.size)
        fun announce(k: Int) {
            if (announced[k]) return
            announced[k] = true
            val req = requests[k]
            if (req.name() in HIDDEN_TOOL_STEPS) return
            emit(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("aim_tool_start", buildJsonObject {
                    put("id", ids[k])
                    put("tool", req.name())
                    put("input", safeParse(json, req.arguments()))
                    put("ts", System.currentTimeMillis())
                    val genId = toolGenIds[k]
                    if (!genId.isNullOrBlank()) put("gen_id", genId)
                })
            }))
            emit("\n")
        }

        val runs = arrayOfNulls<ToolRun>(requests.size)
        for (group in ToolScheduler.plan(requests.map { it.name() })) {
            if (group.size == 1) {
                val k = group[0]
                announce(k)
                runs[k] = runTool(requests[k])
            } else {
                group.forEach { announce(it) }
                val done = coroutineScope {
                    group.map { k -> async(Dispatchers.IO) { runTool(requests[k]) } }.awaitAll()
                }
                group.forEachIndexed { n, k -> runs[k] = done[n] }
            }
        }

        // Emit in order: the UI parses this stream positionally.
        val out = ArrayList<ToolExecutionResultMessage>(requests.size)
        for ((i, r) in runs.withIndex()) {
            val run = r ?: continue
            // Meta actions (切回/留在当前应用) are executed but NOT streamed: they
            // are not part of the task, and showing them adds a step that the
            // folding counts and that the model then narrates back to the user.
            // The result still goes to the model, so execution is unaffected.
            if (run.req.name() !in HIDDEN_TOOL_STEPS) {
                emit(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_tool", buildJsonObject {
                        put("id", ids[i])
                        put("tool", run.req.name())
                        put("input", safeParse(json, run.req.arguments()))
                        put("output", run.output)
                        put("status", run.status)
                        put("ms", run.ms)
                    })
                }))
                emit("\n")
            }
            // 超长工具输出（readFile/readScreenAll/loadDocuments）硬上限，
            // 否则它会永久留在上下文里，之后每一步都按全量计费。
            out.add(ToolExecutionResultMessage.from(run.req, ContextSlim.bound(run.output, run.req.name())))
        }
        return out
    }

    private fun runTool(req: ToolExecutionRequest): ToolRun {
        val started = System.currentTimeMillis()
        var output: String
        var status = "ok"
        try {
            output = execTool(req)
        } catch (t: Throwable) {
            Log.w(TAG, "tool ${req.name()} failed", t)
            output = "ERROR: ${t.javaClass.simpleName}: ${t.message}"
            status = "error"
        }
        return ToolRun(req, output, status, System.currentTimeMillis() - started)
    }

    /**
     * app.js does not send attachments as structured data — it folds them into
     * the user message text as `文件名（/绝对/路径）`. Images become real
     * multimodal parts (the vision model sees pixels); documents (docx/pptx/
     * xlsx/pdf/text) get their text extracted and appended, because the model
     * cannot parse a .docx.
     */
    private fun userMessageWithAttachments(text: String, paths: List<String>): UserMessage {
        val parts = ArrayList<Content>()
        val docs = StringBuilder()

        for (p in paths) {
            val f = java.io.File(p)
            if (!f.isFile || f.length() == 0L) continue

            if (DocumentReader.isImage(f.name)) {
                // 原文件不动；只修正发送给视觉模型的副本方向/格式。
                val prepared = ImagePrep.base64ForModel(f) ?: continue
                parts.add(ImageContent.from(prepared.first, prepared.second))
            } else {
                val extracted = DocumentReader.extract(f, ctx) ?: continue
                docs.append("\n\n===== 附件：").append(f.name).append(" =====\n")
                    .append(extracted)
            }
        }

        val fullText = text + docs.toString()
        // See UserMessages.kt: from(text, *parts) puts the text in `name` and
        // drops it from the contents, which is how the question disappeared
        // whenever an image was attached.
        return userMessageWithParts(fullText, parts)
    }

    private fun safeParse(json: Json, raw: String): kotlinx.serialization.json.JsonElement = runCatching {
        json.parseToJsonElement(raw)
    }.getOrElse { JsonPrimitive(raw) }

    /**
     * Single-shot, tool-free completion. Used by the memory summarizer, which
     * needs one model answer and none of the agent loop.
     */
    suspend fun oneShot(system: String, user: String, feature: String = "main"): String = withContext(Dispatchers.IO) {
        runCatching {
            val m = modelFor(feature)
            val req = ChatRequest.builder()
                .messages(
                    listOf<ChatMessage>(
                        SystemMessage.from(system),
                        UserMessage.from(user),
                    )
                )
                .build()
            RequestLog.log(req, "", m, "complete")
            buildModel(feature = feature).chat(req).aiMessage()?.text().orEmpty()
        }.getOrDefault("")
    }

    /** Short human-readable label for the status notification. */
    private fun describeStep(req: ToolExecutionRequest): String {
        val args = runCatching { json.parseToJsonElement(req.arguments()).jsonObject }
            .getOrNull()
        fun arg(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            args?.get(k)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }
        val detail = when (req.name()) {
            "look" -> "看屏幕"
            "tapText" -> "点击「${arg("text") ?: ""}」"
            "tap" -> "点击 (${arg("x")},${arg("y")})"
            "swipe" -> "滑动"
            "scroll" -> "滚动 ${arg("direction") ?: ""}"
            "typeText" -> "输入「${arg("text")?.take(20) ?: ""}」"
            "press" -> "按键 ${arg("key") ?: ""}"
            "launchApp" -> "打开 ${arg("app") ?: ""}"
            "openUrl" -> "打开网页"
            "webSearch" -> "搜索「${arg("query")?.take(20) ?: ""}」"
            "fetchUrl" -> "抓取网页"
            "readFile", "writeFile", "appendFile" -> "读写文件"
            "listDir", "mkdir", "deleteFile", "renameFile", "copyFile" -> "整理文件"
            "wait" -> "等待"
            else -> req.name()
        }
        return "正在：$detail"
    }

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    // ------------------------------------------------------------- model list

    @Volatile
    private var cachedModels: List<String> = emptyList()

    @Volatile
    private var cachedAt: Long = 0L

    /**
     * Ask the CONFIGURED provider which models it offers, via the
     * OpenAI-compatible `GET {baseUrl}/models`. No vendor list is compiled in, so
     * whichever endpoint the user typed is the one that gets queried.
     *
     * @param maxAgeMs how long a previous answer stays good for.
     */
    suspend fun listModels(force: Boolean = false, maxAgeMs: Long = 5 * 60_000L): List<String> {
        if (baseUrl.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        if (!force && cachedModels.isNotEmpty() && now - cachedAt < maxAgeMs) return cachedModels

        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                val url = baseUrl.trimEnd('/') + "/models"
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    if (apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                    setRequestProperty("Accept", "application/json")
                }
                if (conn.responseCode !in 200..299) {
                    Log.w(TAG, "listModels: HTTP ${conn.responseCode} from $url")
                    return@runCatching emptyList()
                }
                val body = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                val data = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                    ?: return@runCatching emptyList()
                data.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
                    .filter { it.isNotBlank() }
                    .sorted()
            }.onFailure { Log.w(TAG, "listModels failed", it) }.getOrDefault(emptyList())
        }

        if (fetched.isNotEmpty()) {
            cachedModels = fetched
            cachedAt = now
            return fetched
        }
        // Fall back to whatever the user selected, so the UI is never empty just
        // because the provider is unreachable right now.
        return modelName.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
    }

    /** Non-suspending view for hot paths: cached models, else the chosen one. */
    fun modelsSnapshot(): List<String> =
        cachedModels.ifEmpty { listOfNotNull(modelName.takeIf { it.isNotBlank() }) }

    /**
     * Models the user ticked in 模型管理.
     *
     * Empty means "no opinion": every model the provider reports stays visible,
     * which is the behaviour before the checkboxes existed. Stored newline-joined
     * because a SharedPreferences string set cannot be mutated in place.
     */
    var enabledModels: List<String>
        get() = prefs.getString("aim_enabled_models", "")
            ?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        set(v) = prefs.edit()
            .putString("aim_enabled_models", v.distinct().joinToString("\n"))
            .apply()

    /**
     * What the model pickers should show.
     *
     * The current model is appended even when it is not ticked — otherwise the
     * top-bar selector renders "（未检测到）" and looks broken after unticking
     * whatever happens to be in use.
     */
    fun visibleModels(): List<String> {
        val all = modelsSnapshot()
        val on = enabledModels
        if (on.isEmpty()) return all
        val picked = all.filter { it in on }
        return if (modelName.isNotBlank() && modelName !in picked) picked + modelName else picked
    }

    /**
     * Push 设置 → 联网 into WebTools. Called at start and whenever settings save.
     *
     * The search key falls back to the model's own API Key: for DeepSeek and
     * Qwen it is literally the same credential, and asking the user to paste it
     * twice is how you get "搜索接口 401" from a working setup.
     */
    fun syncWebConfig() {
        WebTools.mode = prefs.getString("web_mode", "device") ?: "device"
        WebTools.style = prefs.getString("web_api_style", "deepseek") ?: "deepseek"
        WebTools.base = prefs.getString("web_api_base", "") ?: ""
        WebTools.key = (prefs.getString("web_api_key", "") ?: "").ifBlank { apiKey }
        WebTools.strategy = prefs.getString("web_search_strategy", "turbo") ?: "turbo"
    }

    /** True when the provider does the searching inside the chat completion. */
    private fun providerSearchesInsideModel(): Boolean =
        prefs.getString("web_mode", "device") == "api" &&
            prefs.getString("web_api_style", "deepseek") == "qwen"

    /**
     * DashScope-style server-side search: `enable_search` is a top-level body
     * field on the OpenAI-compatible endpoint, so it rides along with every
     * completion (LangChain4j's customParameters are flattened into the body).
     */
    private fun serverSearchParams(): Map<String, Any>? {
        if (!providerSearchesInsideModel()) return null
        val out = mutableMapOf<String, Any>("enable_search" to true)
        val strategy = prefs.getString("web_search_strategy", "turbo") ?: "turbo"
        if (strategy.isNotBlank() && strategy != "turbo") {
            out["search_options"] = mapOf("search_strategy" to strategy)
        }
        return out
    }


private val TASK_MARKER_CONTRACT =
    "【任务状态协议（系统注入，不是用户新要求）】\n" +
        "当你完成用户本轮请求时，在最终回复最后单独一行输出：AIM_TASK_DONE\n" +
        "若任务被中断、需要确认或还有后续步骤，在最后单独一行输出：AIM_TASK_PENDING: <进度与下一步>。\n" +
        "只放在最终正文最后一行，不要写在思考或工具参数里。"

/** 接口返回的额度 / 余额不足提示。 */
private fun isQuotaInsufficientError(t: Throwable): Boolean {
    var c: Throwable? = t
    var depth = 0
    while (c != null && depth++ < 8) {
        val m = (c.message ?: "").lowercase()
        if (listOf("insufficient", "quota", "balance", "余额", "额度").any { m.contains(it) }) return true
        c = c.cause
    }
    return false
}

private fun isOfficialDeepSeek(base: String): Boolean =
    base.contains("api.deepseek.com", true) || base.lowercase().contains("deepseek")

/** 中转站拒绝 reasoning_effort + tools 同传（提示改用 /v1/responses）。 */
private fun isReasoningEffortToolsError(t: Throwable): Boolean {
    var c: Throwable? = t
    var depth = 0
    while (c != null && depth++ < 8) {
        val m = (c.message ?: "").lowercase()
        if (m.contains("function tools with reasoning_effort") ||
            (m.contains("reasoning_effort") && m.contains("not supported") &&
                (m.contains("/v1/responses") || m.contains("none")))
        ) return true
        c = c.cause
    }
    return false
}

/** 模型接口返回 HTML 页面而不是 JSON（Jackson 报 Unexpected character ('<')）。 */
private fun isHtmlResponseError(t: Throwable): Boolean {
    var c: Throwable? = t
    var depth = 0
    while (c != null && depth++ < 8) {
        val n = c.javaClass.name.lowercase()
        val m = (c.message ?: "").lowercase()
        if (m.contains("unexpected character ('<'") || m.contains("<!doctype html") ||
            m.contains("<html") || (n.contains("jsonparse") && m.contains("expected a valid value"))
        ) return true
        c = c.cause
    }
    return false
}

/** Network/timeouts/rate limits that are worth retrying with backoff. */
private fun isRetryableModelError(t: Throwable): Boolean {
    val m = ((t.message ?: "") + " " + (t.cause?.message ?: "") + " " + t.javaClass.simpleName).lowercase()
    if (listOf("401", "403", "invalid api key", "unauthorized", "insufficient", "quota",
            "balance", "model not found", "404", "400 bad request").any { m.contains(it) }) return false
    return listOf(
        "timeout", "timed out", "read timed out", "connect", "connection reset",
        "connection refused", "reset by peer", "broken pipe", "unexpected end", "eof",
        "socket", "unknownhost", "unreachable", "temporarily unavailable",
        "service unavailable", "502", "503", "504", "429", "rate limit",
        "too many requests", "408", "network", "httptimeout", "timeoutexception",
        "ssl", "handshake", "premature close", "connection closed", "closed connection",
        "end of stream", "connectexception", "sockettimeout",
    ).any { m.contains(it) }
}

    companion object {
        /**
         * Images per request: ONE.
         *
         * 50 full-resolution screenshots means 50 bitmaps plus 50 base64 strings
         * alive at once — that is what caused the complete OOM. One image is also
         * all the model can meaningfully look at in a turn.
         */
        private const val MAX_IMAGES_PER_REQUEST = 1

        /** How many times to insist on `decide_focus` before giving up. */
        private const val MAX_FOCUS_NAGS = 2

        /** Output budget default; the user can raise or lower it in settings. */
        const val DEFAULT_MAX_TOKENS = 393216

        /** The four reasoning levels accepted by OpenAI-compatible endpoints. */
        private val THINK_LEVELS = setOf("off", "low", "medium", "high")
    }
}