package com.chinai3.android.server

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Conversation history, persisted in app-private storage.
 *
 * 与桌面版 v2 保持一致（参考 OpenCode 的 session/message 分离 + 稳定 id）：
 *  - `history/index.json` 只放摘要/顺序，体积很小；
 *  - `history/sessions/<id>.json` 每个会话一个文件，保存时只改当前会话；
 *  - 每条消息有稳定 `mid`，服务端按 mid 合并；迟到的旧快照只补全不覆盖，
 *    删除消息必须由前端显式传 `deleted_mids`；
 *  - 每会话 rev 只增不减，重试保存是幂等的；
 *  - 首次启动自动把旧 `history.json` 迁进来并保留 `.v1.bak` 备份。
 *
 * 对 Web UI 的契约保持不变：
 *     { id: Long, title: String, time: "yyyy-MM-dd HH:mm:ss", rev, messages: [ {mid, role, content, ...} ] }
 */
class HistoryStore(dir: File) {

    data class AddResult(
        val id: Long,
        val rev: Long,
        val created: Boolean,
        val changed: Boolean,
    )

    private val root = File(dir, "history")
    private val sessions = File(root, "sessions")
    private val indexFile = File(root, "index.json")
    private val legacyFile = File(dir, "history.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val idSeq = AtomicLong(0)
    private val tmpSeq = AtomicLong(0)
    private var indexCache: JsonArray? = null
    private var indexStamp: Pair<Long, Long>? = null

    init {
        runCatching { sessions.mkdirs() }
        synchronized(lock) {
            runCatching { migrateLegacyLocked() }
                .onFailure { Log.w(TAG, "legacy history migration failed", it) }
            runCatching { reconcileIndexLocked() }
                .onFailure { Log.w(TAG, "history index reconcile failed", it) }
        }
    }

    private fun writeTextAtomic(f: File, text: String) {
        val parent = f.parentFile ?: File(".")
        parent.mkdirs()
        val tmp = File(parent, ".${f.name}.${java.util.UUID.randomUUID()}.${tmpSeq.incrementAndGet()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(), f.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                try {
                    Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Throwable) {
                    f.writeText(text, Charsets.UTF_8)
                }
            }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    private fun existsFile(f: File): Boolean = f.isFile

    private fun sessionFile(id: String): File = File(sessions, "$id.json")

    private fun readObject(f: File): JsonObject? = runCatching {
        json.parseToJsonElement(f.readText()) as? JsonObject
    }.getOrNull()

    private fun midOf(o: JsonObject): String =
        o["mid"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

    private fun newMid(): String =
        "m_" + java.util.UUID.randomUUID().toString().replace("-", "").take(22)

    private fun withMids(input: JsonArray): JsonArray {
        val out = ArrayList<JsonElement>(input.size)
        input.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val mid = midOf(o).ifBlank { newMid() }
            val m = LinkedHashMap<String, JsonElement>()
            m["mid"] = JsonPrimitive(mid)
            o.forEach { (k, v) -> if (k != "mid") m[k] = v }
            out.add(JsonObject(m))
        }
        return JsonArray(out)
    }

    private fun normalizeIncoming(incoming: JsonArray, oldMsgs: JsonArray): JsonArray {
        val old = oldMsgs.mapNotNull { it as? JsonObject }
        val usedOld = BooleanArray(old.size)
        val seen = HashSet<String>()
        val out = ArrayList<JsonElement>()
        var prevAssistant = ""
        incoming.forEachIndexed { idx, el ->
            val o = el as? JsonObject ?: return@forEachIndexed
            val role = o["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (role == "assistant" && content.isNotBlank() && content == prevAssistant) return@forEachIndexed
            if (role == "assistant") prevAssistant = content else prevAssistant = ""
            var mid = midOf(o)
            if (mid.isBlank()) {
                fun matches(oi: Int): Boolean {
                    if (oi < 0 || oi >= old.size || usedOld[oi]) return false
                    val om = old[oi]
                    if (om["role"]?.jsonPrimitive?.contentOrNull != role) return false
                    val oc = om["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    return if (role == "assistant") {
                        oc == content || oc.startsWith(content) || content.startsWith(oc)
                    } else {
                        oc == content
                    }
                }
                var match = if (idx < old.size && matches(idx)) idx else -1
                if (match < 0) {
                    for (oi in old.indices) {
                        if (matches(oi)) { match = oi; break }
                    }
                }
                if (match >= 0) {
                    usedOld[match] = true
                    mid = midOf(old[match]).ifBlank { newMid() }
                } else {
                    mid = newMid()
                }
            }
            if (!seen.add(mid)) return@forEachIndexed
            val m = LinkedHashMap<String, JsonElement>()
            m["mid"] = JsonPrimitive(mid)
            o.forEach { (k, v) -> if (k != "mid") m[k] = v }
            out.add(JsonObject(m))
        }
        return JsonArray(out)
    }

    private fun messageRank(o: JsonObject): Triple<Int, Int, Int> {
        val contentLen = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty().length
        val segsLen = (o["segs"] as? JsonArray)?.toString()?.length ?: 0
        val usageRank = if (o["usage"] is JsonObject) 1 else 0
        return Triple(contentLen, segsLen, usageRank)
    }

    private fun chooseMessage(old: JsonObject, incoming: JsonObject): JsonObject {
        val a = messageRank(old)
        val b = messageRank(incoming)
        return if (b.first > a.first ||
            (b.first == a.first && b.second > a.second) ||
            (b.first == a.first && b.second == a.second && b.third >= a.third)
        ) incoming else old
    }

    private fun mergeMessages(
        existing: JsonArray,
        incoming: JsonArray,
        deletedMids: Set<String>,
    ): JsonArray {
        val base = LinkedHashMap<String, JsonObject>()
        existing.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val mid = midOf(o)
            if (mid.isNotBlank() && mid !in deletedMids) base[mid] = o
        }
        incoming.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val mid = midOf(o)
            if (mid.isBlank() || mid in deletedMids) return@forEach
            val prior = base[mid]
            base[mid] = if (prior == null) o else chooseMessage(prior, o)
        }
        return JsonArray(base.values.toList())
    }

    private fun isPinned(o: JsonObject?): Boolean {
        if (o == null) return false
        val p = o["pinned"] ?: return false
        return p.jsonPrimitive.booleanOrNull ?: (p.jsonPrimitive.contentOrNull == "true")
    }

    private fun summaryOf(rec: JsonObject, file: File? = null): JsonObject = buildJsonObject {
        put("id", rec["id"] ?: JsonPrimitive(0L))
        put("title", rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
        put("time", rec["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
        put("count", (rec["messages"] as? JsonArray)?.size ?: 0)
        if (isPinned(rec)) put("pinned", true)
        if (file != null) {
            put("_mtime", file.lastModified())
            put("_size", file.length())
        }
    }

    private fun publicSummary(o: JsonObject) = JsonObject(o.filterKeys { !it.startsWith("_") })

    private fun loadSessionLocked(id: String): JsonObject? = readObject(sessionFile(id))

    private fun writeSessionLocked(rec: JsonObject): File {
        val id = rec["id"]?.jsonPrimitive?.contentOrNull ?: error("session missing id")
        sessions.mkdirs()
        val f = sessionFile(id)
        writeTextAtomic(f, rec.toString())
        return f
    }

    private fun readIndexRaw(f: File): JsonArray = runCatching {
        json.parseToJsonElement(f.readText()) as? JsonArray
    }.getOrNull() ?: JsonArray(emptyList())

    private fun indexEntriesLocked(): JsonArray {
        val stamp = indexFile.lastModified() to indexFile.length()
        val hit = indexCache
        if (hit != null && indexStamp == stamp) return hit
        val arr = if (indexFile.isFile) readIndexRaw(indexFile) else JsonArray(emptyList())
        indexCache = arr
        indexStamp = stamp
        return arr
    }

    private fun writeIndexLocked(arr: JsonArray) {
        root.mkdirs()
        writeTextAtomic(indexFile, arr.toString())
        indexCache = arr
        indexStamp = indexFile.lastModified() to indexFile.length()
    }

    private fun idKeyOf(o: JsonObject): String? {
        val p = o["id"] ?: return null
        val long = p.jsonPrimitive.longOrNull ?: p.jsonPrimitive.contentOrNull?.trim()?.toLongOrNull()
        return (long ?: return p.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() })?.toString()
    }

    private fun canonId(raw: String?): String? {
        if (raw == null) return null
        val s = raw.trim()
        if (s.isEmpty()) return null
        return (s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong())?.toString() ?: s
    }

    private fun nextIdLocked(taken: Set<String>): String {
        while (true) {
            val n = idSeq.incrementAndGet()
            val id = System.currentTimeMillis() * 1000L + (n % 1000L)
            val s = id.toString()
            if (s !in taken && !existsFile(sessionFile(s))) return s
        }
    }

    private fun migrateLegacyLocked() {
        if (indexFile.isFile || !legacyFile.isFile) return
        val arr = runCatching {
            json.parseToJsonElement(legacyFile.readText()) as? JsonArray
        }.getOrNull() ?: return
        val taken = HashSet<String>()
        val records = ArrayList<JsonObject>()
        for (el in arr) {
            val o = el as? JsonObject ?: continue
            var id = idKeyOf(o)
            if (id == null || id in taken) id = nextIdLocked(taken)
            taken.add(id)
            val idLong = id.toLongOrNull() ?: System.currentTimeMillis()
            val msgs = withMids(o["messages"] as? JsonArray ?: JsonArray(emptyList()))
            val m = LinkedHashMap<String, JsonElement>()
            m["id"] = JsonPrimitive(idLong)
            m["title"] = JsonPrimitive(o["title"]?.jsonPrimitive?.contentOrNull ?: "对话")
            m["time"] = JsonPrimitive(o["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
            m["rev"] = JsonPrimitive(1L)
            if (isPinned(o)) m["pinned"] = JsonPrimitive(true)
            m["messages"] = msgs
            records.add(JsonObject(m))
        }
        val kept = ArrayList<JsonObject>()
        val fingerprintIndex = HashMap<String, Int>()
        for (rec in records) {
            val cleanMsgs = JsonArray(((rec["messages"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { el ->
                (el as? JsonObject)?.let { oo -> JsonObject(oo.filterKeys { k -> k != "mid" }) }
            })
            val fp = (rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty()) + "\u0000" + cleanMsgs.toString()
            val prior = fingerprintIndex[fp]
            if (prior != null) {
                if (isPinned(rec) && !isPinned(kept[prior])) {
                    val mm = kept[prior].toMutableMap()
                    mm["pinned"] = JsonPrimitive(true)
                    kept[prior] = JsonObject(mm)
                }
                continue
            }
            fingerprintIndex[fp] = kept.size
            kept.add(rec)
        }
        val summaries = ArrayList<JsonObject>()
        for (rec in kept.take(MAX)) {
            val f = writeSessionLocked(rec)
            summaries.add(summaryOf(rec, f))
        }
        writeIndexLocked(JsonArray(summaries))
        runCatching {
            Files.move(
                legacyFile.toPath(), File(root.parentFile, "history.json.v1.bak").toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun reconcileIndexLocked() {
        sessions.mkdirs()
        val old = if (indexFile.isFile) readIndexRaw(indexFile) else JsonArray(emptyList())
        val byId = LinkedHashMap<String, JsonObject>()
        var changed = !indexFile.isFile
        for (el in old) {
            val o = el as? JsonObject ?: continue
            val id = idKeyOf(o) ?: continue
            if (id in byId) { changed = true; continue }
            val f = sessionFile(id)
            if (!f.isFile) { changed = true; continue }
            val mtime = o["_mtime"]?.jsonPrimitive?.longOrNull
            val size = o["_size"]?.jsonPrimitive?.longOrNull
            if (mtime == f.lastModified() && size == f.length()) {
                byId[id] = o
            } else {
                val rec = loadSessionLocked(id)
                if (rec == null) { changed = true; continue }
                byId[id] = summaryOf(rec, f)
                changed = true
            }
        }
        val missing = (sessions.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { f -> canonId(f.name.removeSuffix(".json"))?.let { it to f } }
            .filter { it.first !in byId }
            .sortedByDescending { it.second.lastModified() }
        val rebuilt = ArrayList<JsonObject>(byId.values)
        for ((id, f) in missing) {
            val rec = loadSessionLocked(id) ?: continue
            rebuilt.add(0, summaryOf(rec, f))
            changed = true
        }
        val trimmed = if (rebuilt.size > MAX) {
            rebuilt.drop(MAX).forEach { dropped ->
                idKeyOf(dropped)?.let { runCatching { sessionFile(it).delete() } }
            }
            rebuilt.take(MAX)
        } else rebuilt
        if (changed || trimmed.size != old.size) writeIndexLocked(JsonArray(trimmed))
    }

    /** 兼容旧调用：返回是否更新了已有记录。 */
    fun add(id: Long?, title: String, messages: JsonElement): Boolean =
        addDetailed(id, title, messages, null, emptySet()).created.not()

    fun addDetailed(
        id: Long?,
        title: String,
        messages: JsonElement,
        baseRev: Long?,
        deletedMids: Set<String>,
    ): AddResult = synchronized(lock) {
        addDetailedLocked(id, title, messages, baseRev, deletedMids)
    }

    private fun addDetailedLocked(
        id: Long?,
        title: String,
        messages: JsonElement,
        baseRev: Long?,
        deletedMids: Set<String>,
    ): AddResult {
        val idStr = id?.toString()
        val existing = idStr?.let { loadSessionLocked(it) }
        val realId = idStr ?: nextIdLocked(
            indexEntriesLocked().mapNotNull { idKeyOf(it.jsonObject) }.toSet()
        )
        val realLong = realId.toLongOrNull() ?: System.currentTimeMillis()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val oldRaw = (existing?.get("messages") as? JsonArray) ?: JsonArray(emptyList())
        val oldMsgs = withMids(oldRaw)
        val oldDeleted = ((existing?.get("deleted_mids") as? JsonArray) ?: JsonArray(emptyList()))
            .mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { x -> x.isNotEmpty() } }
            .toMutableSet()
        val tombstones = oldDeleted + deletedMids
        val deletedChanged = tombstones != oldDeleted
        val incoming = normalizeIncoming(messages as? JsonArray ?: JsonArray(emptyList()), oldMsgs)
        val merged = mergeMessages(oldMsgs, incoming, tombstones)
        val oldTitle = existing?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty()
        val titleLocked = existing?.get("title_locked")?.jsonPrimitive?.booleanOrNull == true
        val incomingTitle = title.trim()
        // 已经通过重命名接口定稿的标题，不允许迟到的旧消息快照覆盖。
        val effectiveTitle = when {
            titleLocked && oldTitle.isNotBlank() -> oldTitle
            incomingTitle.isBlank() || incomingTitle == "对话" || incomingTitle == "新对话" ->
                oldTitle.ifBlank { incomingTitle.ifBlank { "对话" } }
            else -> incomingTitle
        }
        val oldRev = existing?.get("rev")?.jsonPrimitive?.longOrNull ?: 0L
        val changed = existing == null ||
            oldMsgs.toString() != merged.toString() ||
            oldTitle != effectiveTitle ||
            deletedChanged
        if (existing != null && !changed) {
            return AddResult(realLong, oldRev, created = false, changed = false)
        }
        val newRev = if (existing == null) 1L else oldRev + 1L
        val m = LinkedHashMap<String, JsonElement>()
        existing?.forEach { (k, v) -> if (k !in setOf("id", "title", "time", "rev", "messages")) m[k] = v }
        m["id"] = JsonPrimitive(realLong)
        m["title"] = JsonPrimitive(effectiveTitle.take(40))
        m["time"] = JsonPrimitive(now)
        m["rev"] = JsonPrimitive(newRev)
        m["messages"] = merged
        if (tombstones.isNotEmpty()) {
            m["deleted_mids"] = JsonArray(tombstones.map { JsonPrimitive(it) })
        } else {
            m.remove("deleted_mids")
        }
        val rec = JsonObject(m)
        val f = writeSessionLocked(rec)
        val list = indexEntriesLocked().toMutableList()
        val i = list.indexOfFirst { idKeyOf(it.jsonObject) == realId }
        if (i >= 0) list.removeAt(i)
        list.add(0, summaryOf(rec, f))
        while (list.size > MAX) {
            val dropped = list.removeAt(list.size - 1)
            idKeyOf(dropped.jsonObject)?.let { did ->
                runCatching { sessionFile(did).delete() }
            }
        }
        writeIndexLocked(JsonArray(list))
        return AddResult(realLong, newRev, created = existing == null, changed = true)
    }

    fun all(): List<JsonObject> = synchronized(lock) {
        indexEntriesLocked().mapNotNull { el ->
            idKeyOf(el.jsonObject)?.let { loadSessionLocked(it) }
        }
    }

    fun recent(limit: Int = 6): List<JsonObject> = synchronized(lock) {
        indexEntriesLocked().take(limit.coerceAtLeast(0)).mapNotNull { el ->
            idKeyOf(el.jsonObject)?.let { loadSessionLocked(it) }
        }
    }

    fun summary(q: String = ""): JsonArray = synchronized(lock) {
        val kw = q.trim().lowercase()
        val entries = indexEntriesLocked()
        val rows = ArrayList<JsonObject>()
        entries.forEach { el ->
            val e = el as? JsonObject ?: return@forEach
            val id = idKeyOf(e) ?: return@forEach
            val title = e["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (kw.isEmpty()) {
                rows.add(publicSummary(e))
                return@forEach
            }
            var hit = title.lowercase().contains(kw)
            var count = e["count"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0
            if (!hit) {
                val rec = loadSessionLocked(id) ?: return@forEach
                val msgs = rec["messages"] as? JsonArray ?: JsonArray(emptyList())
                count = msgs.size
                hit = msgs.any { m ->
                    (m as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                        .lowercase().contains(kw)
                }
            }
            if (!hit) return@forEach
            rows.add(buildJsonObject {
                put("id", e["id"] ?: JsonPrimitive(0L))
                put("title", title)
                put("time", e["time"] ?: JsonPrimitive(""))
                put("count", count)
                if (isPinned(e)) put("pinned", true)
            })
        }
        val pinned = rows.filter { isPinned(it) }
        val rest = rows.filter { !isPinned(it) }
        JsonArray(pinned + rest)
    }

    fun search(q: String, limit: Int = 120): JsonArray = synchronized(lock) {
        val kw = q.trim().lowercase()
        if (kw.isEmpty()) return@synchronized JsonArray(emptyList())
        val hits = ArrayList<JsonObject>()
        outer@ for (el in indexEntriesLocked()) {
            val e = el as? JsonObject ?: continue
            val id = idKeyOf(e) ?: continue
            val rec = loadSessionLocked(id) ?: continue
            val title = rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val time = rec["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val msgs = rec["messages"] as? JsonArray ?: continue
            for ((idx, m) in msgs.withIndex()) {
                val mo = m as? JsonObject ?: continue
                val c = mo["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (!c.lowercase().contains(kw)) continue
                hits.add(buildJsonObject {
                    put("id", rec["id"] ?: JsonPrimitive(id.toLongOrNull() ?: 0L))
                    put("title", title)
                    put("time", time)
                    put("index", idx)
                    put("role", mo["role"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("content", c.take(600))
                })
                if (hits.size >= limit) break@outer
            }
        }
        JsonArray(hits)
    }

    fun find(id: String): JsonObject? = synchronized(lock) {
        canonId(id)?.let { loadSessionLocked(it) }
    }

    fun rename(id: String, title: String): Boolean = synchronized(lock) {
        val key = canonId(id) ?: return@synchronized false
        val rec = loadSessionLocked(key) ?: return@synchronized false
        val m = rec.toMutableMap()
        m["title"] = JsonPrimitive(title.trim().take(40).ifBlank { "对话" })
        m["title_locked"] = JsonPrimitive(true)
        m["rev"] = JsonPrimitive((rec["rev"]?.jsonPrimitive?.longOrNull ?: 0L) + 1L)
        val updated = JsonObject(m)
        val f = writeSessionLocked(updated)
        val list = indexEntriesLocked().toMutableList()
        val i = list.indexOfFirst { idKeyOf(it.jsonObject) == key }
        if (i >= 0) list[i] = summaryOf(updated, f) else list.add(0, summaryOf(updated, f))
        writeIndexLocked(JsonArray(list))
        true
    }

    fun setPinned(id: String, pinned: Boolean): Boolean = synchronized(lock) {
        val key = canonId(id) ?: return@synchronized false
        val rec = loadSessionLocked(key) ?: return@synchronized false
        val m = rec.toMutableMap()
        if (pinned) m["pinned"] = JsonPrimitive(true) else m.remove("pinned")
        m["rev"] = JsonPrimitive((rec["rev"]?.jsonPrimitive?.longOrNull ?: 0L) + 1L)
        val updated = JsonObject(m)
        val f = writeSessionLocked(updated)
        val list = indexEntriesLocked().toMutableList()
        val i = list.indexOfFirst { idKeyOf(it.jsonObject) == key }
        if (i >= 0) list[i] = summaryOf(updated, f) else list.add(0, summaryOf(updated, f))
        writeIndexLocked(JsonArray(list))
        true
    }

    fun deleteById(id: String) = deleteByIds(setOf(id))

    fun deleteByIds(ids: Set<String>) {
        val keys = ids.mapNotNull { canonId(it) }.toSet()
        if (keys.isEmpty()) return
        synchronized(lock) {
            keys.forEach { id ->
                runCatching { sessionFile(id).delete() }
            }
            val list = indexEntriesLocked().filterNot { idKeyOf(it.jsonObject) in keys }
            writeIndexLocked(JsonArray(list))
        }
    }

    fun clear() {
        synchronized(lock) {
            sessions.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach {
                runCatching { it.delete() }
            }
            writeIndexLocked(JsonArray(emptyList()))
        }
    }

    private companion object {
        const val TAG = "HistoryStore"
        const val MAX = 200
    }
}
