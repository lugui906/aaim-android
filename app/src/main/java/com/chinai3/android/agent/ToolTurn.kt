package com.chinai3.android.agent

import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ChatMessage
import dev.langchain4j.data.message.Content
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.UserMessage

/**
 * Message-list construction for the tool-calling loop.
 *
 * The OpenAI wire format has one hard structural rule:
 *
 *     assistant(tool_calls=[a, b])  ->  tool(tool_call_id=a), tool(tool_call_id=b)
 *
 * Nothing may sit between them. Breaking it produces a 400 far away from the
 * cause:
 *
 *   "An assistant message with 'tool_calls' must be followed by tool messages
 *    responding to each 'tool_call_id'. (insufficient tool messages following
 *    tool_calls message)"
 *
 * That is exactly what happened when the screenshot was spliced in as a user
 * message BEFORE the tool results. The ordering lives here so it can be asserted
 * in tests instead of discovered on a phone.
 */
object ToolTurn {

    /**
     * Append one assistant tool-calling round.
     *
     * @param attachments optional multimodal content (the `look()` frame). It is
     *   deliberately placed AFTER the tool results: it is a new user turn, and
     *   inserting it earlier breaks the tool_calls/tool adjacency.
     */
    fun append(
        msgs: MutableList<ChatMessage>,
        aiMsg: AiMessage,
        results: List<ToolExecutionResultMessage>,
        attachments: List<Content> = emptyList(),
    ) {
        msgs.add(aiMsg)
        msgs.addAll(results)                     // must come first, and in order
        if (attachments.isNotEmpty()) {
            msgs.add(UserMessage.from(attachments))
        }
    }

    /**
     * @return a description of the first ordering violation, or null when the
     *         conversation is safe to send.
     */
    fun validate(messages: List<ChatMessage>): String? {
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            if (m is AiMessage) {
                val wanted = m.toolExecutionRequests().orEmpty().map { it.id() }
                if (wanted.isNotEmpty()) {
                    for ((k, id) in wanted.withIndex()) {
                        val at = i + 1 + k
                        val next = messages.getOrNull(at)
                        if (next !is ToolExecutionResultMessage) {
                            val what = next?.let { it::class.simpleName } ?: "end of conversation"
                            return "index $i: assistant asked for ${wanted.size} tool call(s); " +
                                "index $at must be a tool message but is $what"
                        }
                        if (next.id() != id) {
                            return "index $at: tool message answers '${next.id()}' " +
                                "but tool_call_id '$id' was requested"
                        }
                    }
                    i += 1 + wanted.size
                    continue
                }
            }
            i++
        }
        return null
    }
}
