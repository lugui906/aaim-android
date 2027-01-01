package com.chinai3.android.agent

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文生图（生图 API）。
 *
 * 兼容标准 OpenAI Images API：POST {base}/v1/images/generations
 * 请求体 {model, prompt, n:1, size?}，响应支持 data[0].b64_json 或 data[0].url。
 * 可通过偏好键独立配置（image_gen_base / image_gen_key / image_gen_model / image_gen_size），
 * 留空时地址与 Key 沿用当前模型配置。
 * 生成结果保存到应用外部图片目录 generated/（/api/file 可直接访问），并尽量写入系统相册 Pictures/Aaim。
 */
object ImageGen {
    data class Result(
        val ok: Boolean,
        val path: String = "",
        val message: String = "",
        val model: String = "",
        val savedToGallery: Boolean = false,
    )

    private const val MAX_BYTES = 32 * 1024 * 1024

    fun generate(
        ctx: Context,
        prefs: SharedPreferences,
        prompt: String,
        size: String = "",
        modelOverride: String = "",
    ): Result {
        val p = prompt.trim()
        if (p.isBlank()) return Result(false, message = "提示词不能为空")
        val base = (prefs.getString("image_gen_base", "") ?: "").ifBlank {
            prefs.getString("base_url", "") ?: ""
        }.trim().trimEnd('/')
        val key = (prefs.getString("image_gen_key", "") ?: "").ifBlank {
            prefs.getString("api_key", "") ?: ""
        }.trim()
        val model = modelOverride.trim().ifBlank {
            (prefs.getString("image_gen_model", "") ?: "").trim()
        }
        if (base.isBlank()) return Result(false, message = "还没有配置生图 API 地址（设置 → 接口与密钥 → 生图 API）")
        if (model.isBlank()) return Result(false, message = "还没有配置生图模型（设置 → 接口与密钥 → 生图 API，例如 gpt-image-1 / dall-e-3 / flux）")
        if (key.isBlank()) return Result(false, message = "还没有配置生图 API Key")
        val endpoint = when {
            base.endsWith("/images/generations") -> base
            base.endsWith("/v1") -> "$base/images/generations"
            else -> "$base/v1/images/generations"
        }
        val body = JSONObject().apply {
            put("model", model)
            put("prompt", p.take(8000))
            put("n", 1)
            val sz = (size.trim().ifBlank { prefs.getString("image_gen_size", "") ?: "" }).trim()
            if (sz.isNotBlank()) put("size", sz)
        }
        val resp = try {
            val c = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 180_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("User-Agent", "Aaim-Android/1.0.97")
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val raw = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            c.disconnect()
            if (code !in 200..299) {
                val em = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                        ?: JSONObject(raw).optString("message")
                }.getOrNull().orEmpty()
                return Result(false, message = "生图接口 HTTP $code：${em.ifBlank { raw.replace("\n", " ").take(240) }}")
            }
            raw
        } catch (e: Exception) {
            return Result(false, message = "生图请求失败：${e.message ?: e.javaClass.simpleName}")
        }
        val root = runCatching { JSONObject(resp) }.getOrNull()
            ?: return Result(false, message = "生图接口返回的不是 JSON：${resp.take(160)}")
        var b64 = ""
        var imageUrl = ""
        val arr = root.optJSONArray("data") ?: root.optJSONArray("images") ?: root.optJSONArray("output")
        if (arr != null && arr.length() > 0) {
            val o = arr.optJSONObject(0) ?: JSONObject()
            b64 = o.optString("b64_json", "").ifBlank { o.optString("image", "") }
            imageUrl = o.optString("url", "").ifBlank { o.optString("image_url", "") }
        }
        if (b64.isBlank() && imageUrl.isBlank()) {
            b64 = root.optString("b64_json", "").ifBlank { root.optString("image", "") }
            imageUrl = root.optString("url", "")
        }
        val bytes: ByteArray = when {
            b64.isNotBlank() -> runCatching {
                Base64.decode(b64.substringAfter("base64,"), Base64.DEFAULT)
            }.getOrNull() ?: return Result(false, message = "生图返回的 base64 图片无法解码")
            imageUrl.isNotBlank() -> downloadImage(imageUrl, key)
                ?: return Result(false, message = "生图图片下载失败：${imageUrl.take(160)}")
            else -> return Result(false, message = "生图接口未返回图片数据（既没有 b64_json 也没有 url）")
        }
        if (bytes.isEmpty()) return Result(false, message = "生图返回了空图片")
        if (bytes.size > MAX_BYTES) return Result(false, message = "生成图片过大（超过 32 MB）")
        val (ext, mime) = imageKind(bytes)
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: ctx.filesDir, "generated")
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "aaim-$stamp-${(System.nanoTime() % 1000).toString().padStart(3, '0')}.$ext")
        try {
            file.writeBytes(bytes)
        } catch (e: Exception) {
            return Result(false, message = "保存图片失败：${e.message}")
        }
        val gallery = saveToGallery(ctx, bytes, file.name, mime)
        return Result(
            ok = true,
            path = file.absolutePath,
            message = "已生成图片",
            model = model,
            savedToGallery = gallery,
        )
    }

    private fun downloadImage(url: String, key: String): ByteArray? {
        fun get(auth: Boolean): Pair<Int, ByteArray>? = runCatching {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                if (auth) setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("User-Agent", "Aaim-Android/1.0.97")
            }
            val code = c.responseCode
            val bytes = if (code in 200..299) c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES + 64 * 1024) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } else ByteArray(0)
            c.disconnect()
            code to bytes
        }.getOrNull()
        val first = get(false) ?: return null
        if (first.first in 200..299 && first.second.isNotEmpty()) return first.second
        if (first.first == 401 || first.first == 403) {
            val second = get(true) ?: return null
            if (second.first in 200..299 && second.second.isNotEmpty()) return second.second
        }
        return null
    }

    private fun imageKind(b: ByteArray): Pair<String, String> {
        if (b.size >= 8 && (b[0].toInt() and 0xFF) == 0x89 &&
            b[1].toInt() == 0x50 && b[2].toInt() == 0x4E && b[3].toInt() == 0x47) return "png" to "image/png"
        if (b.size >= 3 && (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xFF) == 0xD8) return "jpg" to "image/jpeg"
        if (b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WEBP") return "webp" to "image/webp"
        if (b.size >= 6 && String(b, 0, 3, Charsets.US_ASCII) == "GIF") return "gif" to "image/gif"
        return "png" to "image/png"
    }

    /** Android 10+ 通过 MediaStore 写入相册，无需额外存储权限；旧系统失败则忽略（本地副本仍可查看）。 */
    private fun saveToGallery(ctx: Context, bytes: ByteArray, name: String, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Aaim")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        }.getOrDefault(false)
    }
}
