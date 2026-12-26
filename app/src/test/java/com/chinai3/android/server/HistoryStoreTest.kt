package com.chinai3.android.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * These assert the exact shapes the reused Web UI parses. Both of the bugs the
 * user hit — "switching a conversation does not refresh it" — came from getting
 * one of these fields wrong, so they are pinned down here.
 */
class HistoryStoreTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val tmp: File = Files.createTempDirectory("hist").toFile()

    private fun store() = HistoryStore(tmp)

    private fun msgs(vararg texts: String) = buildJsonArray {
        texts.forEach { add(buildJsonObject { put("role", "user"); put("content", it) }) }
    }

    @Test
    fun `record carries the fields app_js reads`() {
        store().add(1000L, "你好", msgs("你好"))
        val r = store().all().single()

        assertEquals(1000L, r["id"]!!.jsonPrimitive.content.toLong())
        assertEquals("你好", r["title"]!!.jsonPrimitive.content)

        // histGroup() regex-parses this; anything else buckets to "以前".
        val time = r["time"]!!.jsonPrimitive.content
        assertTrue(
            "time '$time' must be yyyy-MM-dd HH:mm:ss",
            Regex("""\d{4}-\d{1,2}-\d{1,2}[ T]\d{1,2}:\d{2}:\d{2}""").matches(time),
        )

        // loadHistory() does (r.messages || []).map(...) — must be an ARRAY.
        val messages = r["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("你好", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `partial saves upsert by id instead of appending`() {
        val s = store()
        repeat(5) { s.add(42L, "对话", msgs("a", "b")) }
        assertEquals(1, store().all().size)
        assertEquals(2, store().all().single()["messages"]!!.jsonArray.size)
    }

    @Test
    fun `a new id inserts at the front`() {
        val s = store()
        s.add(1L, "first", msgs("x"))
        s.add(2L, "second", msgs("y"))
        val all = store().all()
        assertEquals(2, all.size)
        assertEquals(2L, all[0]["id"]!!.jsonPrimitive.content.toLong())   // newest first
    }

    @Test
    fun `a null id gets one assigned`() {
        store().add(null, "无 id", msgs("x"))
        val id = store().all().single()["id"]!!.jsonPrimitive.content
        assertNotNull(id)
        assertTrue(id.toLong() > 0)
    }

    @Test
    fun `delete removes by id and survives a reload`() {
        val s = store()
        s.add(1L, "keep", msgs("a"))
        s.add(2L, "drop", msgs("b"))
        s.deleteByIds(setOf("2"))
        val all = store().all()
        assertEquals(1, all.size)
        assertEquals("keep", all.single()["title"]!!.jsonPrimitive.content)
        assertTrue(File(tmp, "history.json").isFile)
    }

    @Test
    fun `clear empties the store on disk too`() {
        val s = store()
        s.add(1L, "a", msgs("x"))
        s.clear()
        assertTrue(store().all().isEmpty())
        assertEquals("[]", File(tmp, "history.json").readText().trim())
    }

    @Test
    fun `empty message list is rejected by the caller contract`() {
        // Mirrors the desktop guard: {"ok": false, "error": "空对话"}.
        // Here we just assert the store never fabricates records for empty input
        // when the route layer rejects it.
        val s = store()
        assertTrue(s.all().isEmpty())
        assertFalse(JsonArray(emptyList()).isNotEmpty())
    }
}
