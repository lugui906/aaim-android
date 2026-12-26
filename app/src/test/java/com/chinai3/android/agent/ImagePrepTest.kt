package com.chinai3.android.agent

import android.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 什么时候必须重新编码一张图。
 *
 * 这段判断完全没有图形 API，所以在 JVM 上能真跑；而它一旦判断错，症状只有
 * 一个——"竖着拍的照片，模型看成横的"，截图和日志里都看不出来。所以值得钉住。
 */
class ImagePrepTest {

    private val normal = ExifInterface.ORIENTATION_NORMAL
    private val rotate90 = ExifInterface.ORIENTATION_ROTATE_90
    private val rotate270 = ExifInterface.ORIENTATION_ROTATE_270

    @Test
    fun `竖拍的 jpg 必须重新编码`() {
        // 这就是用户报的场景：竖着拍，像素横置 + Orientation=6
        assertFalse(ImagePrep.canPassThrough("jpg", rotate90, 4000))
        assertFalse(ImagePrep.canPassThrough("jpeg", rotate270, 4000))
    }

    @Test
    fun `正向的小图原样发，不做有损重编码`() {
        assertTrue(ImagePrep.canPassThrough("jpg", normal, 4000))
        assertTrue(ImagePrep.canPassThrough("png", normal, 1200))
        assertTrue(ImagePrep.canPassThrough("webp", normal, 800))
    }

    @Test
    fun `heic 必须转成 jpeg，模型不认这个容器`() {
        // 关键回归：以前 code 里是 `if (ext !in JPEG_EXTS) return encodeRaw(...)`，
        // 于是 HEIC 原封不动发出去，方向信息在容器里、模型读不到。
        assertFalse(ImagePrep.canPassThrough("heic", normal, 3000))
        assertFalse(ImagePrep.canPassThrough("heif", normal, 3000))
        assertFalse(ImagePrep.canPassThrough("heic", rotate90, 3000))
    }

    @Test
    fun `尺寸超上限要缩，不然会超模型的图片限制`() {
        assertFalse(ImagePrep.canPassThrough("jpg", normal, 8000))
        assertTrue(ImagePrep.canPassThrough("jpg", normal, 4096))
        assertFalse(ImagePrep.canPassThrough("jpg", normal, 4097))
    }

    @Test
    fun `尺寸量不出来时保守处理`() {
        // side == 0：BitmapFactory 没读出宽高，不能假设它没问题
        assertFalse(ImagePrep.canPassThrough("jpg", normal, 0))
    }

    @Test
    fun `方向标签为空当没方向`() {
        assertFalse(ImagePrep.hasRotation(normal))
        assertFalse(ImagePrep.hasRotation(ExifInterface.ORIENTATION_UNDEFINED))
        assertTrue(ImagePrep.hasRotation(rotate90))
        assertTrue(ImagePrep.hasRotation(ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
        assertTrue(ImagePrep.hasRotation(ExifInterface.ORIENTATION_ROTATE_180))
    }

    @Test
    fun `非 jpg 的格式有方向也要摆正`() {
        assertFalse(ImagePrep.canPassThrough("png", rotate90, 1000))
        assertFalse(ImagePrep.canPassThrough("webp", rotate270, 1000))
    }

    // ---------------------------------------------------------- 文件头嗅探

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `jpg 认得出`() {
        assertEquals("jpg", ImagePrep.sniffExt(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 16)))
    }

    @Test
    fun `png webp gif bmp 认得出`() {
        assertEquals("png", ImagePrep.sniffExt(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D)))
        assertEquals("gif", ImagePrep.sniffExt(bytes(0x47, 0x49, 0x46, 0x38, 0x39)))
        assertEquals("bmp", ImagePrep.sniffExt(bytes(0x42, 0x4D, 0, 0, 0)))
        assertEquals(
            "webp",
            ImagePrep.sniffExt(bytes(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0,
                0x57, 0x45, 0x42, 0x50)),
        )
    }

    @Test
    fun `heic 认得出 —— 这正是扩展名说 jpg 时最容易漏的情况`() {
        // "....ftypheic"
        val head = ByteArray(16).apply {
            set(4, 0x66); set(5, 0x74); set(6, 0x79); set(7, 0x70)
            "heic".forEachIndexed { i, c -> set(8 + i, c.code.toByte()) }
        }
        assertEquals("heic", ImagePrep.sniffExt(head))
    }

    @Test
    fun `heic 的各种 brand 都算 heic`() {
        for (brand in listOf("heix", "hevc", "mif1", "msf1")) {
            val head = ByteArray(16).apply {
                set(4, 0x66); set(5, 0x74); set(6, 0x79); set(7, 0x70)
                brand.forEachIndexed { i, c -> set(8 + i, c.code.toByte()) }
            }
            assertEquals(brand, "heic", ImagePrep.sniffExt(head))
        }
    }

    @Test
    fun `avif 认得出`() {
        val head = ByteArray(16).apply {
            set(4, 0x66); set(5, 0x74); set(6, 0x79); set(7, 0x70)
            "avif".forEachIndexed { i, c -> set(8 + i, c.code.toByte()) }
        }
        assertEquals("avif", ImagePrep.sniffExt(head))
    }

    @Test
    fun `认不出的内容返回 null，交给扩展名判断`() {
        assertNull(ImagePrep.sniffExt(bytes(1, 2, 3, 4, 5, 6, 7, 8)))
        assertNull(ImagePrep.sniffExt(ByteArray(0)))
    }

    @Test
    fun `avif 也要转码`() {
        assertFalse(ImagePrep.canPassThrough("avif", normal, 1000))
    }
}
