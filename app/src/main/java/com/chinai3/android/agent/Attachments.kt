package com.chinai3.android.agent

import java.io.File

/**
 * Recovers attachments from a user message.
 *
 * app.js does not send attachments as structured data. It folds them into the
 * message text:
 *
 *     看看这张图
 *
 *     Screenshot_20261014_232024.jpg（/data/user/0/com.chinai3.android/files/uploads/Screenshot_20261014_232024.jpg）
 *
 * On the desktop that was enough because the engine opened the path itself. On
 * Android the path is inert text, so the vision model never saw the image and
 * "看图片" silently did nothing. Pull the paths back out here so /api/chat can
 * hand the pixels to the model as real multimodal content.
 */
object Attachments {

    /** app.js wraps the path in full-width parentheses. */
    private val PATH_IN_PARENS = Regex("（(/[^）\n]+)）")

    /** 用户也可能直接写绝对路径（拖入/粘贴/引用），不一定是附件括号。 */
    private val ABS_PATH = Regex(
        """(?:file://)?(/[^\s，。；、）)]+\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif))""",
        RegexOption.IGNORE_CASE,
    )

    private val IMAGE_EXTS =
        listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".heic", ".heif", ".avif")

    fun isImagePath(path: String): Boolean =
        IMAGE_EXTS.any { path.lowercase().endsWith(it) }

    /**
     * Every attachment path in the message (images AND documents).
     *
     * @param exists injectable so this stays unit-testable without touching disk.
     */
    fun pathsIn(
        text: String,
        exists: (String) -> Boolean = { File(it).isFile },
    ): List<String> =
        (PATH_IN_PARENS.findAll(text).map { it.groupValues[1] } +
            ABS_PATH.findAll(text).map { it.groupValues[1] })
            .filter { exists(it) }
            .distinct()
            .toList()

    /** Images only — kept for callers that just need the multimodal payload. */
    fun imagePathsIn(
        text: String,
        exists: (String) -> Boolean = { File(it).isFile },
    ): List<String> = pathsIn(text, exists).filter { isImagePath(it) }

    fun mimeOf(name: String): String? = when (
        name.substringAfterLast('.', "").lowercase()
    ) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "avif" -> "image/avif"
        else -> null
    }
}
