package com.chinai3.android.agent

import dev.langchain4j.data.message.ImageContent
import dev.langchain4j.data.message.TextContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression: attaching an image used to silently drop the question.
 *
 * `UserMessage.from(text, *images)` binds text to the message NAME, not to the
 * contents, so the model only ever got the picture.
 */
class UserMessagesTest {

    private fun image() = ImageContent.from("AAAA", "image/png")

    @Test
    fun `text survives next to an image`() {
        val msg = userMessageWithParts("这张图里写了什么？", listOf(image()))

        assertEquals(2, msg.contents().size)
        assertTrue("first content must be the text", msg.contents()[0] is TextContent)
        assertEquals("这张图里写了什么？", (msg.contents()[0] as TextContent).text())
        assertTrue("image must still be there", msg.contents()[1] is ImageContent)
    }

    @Test
    fun `text-only messages are unchanged`() {
        val msg = userMessageWithParts("你好", emptyList())
        assertEquals(1, msg.contents().size)
        assertEquals("你好", msg.singleText())
    }

    @Test
    fun `an image with no text does not add an empty text block`() {
        val msg = userMessageWithParts("   ", listOf(image()))
        assertEquals(1, msg.contents().size)
        assertTrue(msg.contents()[0] is ImageContent)
    }

    @Test
    fun `text comes before the image, not after`() {
        // Order matters to vision models: instructions should be read first.
        val msg = userMessageWithParts("描述它", listOf(image()))
        assertTrue(msg.contents().first() is TextContent)
    }
}
