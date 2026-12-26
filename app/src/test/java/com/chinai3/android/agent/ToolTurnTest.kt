package com.chinai3.android.agent

import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ChatMessage
import dev.langchain4j.data.message.ImageContent
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.TextContent
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.UserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider rejects the WHOLE request when an assistant tool_calls message is
 * not immediately followed by a tool message per tool_call_id:
 *
 *   "An assistant message with 'tool_calls' must be followed by tool messages
 *    responding to each 'tool_call_id'. (insufficient tool messages following
 *    tool_calls message)"
 *
 * That is what a misplaced screenshot caused. These tests make the rule explicit.
 */
class ToolTurnTest {

    private fun req(id: String, name: String = "look") =
        ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build()

    private fun result(id: String, name: String = "look") =
        ToolExecutionResultMessage.from(req(id, name), "ok")

    private fun ai(vararg ids: String) =
        AiMessage.from(ids.map { req(it) })

    private val shot = listOf(
        TextContent.from("屏幕图像"),
        ImageContent.from("aGVsbG8=", "image/jpeg"),
    )

    // ------------------------------------------------------------------ append

    @Test
    fun `append adds the assistant message exactly once`() {
        // The on-device failure was: the loop added aiMsg, then ToolTurn.append
        // added it AGAIN, so two assistant messages sat in a row and the tool
        // result came after a second assistant message.
        val msgs = ArrayList<ChatMessage>()
        ToolTurn.append(msgs, ai("a"), listOf(result("a")))

        assertEquals("aiIdx + tool result", 2, msgs.size)
        assertTrue(msgs[0] is AiMessage)
        assertTrue(msgs[1] is ToolExecutionResultMessage)
        assertNull(ToolTurn.validate(msgs))
    }

    @Test
    fun `the duplicate-assistant-message regression is caught by validate`() {
        val broken = ArrayList<ChatMessage>()
        broken.add(ai("a"))                 // caller added it...
        ToolTurn.append(broken, ai("a"), listOf(result("a")))   // ...and append did too
        val problem = ToolTurn.validate(broken)
        assertNotNull("two assistant messages in a row must be rejected", problem)
        assertTrue("message was: $problem", problem!!.contains("AiMessage"))
    }

    @Test
    fun `append with no tool calls is just the assistant message`() {
        val msgs = ArrayList<ChatMessage>()
        ToolTurn.append(msgs, AiMessage.from("最终回答"), emptyList())
        assertEquals(1, msgs.size)
        assertTrue(msgs[0] is AiMessage)
        assertNull(ToolTurn.validate(msgs))
    }

    @Test
    fun `tool results immediately follow the assistant message`() {
        val msgs = ArrayList<ChatMessage>()
        msgs.add(SystemMessage.from("sys"))
        msgs.add(UserMessage.from("打开微信"))

        ToolTurn.append(msgs, ai("a"), listOf(result("a")), shot)

        assertTrue(msgs[1] is UserMessage)
        assertTrue(msgs[2] is AiMessage)
        assertTrue("tool result must be third", msgs[3] is ToolExecutionResultMessage)
        assertTrue("screenshot comes last", msgs[4] is UserMessage)
        assertNull(ToolTurn.validate(msgs))
    }

    @Test
    fun `a screenshot must never sit between tool_calls and tool results`() {
        // This is the exact regression: the old code added UserMessage first.
        val broken = ArrayList<ChatMessage>()
        broken.add(ai("a"))
        broken.add(UserMessage.from(shot))          // <- wrong position
        broken.add(result("a"))

        val problem = ToolTurn.validate(broken)
        assertNotNull("validator must catch the interleaving", problem)
        assertTrue(problem!!.contains("UserMessage"))
    }

    @Test
    fun `parallel tool calls each get a result in order`() {
        val msgs = ArrayList<ChatMessage>()
        ToolTurn.append(
            msgs, ai("a", "b", "c"),
            listOf(result("a"), result("b"), result("c")),
        )
        assertNull(ToolTurn.validate(msgs))
        assertEquals(4, msgs.size)
    }

    @Test
    fun `a missing result for one of several calls is rejected`() {
        val msgs = ArrayList<ChatMessage>()
        msgs.add(ai("a", "b"))
        msgs.add(result("a"))
        // no result for "b"
        val problem = ToolTurn.validate(msgs)
        assertNotNull(problem)
        assertTrue(problem!!.contains("tool message") || problem.contains("end of conversation"))
    }

    @Test
    fun `mismatched tool_call_id is rejected`() {
        val msgs = ArrayList<ChatMessage>()
        msgs.add(ai("a"))
        msgs.add(result("WRONG"))
        val problem = ToolTurn.validate(msgs)
        assertNotNull(problem)
        assertTrue("message was: $problem", problem!!.contains("tool_call_id"))
    }

    // ---------------------------------------------------------------- validate

    @Test
    fun `a plain conversation is valid`() {
        val msgs = listOf(
            SystemMessage.from("sys"),
            UserMessage.from("你好"),
            AiMessage.from("你好，有什么可以帮你？"),
            UserMessage.from("谢谢"),
        )
        assertNull(ToolTurn.validate(msgs))
    }

    @Test
    fun `text alongside tool calls still requires the tool messages`() {
        // A model may emit reasoning text AND tool calls in one message.
        val msgs = ArrayList<ChatMessage>()
        msgs.add(AiMessage.from("我先看一下屏幕。", listOf(req("x"))))
        msgs.add(result("x"))
        assertNull(ToolTurn.validate(msgs))
    }

    @Test
    fun `two consecutive tool rounds both validate`() {
        val msgs = ArrayList<ChatMessage>()
        ToolTurn.append(msgs, ai("a"), listOf(result("a")))
        ToolTurn.append(msgs, ai("b"), listOf(result("b")), shot)
        assertNull(ToolTurn.validate(msgs))
    }

    @Test
    fun `empty conversation is valid`() {
        assertNull(ToolTurn.validate(emptyList()))
    }
}
