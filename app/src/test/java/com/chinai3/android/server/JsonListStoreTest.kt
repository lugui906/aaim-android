package com.chinai3.android.server

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Favourites and the schedule both hang off this. A half-written or unreadable
 * file must degrade to "empty list", never to an exception or a silent wipe.
 */
class JsonListStoreTest {

    private val tmp: File = Files.createTempDirectory("jls").toFile()

    private fun item(id: String, text: String = "x") = buildJsonObject {
        put("id", id)
        put("content", text)
    }

    @Test
    fun `added items survive a reload`() {
        JsonListStore(tmp, "fav.json").mutate { it.add(item("1", "甲")) }
        val reloaded = JsonListStore(tmp, "fav.json").all()
        assertEquals(1, reloaded.size)
        assertEquals("甲", reloaded[0]["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `inserting at the front keeps newest first`() {
        val s = JsonListStore(tmp, "fav.json")
        s.mutate { it.add(item("1")) }
        s.mutate { it.add(0, item("2")) }
        assertEquals(listOf("2", "1"), JsonListStore(tmp, "fav.json").all().map {
            it["id"]!!.jsonPrimitive.content
        })
    }

    @Test
    fun `replaceAll persists deletions`() {
        val s = JsonListStore(tmp, "fav.json")
        s.mutate { it.add(item("1")); it.add(item("2")) }
        s.replaceAll(s.all().filterNot { it["id"]!!.jsonPrimitive.content == "1" })
        assertEquals(listOf("2"), JsonListStore(tmp, "fav.json").all().map {
            it["id"]!!.jsonPrimitive.content
        })
    }

    @Test
    fun `a corrupt file yields an empty list instead of throwing`() {
        File(tmp, "fav.json").writeText("{ not json at all")
        assertEquals(0, JsonListStore(tmp, "fav.json").all().size)
    }

    @Test
    fun `a missing file yields an empty list`() {
        assertEquals(0, JsonListStore(tmp, "never-written.json").all().size)
    }

    @Test
    fun `writing leaves no temp file behind`() {
        JsonListStore(tmp, "fav.json").mutate { it.add(item("1")) }
        assertTrue(File(tmp, "fav.json").isFile)
        assertFalse("tmp file must be renamed, not left", File(tmp, "fav.json.tmp").exists())
    }

    @Test
    fun `two stores in one directory do not share state`() {
        JsonListStore(tmp, "a.json").mutate { it.add(item("a")) }
        JsonListStore(tmp, "b.json").mutate { it.add(item("b")) }
        assertEquals(1, JsonListStore(tmp, "a.json").all().size)
        assertEquals(1, JsonListStore(tmp, "b.json").all().size)
        assertEquals("a", JsonListStore(tmp, "a.json").all()[0]["id"]!!.jsonPrimitive.content)
        assertEquals("b", JsonListStore(tmp, "b.json").all()[0]["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `size reflects mutation`() {
        val s = JsonListStore(tmp, "fav.json")
        assertEquals(0, s.size())
        s.mutate { it.add(item("1")) }
        assertEquals(1, s.size())
    }

    @Test
    fun `unknown fields in a stored record do not break loading`() {
        File(tmp, "fav.json").writeText("""[{"id":"1","content":"x","surprise":true}]""")
        val all = JsonListStore(tmp, "fav.json").all()
        assertEquals(1, all.size)
        assertEquals("x", all[0]["content"]!!.jsonPrimitive.contentOrNull)
    }
}
