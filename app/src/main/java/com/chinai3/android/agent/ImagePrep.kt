package com.chinai3.android.agent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Base64
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 把一张用户图片变成「模型能看懂的那一份」。
 *
 * 三个真实问题，都是"图明明在手机上看着正常，AI 却看不清"：
 *
 * 1. **竖拍变横图。** 手机竖着拍的时候 sensor 是横的：磁盘上的像素是横置的
 *    （比如 4000×3000），真正的方向写在 EXIF `Orientation=6/8` 里。相册 App 读
 *    这个标签摆正显示，但喂给模型的只是像素——标签一丢，模型看到的就是躺着的
 *    图，于是把竖海报说成横的、把竖着的人说成躺着。所以必须在发出去之前把方向
 *    烘焙进像素。
 *
 * 2. **HEIC/HEIF 模型根本不支持。** 华为/小米相机可设"高效格式"，存出来是
 *    .heic。所有非 jpg 格式一律原样发字节的写法，等于把 HEIC 原封不动送到模型
 *    那里：要么被拒，要么按容器里的原始像素看（还是横的）。
 *
 * 3. **扩展名和内容不一致。** 拍照走 `ACTION_IMAGE_CAPTURE`，文件名是我们自己
 *    起的 `photo_xxx.jpg`；相机若开了高效格式，很可能把 HEIC 写进这个 .jpg。
 *    于是 mime 报 image/jpeg、内容是 HEIC，模型侧直接解析失败。所以这里按
 *    **文件头**判定真实格式，不信扩展名。
 *
 * 处理策略（尽量少做有损重编码）：
 *
 * | 真实格式        | 方向=1 且尺寸够小 | 其它情况            |
 * |-----------------|-------------------|---------------------|
 * | jpg/jpeg        | 原样发（无损）    | 解码 → 摆正 → JPEG |
 * | heic/heif/avif  | —                 | 解码 → 摆正 → JPEG |
 * | png/webp/gif/bmp| 原样发            | 解码 → 摆正 → JPEG |
 *
 * 原文件永远不动，这里只影响发给模型的那一份。
 */
object ImagePrep {

    private const val TAG = "ImagePrep"

    /**
     * 发出去的最长边。手机照片常见 4000–8000 px，原样发既费 token 又可能在
     * 旋转时 OOM。4096 足够让文档里的字保持可读。
     */
    private const val MAX_SIDE = 4096

    /** 重编码质量。92 在"文字清晰"和"体积可控"之间。 */
    private const val JPEG_QUALITY = 92

    /** 模型侧基本不认这些容器，必须解码后转成 JPEG。 */
    private val MUST_TRANSCODE = setOf("heic", "heif", "avif")

    /**
     * 最近一次处理的结果，给设置面板的「诊断」用。
     *
     * 图片方向出错时用户能说的只有"AI 看不清"，而这一个字符串能直接说明
     * 读到的 EXIF 方向是多少、最后发出去多大尺寸，比任何日志都省事。
     */
    @Volatile
    var lastReport: String = "(还没发过图)"
        private set

    // ---------------------------------------------------------------- 原图

    /**
     * 原图直传：不做 EXIF 旋转、不缩放、不重编码，连字节都不改。
     *
     * 用户明确要求图片上传/readFile 不能被修改。这个入口只读文件、判断真实
     * MIME，然后把原始字节 base64。模型若不支持 HEIC，会如实报错，而不是
     * 让 Aaim 悄悄换一张图。
     */
    fun originalBase64(file: File): Pair<String, String>? = runCatching {
        val bytes = file.readBytes()
        Base64.encodeToString(bytes, Base64.NO_WRAP) to originalMime(bytes, file.name)
    }.getOrNull()

    fun originalBase64(bytes: ByteArray, fileName: String): Pair<String, String> =
        Base64.encodeToString(bytes, Base64.NO_WRAP) to originalMime(bytes, fileName)

    fun originalMime(bytes: ByteArray, fileName: String): String {
        val head = bytes.take(HEAD_BYTES).toByteArray()
        val byName = fileName.substringAfterLast('.', "").lowercase()
        val ext = (sniffExt(head) ?: byName).lowercase()
        return mimeOfExt(ext) ?: mimeOfExt(byName) ?: "application/octet-stream"
    }

    // ---------------------------------------------------------------- 入口

    /** @return (base64, mime) ready for [dev.langchain4j.data.message.ImageContent]. */
    fun base64ForModel(file: File): Pair<String, String>? =
        prepare(headFile(file), file.name, file, null)

    /**
     * 同样的事，但走字节（SAF 拿到的 content:// 没有 `java.io.File`）。
     * `readFile` 读相册图片就走这里，必须和附件一样摆正。
     */
    fun base64ForModel(bytes: ByteArray, fileName: String): Pair<String, String>? =
        prepare(bytes.take(HEAD_BYTES).toByteArray(), fileName, null, bytes)

    /**
     * 大图/整页作业先切块再送模型。
     *
     * 服务端会把整张图降采样到固定像素预算；3120×4160 的作业页直接发，
     * 30 多行字会糊成几个像素。这里复用 [base64ForModel] 已经摆正/转码后的
     * 那一份，再按 2×4 / 4×2 切块，每块单独保持可读字号。原文件不动。
     */
    fun tilesForModel(file: File, maxTiles: Int = 8): List<Pair<String, String>> {
        if (maxTiles <= 0) return emptyList()
        val prepared = base64ForModel(file) ?: return emptyList()
        val bytes = runCatching { Base64.decode(prepared.first, Base64.NO_WRAP) }.getOrNull()
            ?: return listOf(prepared)
        val src = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            ?: return listOf(prepared)
        val w = src.width
        val h = src.height
        if (maxOf(w, h) <= 1800) {
            src.recycle()
            return listOf(prepared)
        }
        val portrait = h >= w
        val cols = if (portrait) 2 else 4
        val rows = if (portrait) 4 else 2
        val tw = w / cols
        val th = h / rows
        val ox = (tw * 0.06).toInt().coerceAtLeast(1)
        val oy = (th * 0.06).toInt().coerceAtLeast(1)
        val out = ArrayList<Pair<String, String>>(cols * rows)
        try {
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    if (out.size >= maxTiles) return out
                    val x0 = (c * tw - if (c > 0) ox else 0).coerceAtLeast(0)
                    val y0 = (r * th - if (r > 0) oy else 0).coerceAtLeast(0)
                    val x1 = (x0 + tw + ox).coerceAtMost(w)
                    val y1 = (y0 + th + oy).coerceAtMost(h)
                    if (x1 - x0 < 8 || y1 - y0 < 8) continue
                    val tile = Bitmap.createBitmap(src, x0, y0, x1 - x0, y1 - y0)
                    val bos = ByteArrayOutputStream()
                    tile.compress(Bitmap.CompressFormat.JPEG, 88, bos)
                    if (tile !== src) tile.recycle()
                    out.add(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP) to "image/jpeg")
                }
            }
        } finally {
            src.recycle()
        }
        return out.ifEmpty { listOf(prepared) }
    }

    private const val HEAD_BYTES = 16

    private fun headFile(file: File): ByteArray? = runCatching {
        file.inputStream().use { ins ->
            val buf = ByteArray(HEAD_BYTES)
            val n = ins.read(buf)
            if (n <= 0) null else buf.copyOf(n)
        }
    }.getOrNull()

    /** 两个入口共用的实现。 */
    private fun prepare(
        head: ByteArray?,
        name: String,
        file: File?,
        bytes: ByteArray?,
    ): Pair<String, String>? {
        val byName = name.substringAfterLast('.', "").lowercase()
        // 文件头优先：扩展名会说谎（.jpg 里装 HEIC 是常事）
        val ext = (head?.let { sniffExt(it) } ?: byName).ifBlank { byName }
        val mime = mimeOfExt(ext) ?: mimeOfExt(byName) ?: return null

        val orientation = readOrientation(file, bytes)
        val side = sideOf(file, bytes)

        if (canPassThrough(ext, orientation, side)) {
            lastReport = "$name: $ext 方向=${orientName(orientation)} ${side}px 原样发"
            return if (file != null) encodeRaw(file, mime) else encodeRaw(bytes!!, mime)
        }

        return runCatching { normalize(name, decodeSampled(file, bytes, side), orientation) }
            .onFailure {
                Log.w(TAG, "prepare failed for $name (ext=$ext); sending original", it)
                lastReport = "$name: $ext 方向=${orientName(orientation)} 转码失败，原样发"
            }
            .getOrElse {
                if (file != null) encodeRaw(file, mime) else encodeRaw(bytes!!, mime)
            }
    }

    private fun orientName(o: Int): String = when (o) {
        0 -> "未定义"
        1 -> "1(正)"
        2 -> "2(左右镜像)"
        3 -> "3(180°)"
        4 -> "4(上下镜像)"
        5 -> "5(转置)"
        6 -> "6(顺时针90)"
        7 -> "7(横向转置)"
        8 -> "8(逆时针90)"
        else -> o.toString()
    }

    private fun mimeOfExt(ext: String): String? = when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heic"
        "avif" -> "image/avif"
        else -> null
    }

    // ------------------------------------------------------- 决策（纯函数）

    /**
     * 能不能把原始字节直接发出去。
     *
     * 抽成纯函数是为了能单测：这里错一次就是"竖图发成横图"，
     * 而这种错误在截图里完全不显眼。
     *
     * @param side 最长边像素；0 表示没量出来（那就不要相信它，走重编码）。
     */
    internal fun canPassThrough(ext: String, orientation: Int, side: Int): Boolean {
        if (ext in MUST_TRANSCODE) return false           // HEIC/AVIF 必须转
        if (hasRotation(orientation)) return false        // 有方向标签，必须摆正
        return side in 1..MAX_SIDE                        // 尺寸在限制内才原样发
    }

    /** EXIF 里真的有"需要摆正"的信息吗。 */
    internal fun hasRotation(orientation: Int): Boolean =
        orientation != ExifInterface.ORIENTATION_NORMAL &&
            orientation != ExifInterface.ORIENTATION_UNDEFINED

    /**
     * 按文件头判定图片真实格式，而不是相信扩展名。
     * @return 规范扩展名；认不出来返回 null（调用方退回扩展名判断）。
     */
    internal fun sniffExt(head: ByteArray): String? {
        fun at(i: Int) = if (i < head.size) head[i].toInt() and 0xff else -1

        if (at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) return "jpg"
        if (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) return "png"
        if (at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38) return "gif"
        if (at(0) == 0x42 && at(1) == 0x4D) return "bmp"
        if (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50
        ) {
            return "webp"
        }
        // ISOBMFF：偏移 4 起是 "ftyp"，紧接 4 字节 brand
        if (at(4) == 0x66 && at(5) == 0x74 && at(6) == 0x79 && at(7) == 0x70) {
            return when (String(head, 8, 4, Charsets.US_ASCII)) {
                "avif", "avis" -> "avif"
                "heic", "heix", "hevc", "hevx", "heim", "heis",
                "mif1", "msf1", "hevm", "hevs" -> "heic"
                else -> null
            }
        }
        return null
    }

    // ------------------------------------------------------------- 读方向

    /**
     * 读 EXIF 方向，读不到就是 NORMAL。
     *
     * 两条路都试：文件路径，再 InputStream（某些 ROM 上路径构造会失败）。
     * 都读不到就不转 —— 宁可不动，也不要凭空转 90° 把本来正确的图转歪。
     */
    private fun readOrientation(file: File?, bytes: ByteArray?): Int {
        val attempts = ArrayList<() -> ExifInterface>()
        if (file != null) attempts.add { ExifInterface(file.absolutePath) }
        if (bytes != null) attempts.add { ExifInterface(ByteArrayInputStream(bytes)) }

        for (open in attempts) {
            val o = runCatching {
                open().getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrNull()
            if (o != null && o != ExifInterface.ORIENTATION_UNDEFINED) return o
        }
        return ExifInterface.ORIENTATION_NORMAL
    }

    // ------------------------------------------------------------- 解码

    /** 最长边像素；量不出来返回 0。 */
    private fun sideOf(file: File?, bytes: ByteArray?): Int {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (file != null) BitmapFactory.decodeFile(file.absolutePath, bounds)
        else BitmapFactory.decodeByteArray(bytes!!, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return 0
        return maxOf(bounds.outWidth, bounds.outHeight)
    }

    /** 解码，最长边不超过 [MAX_SIDE]；按 2 的幂采样，保留宽高比。 */
    private fun decodeSampled(file: File?, bytes: ByteArray?, side: Int): Bitmap? {
        if (side <= 0) return null

        var sample = 1
        while (side / sample > MAX_SIDE) sample *= 2

        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return if (file != null) {
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } else {
            BitmapFactory.decodeByteArray(bytes!!, 0, bytes.size, opts)
        }
    }

    // ------------------------------------------------------- 摆正 + 编码

    private fun normalize(name: String, bitmap: Bitmap?, orientation: Int): Pair<String, String> {
        requireNotNull(bitmap) { "cannot decode image" }
        val matrix = matrixFor(orientation)
        val out = if (matrix.isIdentity) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                .also { if (it !== bitmap) bitmap.recycle() }
        }
        // 原文件不动；只发给模型的这一份用 PNG 无损编码，避免 92 质量
        // JPEG 把题目里的小字/数字磨糊。方向仍然按 EXIF 摆正。
        val bytes = ByteArrayOutputStream().use { bos ->
            out.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bos.toByteArray()
        }
        val w = out.width
        val h = out.height
        out.recycle()
        lastReport = "$name: ${orientName(orientation)} → 摆正后 ${w}x${h}（PNG 无损）"
        Log.i(TAG, "prepared: orientation=$orientation -> ${w}x${h} (${bytes.size / 1024} KB png)")
        return Base64.encodeToString(bytes, Base64.NO_WRAP) to "image/png"
    }

    private fun encodeRaw(file: File, mime: String): Pair<String, String>? = runCatching {
        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) to mime
    }.getOrNull()

    private fun encodeRaw(bytes: ByteArray, mime: String): Pair<String, String> =
        Base64.encodeToString(bytes, Base64.NO_WRAP) to mime

    /**
     * Android 的 EXIF 方向值是 TIFF 那套：
     * 2 = 左右镜像，3 = 旋转 180°，4 = 上下镜像，5 = 转置，
     * 6 = 顺时针 90°，7 = 横向转置，8 = 顺时针 270°。
     *
     * 语义已用 PIL 的 exif_transpose 逐值核对过（6/8 最容易搞反方向）。
     * 暴露给单测：矩阵写错时截图上看不出区别，只有"图被转歪了"这一个症状。
     */
    internal fun matrixFor(orientation: Int): Matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                setRotate(180f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                setRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                setRotate(-90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
            else -> Unit
        }
    }
}
