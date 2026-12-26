package com.chinai3.android.device

/**
 * Converts one RGBA_8888 frame from an ImageReader plane into an ARGB IntArray.
 *
 * Pulled out of ScreenCapture as a pure function because getting it wrong is
 * SILENT, not loud. The first version captured `buffer.position()` AFTER reading
 * the bytes (which advances the position to the end), so every row offset landed
 * past the array, every pixel took the out-of-range branch, and the result was a
 * fully black bitmap. OCR then reported "no text found" and the vision model
 * received a black rectangle — while every log line looked healthy.
 */
object ScreenPixels {

    const val OPAQUE_BLACK = 0xFF000000.toInt()

    /**
     * @param raw         `rowStride * height` bytes, already copied out of the plane
     * @param pixelStride bytes per pixel (4 for RGBA_8888)
     * @return width*height ARGB pixels, row-major
     */
    fun toArgb(
        raw: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): IntArray {
        val out = IntArray(width * height)
        val usable = raw.size
        for (y in 0 until height) {
            val rowStart = y * rowStride
            for (x in 0 until width) {
                val i = rowStart + x * pixelStride
                if (i < 0 || i + 3 >= usable) {
                    out[y * width + x] = OPAQUE_BLACK
                    continue
                }
                val r = raw[i].toInt() and 0xFF
                val g = raw[i + 1].toInt() and 0xFF
                val b = raw[i + 2].toInt() and 0xFF
                // raw[i + 3] is the alpha channel; force opaque so a stray zero
                // does not make the whole screenshot invisible.
                out[y * width + x] = OPAQUE_BLACK or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * True when every sampled pixel is the same colour — a blank screen, or a
     * capture that produced nothing useful. Such a frame must not count as
     * "fresh content", or a stalled capture would look like a changed screen.
     *
     * Sampling keeps this O(n/64) rather than O(n) per frame.
     */
    fun isUniform(argb: IntArray): Boolean {
        if (argb.isEmpty()) return true
        val first = argb[0]
        val step = maxOf(1, argb.size / 64)
        var i = 0
        while (i < argb.size) {
            if (argb[i] != first) return false
            i += step
        }
        return true
    }
}
