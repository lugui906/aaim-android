package com.chinai3.android.fs

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 长期记忆 — a flat, dated list of one-line entries in a markdown file.
 *
 * Modelled on the opencode memory plugin: the file IS the memory, it is humanly
 * readable and editable, and the agent maintains it with remember/forget tools
 * rather than some background summariser deciding what matters.
 *
 *     # Memory（Aaim 长期记忆）
 *
 *     - [2026-10-15] 用户偏好用系统通知而不是弹窗
 *     - [2026-10-15] [习惯] 习惯用中文回复
 *
 * A leading `[标签]` is optional and only exists so the settings panel can group
 * entries the way its layout expects; untagged entries are still shown, under
 * 备注. Nothing is ever hidden just because it lacks a tag.
 */
class MemoryStore(dir: File, fileName: String = "memory.md") {

    val file = File(dir, fileName)

    /** Optional grouping tags, in the order the panel renders them. */
    enum class Bucket { HABIT, PROFESSION, APP, NOTE }

    @Volatile
    var lastError: String? = null
        private set

    @Synchronized
    fun raw(): String = runCatching {
        if (file.isFile) file.readText().trim() else ""
    }.getOrElse {
        lastError = "${it.javaClass.simpleName}: ${it.message}"
        ""
    }

    /** The bullet entries, without the leading "- ". */
    @Synchronized
    fun entries(): List<String> = parseEntries(raw())

    /** 最近预算内的记忆，供系统提示和工具读取；永远优先返回最新条目。 */
    @Synchronized
    fun promptEntries(maxChars: Int = MAX_CHARS): List<String> {
        val all = entries().map { clean(it) }
        val out = ArrayList<String>()
        var used = 0
        for (e in all.asReversed()) {
            if (used + e.length + 3 > maxChars && out.isNotEmpty()) break
            out.add(e)
            used += e.length + 3
        }
        return out.asReversed()
    }

    /** 判断一条记忆是不是用户的长期硬性要求，而不只是项目背景。 */
    private fun isRequirement(e: String): Boolean =
        REQUIREMENT_HINTS.any { e.contains(it) }

    /** 从旧到新的顺序取最近的条目，超出预算就停。 */
    private fun takeRecent(list: List<String>, maxChars: Int): List<String> {
        if (maxChars <= 0) return emptyList()
        val picked = ArrayList<String>()
        var used = 0
        for (e in list.asReversed()) {
            if (used + e.length + 3 > maxChars && picked.isNotEmpty()) break
            picked.add(e)
            used += e.length + 3
        }
        return picked.asReversed()
    }

    /**
     * 把记忆拆成「用户长期要求」和「普通背景」。
     *
     * 模型容易把混在项目事实里的偏好当背景忽略；分开后要求单独成块、优先占预算。
     */
    @Synchronized
    fun promptSplit(maxChars: Int = MAX_CHARS): Pair<List<String>, List<String>> {
        val all = entries().map { clean(it) }
        if (all.isEmpty()) return Pair(emptyList(), emptyList())
        val req = all.filter { isRequirement(it) }
        val bg = all.filterNot { isRequirement(it) }
        val reqBudget = minOf(6_000, maxChars * 2 / 3)
        val pickedReq = takeRecent(req, reqBudget)
        val used = pickedReq.sumOf { it.length + 3 }
        val pickedBg = takeRecent(bg, (maxChars - used).coerceAtLeast(0))
        return Pair(pickedReq, pickedBg)
    }

    @Synchronized
    fun append(text: String): String {
        val parts = text.split('\n')
            .map { clean(it) }
            .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("```") }
            .take(3)
        if (parts.isEmpty()) return "内容不能为空。"
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val all = entries().toMutableList()
        parts.forEach { p ->
            val line = "[$today] $p"
            if (all.none { it.equals(line, ignoreCase = true) }) all.add(line)
        }
        write(all)
        return "已记住（当前 ${all.size} 条）。"
    }

    /** 给工具/设置页的最近内容，不返回整份超大文件。 */
    @Synchronized
    fun display(maxChars: Int = 8_000): String =
        promptEntries(maxChars).joinToString("\n") { "- $it" }

    /** Removes every entry containing [keyword] (case-insensitive). */
    @Synchronized
    fun remove(keyword: String): Int {
        val needle = keyword.trim().lowercase()
        if (needle.isEmpty()) return 0
        val all = entries()
        val remaining = all.filterNot { it.lowercase().contains(needle) }
        write(remaining)
        return all.size - remaining.size
    }

    /** Replaces the whole list — used by the panel's "整理记忆" action. */
    @Synchronized
    fun replaceAll(newEntries: List<String>) = write(newEntries)

    @Synchronized
    private fun write(lines: List<String>) {
        val compacted = compact(lines)
        runCatching {
            file.parentFile?.mkdirs()
            if (file.isFile && file.length() > 0) {
                runCatching { file.copyTo(File(file.parentFile, file.name + ".bak"), overwrite = true) }
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(render(compacted))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure {
            lastError = "${it.javaClass.simpleName}: ${it.message}"
            Log.w(TAG, "memory write failed", it)
        }
    }

    private fun clean(raw: String): String {
        var s = raw.trim().removePrefix("- ").removePrefix("* ").trim()
        s = s.replace(Regex("\\s+"), " ")
        if (s.length > MAX_ENTRY) s = s.take(MAX_ENTRY) + "…"
        return s
    }

    private fun compact(lines: List<String>): List<String> {
        val seen = HashSet<String>()
        val dedup = ArrayList<String>()
        lines.map { clean(it) }.forEach { e ->
            val k = e.lowercase(Locale.getDefault())
            if (k.isNotBlank() && seen.add(k)) dedup.add(e)
        }
        var out: List<String> = dedup
        if (out.size > MAX_ENTRIES) out = out.takeLast(MAX_ENTRIES)
        var total = out.sumOf { it.length + 3 }
        while (out.size > 1 && total > MAX_CHARS) {
            total -= out.first().length + 3
            out = out.drop(1)
        }
        return out
    }

    companion object {
        private val REQUIREMENT_HINTS = listOf(
            "要求", "必须", "不要", "禁止", "偏好", "习惯", "以后", "统一",
            "默认", "不能", "名字叫", "称呼", "别再", "不得", "优先", "自称",
        )
        private const val TAG = "MemoryStore"
        private const val MAX_ENTRY = 240
        private const val MAX_ENTRIES = 120
        // 每回合都随系统提示下发，压到 4000 字符以内，避免长记忆固定吃 token。
        private const val MAX_CHARS = 4_000
        const val HEADER = "# Memory（Aaim 长期记忆）"

        /** Mirrors the plugin's file shape so the file stays hand-editable. */
        fun render(entries: List<String>): String =
            (listOf(HEADER, "") + entries.map { if (it.startsWith("- ")) it else "- $it" } +
                listOf(""))
                .joinToString("\n")

        internal fun parseEntries(raw: String): List<String> =
            raw.split("\n")
                .map { it.trim() }
                .filter { it.startsWith("- ") }
                .map { it.removePrefix("- ").trim() }
                .filter { it.isNotEmpty() }

        /**
         * Splits an entry into (tag, body).
         *
         * The leading date marker the app writes — `[2026-10-15] …` — is NOT a
         * tag, and neither is anything else shaped like a date. Missing this made
         * every dated entry bucket by its date and display its whole text as the
         * "body", so an entry tagged [习惯] showed up under 备注.
         */
        internal fun splitTag(entry: String): Pair<String?, String> {
            val dateRe = Regex("""^\[(\d{4}-\d{1,2}-\d{1,2})]\s*""")
            val dateMatch = dateRe.find(entry)
            val datePrefix = dateMatch?.value.orEmpty()
            val rest = entry.removePrefix(datePrefix)

            val m = Regex("""^\[([^\]]{1,12})]\s*(.*)$""").find(rest)
                ?: return null to entry

            val tag = m.groupValues[1]
            // Anything date-shaped is a date, not a tag.
            if (Regex("""^\d{4}-\d{1,2}-\d{1,2}$""").matches(tag)) return null to entry
            // The body keeps the date: it is useful context in the panel.
            return tag to (datePrefix + m.groupValues[2])
        }

        /**
         * Which panel group an entry belongs to. Only the explicit tag decides —
         * guessing from keywords would silently file a note under "职业" because
         * it happened to contain the word 工作.
         */
        internal fun bucketOf(entry: String): Bucket = when (splitTag(entry).first) {
            "习惯", "偏好" -> Bucket.HABIT
            "职业" -> Bucket.PROFESSION
            "App", "app", "应用", "软件" -> Bucket.APP
            else -> Bucket.NOTE
        }

        /** The entry text without its tag, for display. */
        internal fun bodyOf(entry: String): String = splitTag(entry).second
    }
}
