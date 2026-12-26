package com.chinai3.android.fs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Granting several folders only works if agent paths stay unambiguous, which is
 * what the root names are for. Collisions are the failure mode that would
 * silently send a write into the wrong folder.
 */
class StorageRootNameTest {

    @Test
    fun `first use of a name is kept as-is`() {
        assertEquals("Download", Storage.uniqueName(emptyList(), "Download"))
        assertEquals("Documents", Storage.uniqueName(listOf("Download"), "Documents"))
    }

    @Test
    fun `duplicate names get a numeric suffix`() {
        assertEquals("Download(2)", Storage.uniqueName(listOf("Download"), "Download"))
        assertEquals("Download(3)", Storage.uniqueName(listOf("Download", "Download(2)"), "Download"))
    }

    @Test
    fun `collision detection ignores case`() {
        // Android folder names are commonly capitalised differently on re-grant.
        assertEquals("download(2)", Storage.uniqueName(listOf("Download"), "download"))
    }

    @Test
    fun `gaps in the numbering are fine`() {
        assertEquals("D(4)", Storage.uniqueName(listOf("D", "D(2)", "D(3)"), "D"))
    }

    @Test
    fun `blank names fall back to a placeholder`() {
        assertEquals("目录", Storage.uniqueName(emptyList(), "   "))
        assertEquals("目录", Storage.uniqueName(emptyList(), ""))
        assertEquals("目录(2)", Storage.uniqueName(listOf("目录"), "  "))
    }

    @Test
    fun `names are trimmed`() {
        assertEquals("Data", Storage.uniqueName(listOf(), "  Data  "))
    }

    @Test
    fun `three folders that would collide all stay addressable`() {
        val names = ArrayList<String>()
        repeat(3) { names.add(Storage.uniqueName(names, "Projects")) }
        assertEquals(listOf("Projects", "Projects(2)", "Projects(3)"), names)
        assertTrue(names.distinct().size == 3)
    }
}
