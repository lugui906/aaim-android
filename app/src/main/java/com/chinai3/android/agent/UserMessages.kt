package com.chinai3.android.agent

import dev.langchain4j.data.message.Content
import dev.langchain4j.data.message.TextContent
import dev.langchain4j.data.message.UserMessage

/**
 * Builds a user message that carries BOTH the text and the image parts.
 *
 * This exists because `UserMessage.from(text, *images)` looks like exactly that
 * and is not: its first parameter is the message **name**, not a content block
 * (`UserMessage(String name, Content... contents)`). The text was stored as the
 * name and dropped from `contents`, so the moment a picture was attached the
 * model received the image and *nothing else* — the question silently vanished.
 * That is why "图片和文字一起发" looked like "只有图片".
 *
 * The only correct way is to build the content list explicitly, with the text
 * as its own [TextContent] before the images.
 */
internal fun userMessageWithParts(text: String, parts: List<Content>): UserMessage {
    if (parts.isEmpty()) return UserMessage.from(text)
    val contents = ArrayList<Content>(parts.size + 1)
    if (text.isNotBlank()) contents.add(TextContent.from(text))
    contents.addAll(parts)
    return UserMessage.from(contents as List<Content>)
}
