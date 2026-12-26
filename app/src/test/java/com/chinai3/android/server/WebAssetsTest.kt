package com.chinai3.android.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * This guard decides what a client-supplied path may reach inside the APK's
 * assets, so the negative cases matter more than the happy one.
 */
class WebAssetsTest {

    // ------------------------------------------------------------- resolution

    @Test
    fun `ordinary assets resolve inside web`() {
        assertEquals("web/app.js", WebAssets.resolve("app.js"))
        assertEquals("web/android-ui.js", WebAssets.resolve("android-ui.js"))
        assertEquals("web/style.css", WebAssets.resolve("style.css"))
    }

    @Test
    fun `the API surface is never shadowed`() {
        assertNull(WebAssets.resolve("api"))
        assertNull(WebAssets.resolve("apikeys"))
    }

    @Test
    fun `traversal is refused`() {
        for (bad in listOf(
            "..", "../secret", "a/../../b", "....//x", "web/../../x",
        )) {
            assertNull("must refuse: $bad", WebAssets.resolve(bad))
        }
    }

    @Test
    fun `nested paths and backslashes are refused`() {
        assertNull(WebAssets.resolve("sub/dir/file.js"))
        assertNull(WebAssets.resolve("..\\..\\windows"))
        assertNull(WebAssets.resolve("a\\b"))
    }

    @Test
    fun `an empty name is refused`() {
        assertNull(WebAssets.resolve(""))
    }

    @Test
    fun `a null byte is refused`() {
        assertNull(WebAssets.resolve("app.js\u0000.png"))
    }

    @Test
    fun `plain names with dots and dashes are allowed`() {
        // The injected assets are exactly this shape; over-refusing would put us
        // back to 404s and a silently dead UI layer.
        assertEquals("web/a-b_c.min.js", WebAssets.resolve("a-b_c.min.js"))
    }

    // ------------------------------------------------------------ content type

    @Test
    fun `javascript and css are typed so the browser will execute them`() {
        // A wrong MIME type is its own silent failure: the script is fetched and
        // then refused execution.
        assertEquals("text/javascript", WebAssets.contentTypeFor("app.js").toString())
        assertEquals("text/css", WebAssets.contentTypeFor("style.css").toString())
        assertEquals("text/html", WebAssets.contentTypeFor("index.html").toString())
    }

    @Test
    fun `images are typed`() {
        assertEquals("image/png", WebAssets.contentTypeFor("a.png").toString())
        assertEquals("image/jpeg", WebAssets.contentTypeFor("a.jpg").toString())
        assertEquals("image/svg+xml", WebAssets.contentTypeFor("a.svg").toString())
    }

    @Test
    fun `unknown extensions fall back to octet-stream rather than guessing`() {
        assertEquals(
            "application/octet-stream",
            WebAssets.contentTypeFor("mystery").toString(),
        )
    }

    @Test
    fun `extension matching ignores case`() {
        assertEquals("text/javascript", WebAssets.contentTypeFor("APP.JS").toString())
        assertEquals("image/png", WebAssets.contentTypeFor("A.PNG").toString())
    }
}
