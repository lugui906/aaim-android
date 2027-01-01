package com.chinai3.android.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ceil

/**
 * 内置 Better-chat：Android 端研究型问答。
 * 复用 Aaim 配置的 base_url / api_key；DeepSeek 走服务端联网工具。
 */
object BetterChat {
    const val ANSWER_MARKER = "<!--aaim:conclusion-->"
    private val CONCLUSION_PREFIX = Regex(
        """^\s*(?:#{1,6}\s*结论\s*|(?:\*\*)?结论(?:\*\*)?\s*[：:]\s*|(?:\*\*)?结论(?:\*\*)?\s*\n+)""",
        RegexOption.IGNORE_CASE,
    )

    fun stripConclusion(text: String): String {
        var t = text.trim()
        while (true) {
            val next = t.replaceFirst(CONCLUSION_PREFIX, "").trim()
            if (next == t) return t
            t = next
        }
    }

    /** 防止 {"aim_...} 协议行或 {"answer":"…"} 包装泄漏到正文。 */
    fun sanitizeAnswer(text: String): String {
        var t = text.trim()
        if (t.isEmpty()) return t
        t = t.lineSequence()
            .filterNot { it.trimStart().startsWith("{\"aim_") }
            .joinToString("\n").trim()
        Regex("""^```(?:json|JSON)\s*\n([\s\S]*?)\n```\s*$""").find(t)?.let {
            t = it.groupValues[1].trim()
        }
        if (t.startsWith("{") && t.endsWith("}")) {
            val o = runCatching { JSONObject(t) }.getOrNull()
            if (o != null) {
                for (k in listOf("answer", "content", "text", "report", "result")) {
                    val v = o.opt(k)
                    if (v is String) { t = v.trim(); break }
                }
            }
        }
        return t
    }

    fun cleanForDisplay(report: String): String {
        val idx = report.indexOf(ANSWER_MARKER)
        if (idx < 0) return sanitizeAnswer(stripConclusion(report))
        val before = report.substring(0, idx).trimEnd()
        val after = stripConclusion(report.substring(idx + ANSWER_MARKER.length))
        return sanitizeAnswer(if (before.isBlank()) after else before + "\n\n" + after)
    }

    fun splitReport(report: String): Pair<String, String> {
        val idx = report.indexOf(ANSWER_MARKER)
        if (idx < 0) return "" to sanitizeAnswer(stripConclusion(report))
        return report.substring(0, idx).trim() to
            sanitizeAnswer(stripConclusion(report.substring(idx + ANSWER_MARKER.length)))
    }


    private val IMAGE_ACTION_WORDS = listOf(
        "转换", "调色", "改色", "变色", "亮色", "暗色", "壁纸", "主题", "修图", "美化",
        "滤镜", "裁剪", "旋转", "翻转", "去背景", "抠图", "水印", "压缩图片", "格式转换",
        "生成图片", "画一张", "绘制", "替换颜色", "改成", "换成",
    )

    /** 带图片路径 + 处理动作（转换/调色/裁剪/换亮色…）是工具任务，不是图片问答。 */
    fun looksLikeImageAction(text: String): Boolean {
        val t = text.trim()
        val hasPath = Regex(
            """(?:file://)?/[^\s，。；、）)]+\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
        if (listOf("文字", "识别", "OCR", "提取", "内容", "读题", "批改").any { t.contains(it) }) return false
        return hasPath && IMAGE_ACTION_WORDS.any { t.contains(it) }
    }


    /** 兜底：模型忘了调用 suggestNext 时，从“如果需要，我可以…”里提取下一步按钮。 */
    fun autoNextActions(answer: String): List<Pair<String, String>> {
        val t = answer.trim()
        if (t.isEmpty()) return emptyList()
        val cue = listOf(
            "如果需要", "如果你", "如果你想让", "需要的话", "要不要", "需要我",
            "我可以接着", "我可以继续", "我可以帮你", "我能再", "我可以再", "我还能",
            "可以选择", "选项", "接下来", "下一步", "还可以", "两件事", "三件事",
        )
        if (cue.none { t.contains(it) }) return emptyList()
        val markers = listOf('①', '②', '③', '④', '⑤')
        val hits = markers.mapNotNull { m ->
            val p = t.indexOf(m)
            if (p >= 0) p to m else null
        }.sortedBy { it.first }
        if (hits.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for ((i, hit) in hits.withIndex()) {
            val start = hit.first + 1
            val end = hits.getOrNull(i + 1)?.first ?: t.length
            val raw = t.substring(start, end).trim().trim('；', ';', '。', '.', '，', ',').trim()
            if (raw.length < 4) continue
            val label = if (raw.length > 14) raw.take(14) + "…" else raw
            out.add(label to raw)
        }
        return out.take(3)
    }

    private const val TIMEOUT = 240_000

    fun shouldAutoAnswer(text: String, hasImages: Boolean, hasHistory: Boolean = false): Boolean {
        val t = text.trim()
        if (t.isBlank()) return false
        // 路径里的“下载”是目录名，不是“下载文件”动作；URL 同理。先移除再判断。
        val clean = t
            // 只去掉“带图片扩展名的绝对路径”；不要把紧跟在路径后的中文指令一起吃掉。
            // 例：/usr/share/backgrounds/a.jpg转换亮色主题 -> " 转换亮色主题"
            .replace(Regex(
                """(?:file://)?/[^\s，。；、）)]*?\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif)""",
                RegexOption.IGNORE_CASE,
            ), " ")
            .replace(Regex("""https?://\S+"""), " ")
        // 图片处理/转换/调色/裁剪是工具任务，不能送进 Better。
        if (looksLikeImageAction(t)) return false

        // 动作类请求一律交给主 agent：Better-chat 没有文件、桌面、命令能力。
        // 「把结果写到桌面」「保存到文件」没有疑问词，但绝不能进 Better。
        val actionVerbs = listOf(
            "打开", "关闭", "点击", "双击", "右键", "运行", "启动", "执行", "安装", "卸载",
            "删除", "移除", "移动", "复制", "拷贝", "粘贴", "重命名", "改名", "整理", "截图", "录屏",
            "录制", "操作", "控制", "创建", "新建", "保存", "写入", "写到", "写进", "写成",
            "写出", "写一份", "写个", "放到", "放在", "放进", "弄到", "存到", "存为", "存成",
            "存一下", "导出", "输出到", "读取", "读一下", "查看文件", "列出", "查找文件",
            "搜索文件", "下载", "上传", "发送", "发给", "发到", "发我", "给我发", "传给我",
            "编译", "构建", "部署", "修复", "调试", "配置", "设置", "修改", "编辑", "改成",
            "换成", "添加", "插入", "合并", "转换", "压缩", "解压", "翻译", "做个", "做一份",
            "生成", "帮我做", "帮我写", "帮我改", "帮我把",
        )
        val action = actionVerbs.any { clean.contains(it) } ||
            (clean.contains("把") && (clean.contains("到") || clean.contains("成") || clean.contains("为")))
        // 「怎么/如何/为什么」是在问方法，不是让你去做，仍按知识问答处理。
        val explain = listOf(
            "是什么", "什么是", "为什么", "如何", "怎么", "怎样", "区别", "原理",
            "解释", "评价", "介绍", "对比",
        ).any { clean.contains(it) }
        if (action && !explain) return false
        if (explain) return true
        // 图片问答/OCR/看图理解一律交给 Better-chat；明确的图片操作（保存/导出/
        // 编辑等）已经被上面的动作判断拦回主 agent。
        if (hasImages) return true
        val question = clean.contains("？") || clean.contains("?") ||
            listOf("最新", "多少", "哪一", "哪个", "吗", "呢", "什么", "是否", "能不能", "可不可以").any { clean.contains(it) }
        if (question) return true
        if (hasHistory) {
            // 续聊只接管“像话题”的短句；带动作或命令意味的（写下来、存一下、放桌面、
            // 弄一下、照这个做、按这个来……）一律交给主 agent，不能因为首轮是问答
            // 就把后续回合锁死在 chat。
            val bareTopic = clean.length <= 20 &&
                listOf("，", "。", "！", "；", "：", "\n").none { clean.contains(it) } &&
                listOf(
                    "把", "请", "帮", "给", "将", "去", "再", "直接", "顺便", "然后", "接着",
                    "现在", "马上", "立刻", "一下", "下来", "起来", "出来", "开始", "继续",
                    "写", "存", "放", "发", "做", "弄", "搞", "改", "删", "建", "开", "关",
                    "点", "跑", "装", "卸", "移", "复", "整", "截", "导", "编", "翻", "传",
                    "保", "加", "插", "合", "转", "压", "解", "执", "运", "启", "换", "调",
                    "设", "配", "修", "试", "部", "署", "生", "成", "制", "作", "照", "按",
                    "来", "查", "看", "读", "列", "搜", "找",
                ).none { clean.contains(it) }
            if (bareTopic) return true
        }
        return false
    }

    /**
     * DeepSeek /responses 对单次输入有硬上限。Chat 模式会把长期记忆、完整历史
     * 和文档一起塞进 context，容易超过 32768 token；这里按预算裁剪，问题优先，
     * 上下文保留头尾。Android 不带 jtokkit，用中英文保守估算。
     */
    private const val MAX_INPUT_TOKENS = 1_000_000
    private const val IMAGE_RESERVE_TOKENS = 1_500
    private const val TRUNCATE_MARK = "\n\n…（输入过长，中间部分已省略）…\n\n"

    private fun estimateTokens(text: String): Int {
        var n = 0.0
        for (ch in text) {
            n += when {
                ch.code >= 0x2E80 -> 1.0      // CJK / emoji：约 1 字 1 token
                ch.isWhitespace() -> 0.15
                else -> 0.28                   // 英文约 3.5 字符 1 token
            }
        }
        return ceil(n).toInt()
    }

    private fun fitInputText(question: String, context: String, instructions: String, imageCount: Int, maxTokens: Int = MAX_INPUT_TOKENS): String {
        val budget = (maxTokens - estimateTokens(instructions) -
            imageCount * IMAGE_RESERVE_TOKENS).coerceAtLeast(4_000)
        val prefix = "问题：\n"
        val bridge = "\n\n上下文/材料：\n"
        val bodyBudget = (budget - estimateTokens(prefix + bridge)).coerceAtLeast(1_000)

        var q = question
        var ctx = context
        val qTokens = estimateTokens(q)
        if (qTokens + estimateTokens(ctx) > bodyBudget) {
            val ctxBudget = (bodyBudget - qTokens).coerceAtLeast(0)
            if (ctxBudget > 0) {
                ctx = truncateMiddle(ctx, ctxBudget)
            } else {
                q = truncateMiddle(question, bodyBudget)
                ctx = ""
            }
        }

        var text = if (ctx.isBlank()) q else prefix + q + bridge + ctx
        if (estimateTokens(text) > budget) {
            text = truncateMiddle(text, budget)
        }
        return text
    }

    private fun truncateMiddle(text: String, maxTokens: Int): String {
        if (text.isEmpty() || maxTokens <= 0) return ""
        if (estimateTokens(text) <= maxTokens) return text

        val marker = TRUNCATE_MARK
        if (estimateTokens(marker) >= maxTokens) return takePrefixByTokens(text, maxTokens)

        var lo = 0
        var hi = text.length / 2
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            val candidate = text.take(mid) + marker + text.takeLast(mid)
            if (estimateTokens(candidate) <= maxTokens) lo = mid else hi = mid - 1
        }
        if (lo <= 0) return takePrefixByTokens(text, maxTokens)
        return text.take(lo) + marker + text.takeLast(lo)
    }

    private fun takePrefixByTokens(text: String, maxTokens: Int): String {
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (estimateTokens(text.take(mid)) <= maxTokens) lo = mid else hi = mid - 1
        }
        return text.take(lo)
    }

    /** 从 DeepSeek 的 400 错误里解析服务端真正接受的上限。 */
    private fun apiInputLimit(errorBody: String): Int? {
        Regex("""exceeds max\s+(\d+)\s+tokens""", RegexOption.IGNORE_CASE)
            .find(errorBody)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("""(?:maximum|max)\s+(?:context length|input)[^\d]{0,20}(\d{4,})""", RegexOption.IGNORE_CASE)
            .find(errorBody)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    fun run(ctx: Context, question: String, context: String = "", deepThink: Boolean = false, images: List<Pair<String, String>> = emptyList(), voice: Boolean = false, thinking: (String) -> Unit = {}, answerDelta: (String) -> Unit = {}, progress: (String) -> Unit = {}): String {
        val q = question.trim()
        if (q.isBlank()) return "ERROR: Better-chat 缺少 question"
        val prefs = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("better_chat_enabled", true)) {
            return "ERROR: 深度回答（BetterChat）已在设置中关闭，请在设置里打开或切回 Agent 模式。"
        }
        val base = (prefs.getString("base_url", "") ?: "").trim().trimEnd('/')
        val key = (prefs.getString("api_key", "") ?: "").trim()
        if (base.isBlank() || key.isBlank()) return "ERROR: Better-chat 还没有配置接口地址或 API Key"
        val fmObj = runCatching { org.json.JSONObject(prefs.getString("feature_models", "{}") ?: "{}") }.getOrNull()
        val betterModel = (fmObj?.optString("better_chat", "") ?: "").trim()
            .ifBlank { prefs.getString("model", "") ?: "" }.ifBlank { "deepseek-flash" }
        val baseDeepSeek = base.contains("deepseek", true)
        val deepSeekApi = baseDeepSeek && betterModel.lowercase().contains("deepseek")

        val system = """
            你是 Better-chat，一个高精度研究型问答子模型。你没有手机操作能力，只负责回答。
            【最高优先级·能力边界】你不能实际操作用户的手机或电脑。
            如果任务既需要你回答/生成内容（例如按图片参考答案、整理文本、写方案），又需要实际操作，
            先把内容完整回答出来，最后单独一行输出 __AIM_SWITCH_AGENT__；Agent 会接续执行，并拿到你上面生成的内容。
            如果只是纯操作、没有内容要生成（打开/安装/运行/截图等），只输出一行 __AIM_SWITCH_AGENT__。
            纯知识问答、解释、写作、代码示例、分析不要输出这个标记。不要假装已经完成实际操作。
            回答结构（必须）：
            - 第一句直接给结论/精华，不要先列检索词、来源或分析过程。
            - 然后给 2–4 条最关键证据，按重要性排序；次要细节省略或放最后。
            - 多来源冲突时先说“以哪个为准/为什么”，再列差异。
            - 资料不足时第一句说“目前能确定的是…”，再说不确定什么。
            - 图片/作业任务第一句给最终答案或批改结论，再逐题/逐空说明。
            - 图片/作业默认直接看整张、直接批改；不要主动切块，也不要在回答里描述切图过程。
            - 需要成绩分析、分数分布、错题分类、趋势/对比时，用 ```aaim-html 输出完整、自包含的 HTML 可视化（内联 CSS/SVG/JS，不引用外部 CDN/图片），先给一句结论，再给可视化。
            - 不要复述问题、不要写“我将搜索/我已检索/让我分析”。
            - 正文不要用“结论”作为标题或前缀，直接写答案。
            回答要求：先给结论，再给证据；区分事实、推断和未知；不编造版本、数字、链接和引文。
            多来源冲突时并列呈现；重要结论必须附来源；资料不足时明确说明缺什么。
            联网策略：按问题需要先搜索约 4 个互补查询，看到结果后复核；只有版本冲突、缺少官方来源或信息不完整时才追加搜索/阅读；信息足够就尽快回答，最多 8 次服务端工具调用。
            再次强调能力边界：如果本轮既要生成答案/内容又要实际执行手机/电脑操作，先完整输出内容，最后一行输出 __AIM_SWITCH_AGENT__；
            纯操作没有内容时只输出 __AIM_SWITCH_AGENT__；纯知识问答/解释/写作/代码示例不要输出。不要假装完成。
        """.trimIndent() +
            if (voice) {
                "\n\n【语音通话】回答会被直接朗读。必须口语化、简短：1~3 句，尽量 80 字以内；" +
                    "先给结论，不展开推理；不要 Markdown、列表、表格、代码块或链接堆砌；" +
                    "不要念检索过程、工具调用或命令。"
            } else ""

        if (!deepSeekApi) {
            return runGeneric(ctx, prefs, base, key, betterModel, system, q, context, images, voice, thinking, answerDelta, progress)
        }
        var inputBudget = MAX_INPUT_TOKENS
        var root: JSONObject? = null
        val url = base.removeSuffix("/v1") + "/responses"
        while (root == null) {
            val inputText = fitInputText(q, context, system, images.size, inputBudget)
            val input: Any = if (images.isEmpty()) inputText else JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().put("type", "input_text").put("text", inputText))
                        images.take(8).forEach { (b64, mime) ->
                            put(JSONObject().put("type", "input_image").put("image_url", "data:$mime;base64,$b64"))
                        }
                    })
                })
            }
            val body = JSONObject().apply {
                put("model", betterModel)
                put("input", input)
                put("instructions", system)
                put("tools", JSONArray().apply {
                    put(JSONObject().put("type", "deepseek_web_search"))
                    put(JSONObject().put("type", "deepseek_read_url"))
                })
                val effort = when {
                    voice -> "low"
                    deepThink -> "high"
                    prefs.getString("think_level", "medium") == "off" -> "low"
                    prefs.getString("think_level", "medium") in setOf("low", "medium", "high") ->
                        prefs.getString("think_level", "medium")
                    else -> "medium"
                }
                put("reasoning", JSONObject().put("effort", effort))
                put("max_tool_calls", if (voice) 3 else 8)
                put("max_output_tokens", if (voice) 800 else 393216)
            }
                RequestLog.logRawText("betterchat", body.toString(), "", betterModel)

            // 先走 SSE：搜索词/阅读链接/思考摘要边发生边 progress，前端实时显示。
            val streamed = streamResponses(url, key, body, thinking, answerDelta, progress)
            if (streamed != null && streamed.answer.isNotBlank()) {
                return buildReport(streamed.reasons, streamed.queries, streamed.sources, streamed.answer)
            }
            val plainBody = JSONObject(body.toString()).put("stream", false)
            val (code, text) = try {
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = TIMEOUT
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $key")
                }
                c.outputStream.use { it.write(plainBody.toString().toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                c.disconnect()
                code to text
            } catch (e: Exception) {
                return "ERROR: Better-chat 请求失败：${e.message}"
            }
            if (code !in 200..299) {
                val limit = apiInputLimit(text)
                if (limit != null && inputBudget > limit) {
                    // 有些服务商/模型对单次输入另有 32K 之类的硬上限；本地预算按
                    // 1M 放行，但接口真的拒绝时退回它声明的上限再试一次。
                    inputBudget = (limit - 2_000).coerceAtLeast(4_000)
                    continue
                }
                return "ERROR: Better-chat HTTP $code：${text.take(300)}"
            }
            root = JSONObject(text)
        }

        if (root?.optString("status") == "incomplete" || root?.has("incomplete_details") == true) {
            progress("回答可能未完整结束（达到输出上限），可让我「接着写」。")
        }
        val reasons = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val sources = mutableListOf<Triple<String, String, String>>()
        val seen = HashSet<String>()
        val answer = StringBuilder()
        val output = root?.optJSONArray("output") ?: JSONArray()
        for (i in 0 until output.length()) {
            val o = output.optJSONObject(i) ?: continue
            when (o.optString("type")) {
                "reasoning" -> {
                    val content = o.optJSONArray("content") ?: continue
                    for (j in 0 until content.length()) {
                        val c = content.optJSONObject(j) ?: continue
                        if (c.optString("type") == "reasoning_text") {
                            val t = c.optString("text").trim()
                            if (t.isNotBlank()) reasons += t
                        }
                    }
                }
                "web_search_call" -> {
                    val action = o.optJSONObject("action") ?: continue
                    val qs = action.optJSONArray("queries")
                    if (qs != null) for (j in 0 until qs.length()) {
                        val qq = qs.optString(j).trim()
                        if (qq.isNotBlank() && qq !in queries) queries += qq
                    }
                    val ss = action.optJSONArray("sources")
                    if (ss != null) for (j in 0 until ss.length()) {
                        val s = ss.optJSONObject(j) ?: continue
                        val u = s.optString("url")
                        if (u.isNotBlank() && seen.add(u)) {
                            sources += Triple(s.optString("title"), u, s.optString("published_at"))
                        }
                    }
                }
                "message" -> {
                    val content = o.optJSONArray("content") ?: continue
                    for (j in 0 until content.length()) {
                        val c = content.optJSONObject(j) ?: continue
                        if (c.optString("type") == "output_text") {
                            answer.append(c.optString("text"))
                            val ans = c.optJSONArray("annotations")
                            if (ans != null) for (k in 0 until ans.length()) {
                                val a = ans.optJSONObject(k) ?: continue
                                if (a.optString("type") == "url_citation") {
                                    val u = a.optString("url")
                                    if (u.isNotBlank() && seen.add(u)) {
                                        sources += Triple(a.optString("title"), u, "")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (answer.isBlank()) return "ERROR: Better-chat 没有返回正文"
        answerDelta(answer.toString())
        reasons.forEach { thinking(it) }

        return buildReport(reasons, queries, sources, answer.toString())
    }

    /** 通用 OpenAI 兼容 /chat/completions 路径（OpenAI / Qwen / Moonshot / GLM / Ollama 等）。 */
    private fun runGeneric(
        ctx: Context,
        prefs: android.content.SharedPreferences,
        base: String,
        key: String,
        model: String,
        system: String,
        q: String,
        context: String,
        images: List<Pair<String, String>>,
        voice: Boolean,
        thinking: (String) -> Unit,
        answerDelta: (String) -> Unit,
        progress: (String) -> Unit,
    ): String {
        val rootUrl = if (base.endsWith("/v1")) base else "$base/v1"
        val url = if (base.endsWith("/chat/completions")) base else "$rootUrl/chat/completions"
        // 可选：使用独立搜索工具 API 检索一次作为上下文。
        val queries = mutableListOf<String>()
        val searchCtx = StringBuilder()
        runCatching {
            if (prefs.getString("web_mode", "device") == "api") {
                progress("Better-chat 正在检索资料…")
                val s = WebTools.search(q.replace(Regex("\\s+"), " ").trim().take(200), 5)
                if (!s.startsWith("ERROR") && s.isNotBlank()) {
                    queries += q.take(200)
                    searchCtx.append(s.take(3000))
                }
            }
        }
        val genericSystem = system + "\n\n【通用模型模式】当前通过 OpenAI 兼容 /chat/completions 调用 " + model +
            "；如提供了【检索资料】，请基于资料回答并标注来源；不要声称使用了不可用的服务端搜索工具。"
        val userText = buildString {
            if (context.isNotBlank()) append(context.trim()).append("\n\n")
            append(q)
            if (searchCtx.isNotBlank()) append("\n\n【检索资料（供参考）】\n").append(searchCtx)
        }
        val userContent: Any = if (images.isEmpty()) userText else JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", userText))
            images.take(8).forEach { (b64, mime) ->
                put(JSONObject().put("type", "image_url").put("image_url",
                    JSONObject().put("url", "data:$mime;base64,$b64")))
            }
        }
        val body = JSONObject().apply {
            put("model", model)
            put("stream", false)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", genericSystem))
                put(JSONObject().put("role", "user").put("content", userContent))
            })
        }
        RequestLog.logRawText("betterchat", body.toString(), "", model)
        progress("Better-chat 正在请求 $model…")
        val text = try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = TIMEOUT
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val resp = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            c.disconnect()
            if (code !in 200..299) return "ERROR: Better-chat HTTP $code：${resp.take(300)}"
            resp
        } catch (e: Exception) {
            return "ERROR: Better-chat 请求失败：${e.message}"
        }
        val obj = runCatching { JSONObject(text) }.getOrNull()
            ?: return "ERROR: Better-chat 响应不是合法 JSON"
        val msg = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        val reasoning = (msg?.optString("reasoning_content")?.ifBlank { msg.optString("reasoning") } ?: "").trim()
        val content = (msg?.optString("content") ?: "").trim()
        if (content.isBlank()) return "ERROR: Better-chat 接口返回空回复"
        if (reasoning.isNotBlank()) thinking(reasoning)
        answerDelta(content)
        return buildReport(if (reasoning.isBlank()) emptyList() else listOf(reasoning), queries, emptyList(), content)
    }

    private data class Streamed(
        val reasons: List<String>,
        val queries: List<String>,
        val sources: List<Triple<String, String, String>>,
        val answer: String,
    )

    private fun buildReport(
        reasons: List<String>,
        queries: List<String>,
        sources: List<Triple<String, String, String>>,
        answer: String,
    ): String = buildString {
        if (reasons.isNotEmpty()) append("## 思考与检索\n\n").append(reasons.joinToString("\n\n")).append("\n\n")
        if (queries.isNotEmpty()) {
            append("## 检索词\n\n").append(queries.joinToString("\n") { "- `$it`" }).append("\n\n")
        }
        append(ANSWER_MARKER).append("\n\n").append(answer.trim())
        if (sources.isNotEmpty()) {
            append("\n\n## 来源\n\n")
            sources.take(20).forEachIndexed { i, s ->
                val d = if (s.third.isBlank()) "" else "（${s.third.take(10)}）"
                append("${i + 1}. [${s.first.ifBlank { s.second }}](${s.second})$d\n")
            }
        }
    }.trim()

    private fun streamResponses(
        url: String,
        key: String,
        body: JSONObject,
        thinking: (String) -> Unit,
        answerDelta: (String) -> Unit,
        progress: (String) -> Unit,
    ): Streamed? {
        return try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = TIMEOUT
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Accept", "text/event-stream")
            }
            val streamBody = JSONObject(body.toString()).put("stream", true)
            c.outputStream.use { it.write(streamBody.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode !in 200..299) {
                c.disconnect()
                return null
            }
            val reasons = mutableListOf<String>()
            val queries = mutableListOf<String>()
            val sources = mutableListOf<Triple<String, String, String>>()
            val seen = HashSet<String>()
            val answer = StringBuilder()
            val reasoning = StringBuilder()
            var finalText: String? = null
            var sawComplete = false
            var sawIncomplete = false
            c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val ev = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    when (ev.optString("type")) {
                        "response.reasoning_text.delta" -> {
                            val d = ev.optString("delta")
                            if (d.isNotEmpty()) {
                                reasoning.append(d)
                                thinking(d)
                            }
                        }
                        "response.reasoning_text.done" -> {
                            val t = ev.optString("text").trim()
                            if (reasoning.isBlank() && t.isNotBlank()) {
                                reasoning.append(t)
                                thinking(t)
                            }
                        }
                        "response.output_item.done" -> {
                            val item = ev.optJSONObject("item") ?: continue
                            if (item.optString("type") != "web_search_call") continue
                            val action = item.optJSONObject("action") ?: continue
                            when (action.optString("type")) {
                                "search" -> {
                                    val qs = action.optJSONArray("queries")
                                    if (qs != null) for (i in 0 until qs.length()) {
                                        val q = qs.optString(i).trim()
                                        if (q.isNotBlank() && q !in queries) {
                                            queries.add(q)
                                            progress("检索词：$q")
                                        }
                                    }
                                    val found = action.optJSONArray("sources")?.length() ?: 0
                                    if (found > 0) progress("检索完成：找到 $found 个来源")
                                    val ss = action.optJSONArray("sources")
                                    if (ss != null) for (i in 0 until ss.length()) {
                                        val so = ss.optJSONObject(i) ?: continue
                                        val u = so.optString("url")
                                        if (u.isNotBlank() && seen.add(u)) {
                                            val title = so.optString("title")
                                            sources.add(Triple(title, u, so.optString("published_at")))
                                        }
                                    }
                                }
                                "open_page" -> {
                                    val u = action.optString("url")
                                    if (u.isNotBlank() && seen.add(u)) {
                                        val page = item.optJSONObject("page")
                                        val title = page?.optString("title").orEmpty()
                                        sources.add(Triple(title, u, page?.optString("published_at").orEmpty()))
                                        progress("阅读链接：" + (title.ifBlank { u }).take(100))
                                    }
                                }
                            }
                        }
                        "response.output_text.delta" -> {
                            val d = ev.optString("delta")
                            if (d.isNotEmpty()) {
                                if (answer.isEmpty()) progress("正在整理答案…")
                                answer.append(d)
                                answerDelta(d)
                            }
                        }
                        "response.output_text.annotation.added" -> {
                            val a = ev.optJSONObject("annotation") ?: continue
                            val u = a.optString("url")
                            if (u.isNotBlank() && seen.add(u)) {
                                sources.add(Triple(a.optString("title"), u, ""))
                            }
                        }
                        "response.output_text.done" -> {
                            // 某些服务商只在 done 事件里给完整正文；delta 可能不完整。
                            val t = ev.optString("text")
                            if (t.isNotBlank()) finalText = t
                        }
                        "response.completed" -> sawComplete = true
                        "response.incomplete" -> sawIncomplete = true
                        "response.failed", "error" -> return null
                    }
                }
            }
            c.disconnect()
            val fullReason = reasoning.toString().trim()
            if (fullReason.isNotBlank()) reasons.add(fullReason)
            finalText?.takeIf { it.isNotBlank() }?.let { full ->
                val soFar = answer.toString()
                if (full.startsWith(soFar) && full.length > soFar.length) {
                    val extra = full.substring(soFar.length)
                    if (extra.isNotBlank()) answerDelta(extra)
                }
                answer.clear(); answer.append(full)
            }
            if (sawIncomplete || !sawComplete) {
                progress("回答可能未完整结束（达到输出上限或连接提前结束），可让我「接着写」。")
            }
            if (answer.isBlank()) null else Streamed(reasons, queries, sources, answer.toString())
        } catch (e: Exception) {
            null
        }
    }

}
