package com.chinai3.android.agent

/**
 * Decides which images to attach to a turn.
 *
 * Two conflicting requirements:
 *  - the user must not lose a picture they sent earlier (a follow-up question
 *    about "this image" has to still work), and
 *  - one request cannot carry an unbounded pile of base64.
 *
 * So: collect every image path mentioned anywhere in the user turns, de-duplicate
 * by path (the same picture referenced three times is still one picture), and cap
 * at [max] — keeping the MOST RECENT, because a follow-up is nearly always about
 * the thing just sent.
 */
object AttachmentPlanner {

    /**
     * @param userTexts user messages, oldest first
     * @param exists    injectable so this is testable without touching disk
     * @param max       hard cap on how many images go into one request
     */
    fun plan(
        userTexts: List<String>,
        max: Int = 50,
        exists: (String) -> Boolean = { java.io.File(it).isFile },
    ): List<String> {
        if (max <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        // Walk newest-first so the cap keeps the latest images, then restore the
        // original order for stable request building.
        for (text in userTexts.asReversed()) {
            for (p in Attachments.imagePathsIn(text, exists).asReversed()) {
                if (seen.size >= max) break
                seen.add(p)
            }
            if (seen.size >= max) break
        }
        return seen.toList().asReversed()
    }
}
