package com.chinai3.android.agent

/**
 * Decides how a round of tool calls is scheduled.
 *
 * Only tools that merely READ state may run concurrently. Anything that touches
 * the screen, changes a file, or writes memory stays strictly ordered: its effect
 * depends on everything before it, and running two taps "in parallel" would just
 * race for the same input queue.
 *
 * The plan is a list of steps, where each step is either one index (run alone)
 * or several indices (run together). Flattening a plan always yields 0..n-1 in
 * order, which is what keeps the assistant(tool_calls) -> tool adjacency and the
 * positional stream the UI parses intact.
 */
object ToolScheduler {

    /**
     * Read-only AND memory-light.
     *
     * `readFile` is deliberately NOT here: reading an image decodes a
     * full-resolution bitmap (a 2200x1440 screenshot is 12 MB as ARGB) plus a
     * base64 copy. Three of those in one round is an out-of-memory crash, so
     * file reads are strictly ordered. Screen/UI calls were never parallel for
     * the same reason — they touch device state.
     */
    val PARALLEL_SAFE: Set<String> = setOf(
        "webSearch", "fetchUrl", "imageSearch",
        "listDir", "deviceInfo", "listApps",
        "clipboardGet", "memories",
    )

    /**
     * @param names tool names in the order the model asked for them
     * @return ordered groups of indices; each group runs concurrently
     */
    fun plan(names: List<String>): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        var i = 0
        while (i < names.size) {
            if (names[i] !in PARALLEL_SAFE) {
                out.add(listOf(i))
                i++
                continue
            }
            var j = i
            while (j < names.size && names[j] in PARALLEL_SAFE) j++
            out.add((i until j).toList())
            i = j
        }
        return out
    }

    /** True when [plan] covers every index exactly once, in order. */
    fun isOrderPreserving(plan: List<List<Int>>, size: Int): Boolean {
        val flat = plan.flatten()
        return flat.size == size && flat == (0 until size).toList()
    }
}
