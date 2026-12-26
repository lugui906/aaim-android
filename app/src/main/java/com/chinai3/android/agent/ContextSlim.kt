package com.chinai3.android.agent

import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ChatMessage
import dev.langchain4j.data.message.ToolExecutionResultMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 每回合模型请求前的零模型调用瘦身，目的只有一个：少烧 token。
 *
 * 长任务里真正占 token 的不是用户输入，而是旧的工具回显（readFile / sh 输出、
 * 读屏文本）和几十个工具的完整 schema。它们在循环里每多一步就被全量重发一次，
 * 长会话由此变成 O(n²) 计费。
 *
 * 这里只做三件不调用模型、也不改变语义的事：
 *  1. [slimOldToolOutputs]：较旧的工具结果只留头+尾，最近几条保持完整；
 *  2. [bound]：单个超长工具输出最多 2 万字符 / 2000 行，避免一次读屏撑爆请求；
 *  3. [compact]：工具 schema 的说明压到 600 字符、参数说明压到 240 字符。
 *
 * 注意：只在「组请求」时生成一份新列表，不改写循环里的 msgs 本身——
 * assistant(tool_calls) 与紧随其后的 tool 消息必须成对，裁剪内容不能破坏顺序。
 */
object ContextSlim {

    private const val KEEP_RECENT = 6
    private const val MAX_CHARS = 1_200
    // 工具输出第一次进 msgs 时就压小，保住前缀缓存；不能等发送前再裁。
    private const val TOOL_MAX_CHARS = 900
    private const val TOOL_MAX_LINES = 200

    /** 旧工具结果裁成头尾；最近 [KEEP_RECENT] 条原样保留。 */
    fun slimOldToolOutputs(
        messages: List<ChatMessage>,
        keepRecent: Int = KEEP_RECENT,
        maxChars: Int = MAX_CHARS,
    ): List<ChatMessage> {
        if (messages.size <= keepRecent) return messages
        val cut = messages.size - keepRecent
        var touched = false
        val out = ArrayList<ChatMessage>(messages.size)
        messages.forEachIndexed { i, m ->
            if (i < cut && m is ToolExecutionResultMessage) {
                val text = m.text()
                if (text.length > maxChars) {
                    val short = text.take(maxChars - 320) +
                        "\n…（较早的工具输出已省略 ${text.length - maxChars + 320} 字）…\n" +
                        text.takeLast(300)
                    out.add(ToolExecutionResultMessage.from(m.id(), m.toolName(), short))
                    touched = true
                    return@forEachIndexed
                }
            }
            // writeFile/patch 的 arguments 里常塞着整份文件，旧调用也要裁。
            // id 与顺序不变，tool_calls -> tool 的相邻约束不受影响。
            if (i < cut && m is AiMessage) {
                val reqs = m.toolExecutionRequests().orEmpty()
                if (reqs.any { (it.arguments() ?: "").length > maxChars }) {
                    val slimReqs = reqs.map { r ->
                        ToolExecutionRequest.builder()
                            .id(r.id()).name(r.name())
                            .arguments(clip(r.arguments() ?: "", maxChars))
                            .build()
                    }
                    out.add(m.toBuilder().toolExecutionRequests(slimReqs).build())
                    touched = true
                    return@forEachIndexed
                }
            }
            out.add(m)
        }
        return if (touched) out else messages
    }

    /** 单个工具输出硬上限，防止 readFile/readScreenAll 一次塞进几十万字符。 */
    fun bound(text: String, tool: String): String {
        if (text.isEmpty()) return text
        var lines = 1
        for (c in text) if (c == '\n') lines++
        if (text.length <= TOOL_MAX_CHARS && lines <= TOOL_MAX_LINES) return text
        var bytes = 0
        var count = 1
        var end = 0
        while (end < text.length) {
            val cp = text.codePointAt(end)
            val n = Character.charCount(cp)
            val b = when {
                cp <= 0x7f -> 1
                cp <= 0x7ff -> 2
                cp <= 0xffff -> 3
                else -> 4
            }
            if (bytes + b > TOOL_MAX_CHARS || (cp == '\n'.code && count >= TOOL_MAX_LINES)) break
            if (cp == '\n'.code) count++
            bytes += b
            end += n
        }
        return text.substring(0, end).trimEnd('\n') +
            "\n[输出过长，已截断（最多 $TOOL_MAX_LINES 行 / $TOOL_MAX_CHARS 字符；完整内容见界面工具卡片）]（工具：$tool）"
    }

    /** 工具说明瘦身：保留 schema 结构，只压 description 字段。 */
    private fun clip(s: String, max: Int): String =
        if (s.length <= max) s else s.take(max - 1) + "…"

    fun compact(spec: ToolSpecification): ToolSpecification = runCatching {
        val raw = Json.parseToJsonElement(spec.toJson()).jsonObject.toMutableMap()
        val desc = clip(spec.description().trim().replace(Regex("\\s+"), " "), 600)
        raw["description"] = JsonPrimitive(desc)
        val params = raw["parameters"] as? JsonObject
        if (params != null) {
            val pm = params.toMutableMap()
            val props = pm["properties"] as? JsonObject
            if (props != null) {
                val nm = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
                props.forEach { (k, v) ->
                    if (v is JsonObject) {
                        val vm = v.toMutableMap()
                        val d = vm["description"]
                        if (d is JsonPrimitive && d.content.length > 240) {
                            vm["description"] = JsonPrimitive(clip(d.content, 240))
                        }
                        nm[k] = JsonObject(vm)
                    } else nm[k] = v
                }
                pm["properties"] = JsonObject(nm)
            }
            raw["parameters"] = JsonObject(pm)
        }
        ToolSpecification.fromJson(JsonObject(raw).toString())
    }.getOrDefault(spec)

    fun compactSpecs(specs: List<ToolSpecification>): List<ToolSpecification> = specs.map(::compact)
}
