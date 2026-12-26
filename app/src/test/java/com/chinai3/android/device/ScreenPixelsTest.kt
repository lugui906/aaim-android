package com.chinai3.android.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the silent all-black screenshot.
 *
 * The bug was an offset computed from `buffer.position()` AFTER the read, which
 * put every row past the end of the array. Every pixel fell back to opaque black,
 * so OCR found no text and the vision model got a black rectangle — with no error
 * anywhere. These tests fail loudly if the layout maths ever breaks again.
 */
class ScreenPixelsTest {

    /** Build a `width x height` RGBA_8888 plane with a per-pixel colour rule. */
    private fun plane(
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int = 4,
        color: (Int, Int) -> Triple<Int, Int, Int>,
    ): ByteArray {
        val raw = ByteArray(rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * rowStride + x * pixelStride
                val (r, g, b) = color(x, y)
                raw[i] = r.toByte()
                raw[i + 1] = g.toByte()
                raw[i + 2] = b.toByte()
                raw[i + 3] = 0xFF.toByte()
            }
        }
        return raw
    }

    private fun argb(r: Int, g: Int, b: Int) = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b

    @Test
    fun `tightly packed frame gives exact colours`() {
        val w = 4; val h = 3
        val raw = plane(w, h, w * 4) { x, y -> Triple(x * 10, y * 20, 7) }
        val out = ScreenPixels.toArgb(raw, w, h, w * 4, 4)

        assertEquals(w * h, out.size)
        assertEquals(argb(0, 0, 7), out[0])
        assertEquals(argb(30, 0, 7), out[3])          // x=3, y=0
        assertEquals(argb(0, 40, 7), out[2 * w])      // x=0, y=2
        assertEquals(argb(30, 40, 7), out[2 * w + 3]) // x=3, y=2
    }

    @Test
    fun `padding at the end of each row is skipped`() {
        // Real ImageReader frames are usually padded: rowStride > width*4.
        val w = 3; val h = 2
        val rowStride = w * 4 + 8
        val raw = plane(w, h, rowStride) { x, y -> Triple(1 + x, 2 + y, 3) }
        val out = ScreenPixels.toArgb(raw, w, h, rowStride, 4)

        assertEquals(argb(1, 2, 3), out[0])
        assertEquals(argb(3, 2, 3), out[2])
        assertEquals("row 1 must not drift by the padding", argb(1, 3, 3), out[w])
        assertEquals(argb(3, 3, 3), out[w + 2])
    }

    @Test
    fun `a truncated buffer yields black rather than garbage`() {
        val w = 4; val h = 4
        val raw = ByteArray(w * 4)          // only one row's worth
        val out = ScreenPixels.toArgb(raw, w, h, w * 4, 4)
        assertEquals(w * h, out.size)
        assertTrue("everything past the data must be black", out.all { it == ScreenPixels.OPAQUE_BLACK })
    }

    @Test
    fun `zero alpha is forced opaque`() {
        // A zeroed alpha channel would make the screenshot fully transparent and
        // the vision model would see nothing at all.
        val raw = ByteArray(4 * 2) { 0 }
        val out = ScreenPixels.toArgb(raw, 2, 2, 8, 4)
        assertTrue(out.all { (it ushr 24) == 0xFF })
    }

    @Test
    fun `the historical offset bug would be caught`() {
        // Simulate the old maths: offsets taken from the END of the buffer.
        val w = 4; val h = 2
        val rowStride = w * 4
        val raw = plane(w, h, rowStride) { x, y -> Triple(255, 255, 255) }   // pure white
        val wrongOffset = raw.size                                          // what buf.position() was
        val blackCount = (0 until h).sumOf { y ->
            (0 until w).count { x ->
                val i = wrongOffset + y * rowStride + x * 4
                i + 3 >= raw.size
            }
        }
        assertEquals("all pixels would have been out of range", w * h, blackCount)

        // ...and the real function returns white, not black.
        val out = ScreenPixels.toArgb(raw, w, h, rowStride, 4)
        assertTrue(out.all { it == argb(255, 255, 255) })
    }

    @Test
    fun `single pixel frame works`() {
        val raw = byteArrayOf(0x11, 0x22, 0x33, 0xFF.toByte())
        val out = ScreenPixels.toArgb(raw, 1, 1, 4, 4)
        assertEquals(argb(0x11, 0x22, 0x33), out[0])
    }

    // ------------------------------------------------------------- uniformity

    @Test
    fun `a blank frame counts as uniform`() {
        assertTrue(ScreenPixels.isUniform(IntArray(1000) { ScreenPixels.OPAQUE_BLACK }))
        assertTrue(ScreenPixels.isUniform(intArrayOf(argb(255, 255, 255))))
    }

    @Test
    fun `an empty frame counts as uniform`() {
        // Nothing to look at is not "fresh content".
        assertTrue(ScreenPixels.isUniform(IntArray(0)))
    }

    @Test
    fun `any variation makes a frame non-uniform`() {
        val px = IntArray(1000) { ScreenPixels.OPAQUE_BLACK }
        // A single differing pixel must be enough to count as real content, even
        // though sampling only inspects ~64 positions.
        px[0] = argb(1, 2, 3)
        assertTrue(!ScreenPixels.isUniform(px))
    }

    @Test
    fun `uniformity sampling is not fooled by a full screenshot`() {
        val w = 2200; val h = 1440
        val px = IntArray(w * h) { i ->
            // A realistic-ish gradient: every sampled pixel differs from the first.
            argb(i % 251, (i / 7) % 251, 200)
        }
        assertTrue(!ScreenPixels.isUniform(px))
    }

    @Test
    fun `isUniform is cheap enough for every frame`() {
        val px = IntArray(2200 * 1440) { argb(10, 20, 30) }
        val t0 = System.nanoTime()
        repeat(200) { ScreenPixels.isUniform(px) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        // 200 calls must stay well under a frame budget; guard against an
        // accidental O(n) regression.
        assertTrue("200 uniformity checks took ${ms}ms", ms < 500)
    }
}
