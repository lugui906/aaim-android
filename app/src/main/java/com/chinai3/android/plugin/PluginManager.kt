package com.chinai3.android.plugin

import android.content.Context
import android.util.Log
import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.model.chat.request.json.*
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * Android 插件系统（轻量版）。
 *
 * Android 沙箱里没有可用的 python3 / bash 运行环境，所以插件工具使用 HTTP：
 * 参数以 JSON POST 到插件声明的 URL，响应正文作为工具结果。
 *
 * 目录：<app files>/plugins/<插件名>/
 * 清单：plugin.json
 *
 * 插件也可以带 ui.css / ui.js / ui.html，由 WebView 的 AaimPlugins API 加载。
 */
object PluginManager {
    private const val TAG = "PluginManager"

    data class Tool(
        val pluginId: String,
        val pluginName: String,
        val name: String,
        val exposedName: String,
        val description: String,
        val url: String,
        val method: String,
        val headers: JsonObject,
        val timeoutSec: Int,
        val parameters: JsonObject,
        val required: List<String>,
        val dir: File,
    )

    data class Info(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val enabled: Boolean,
        val tools: List<Tool>,
        val dir: File,
        val error: String = "",
        val instructions: String = "",
        val slot: String? = null,
        val theme: JsonObject? = null,
        val themeDark: JsonObject? = null,
        val css: String? = null,
        val js: String? = null,
        val html: String? = null,
    )

    data class Asset(val bytes: ByteArray, val type: String)

    @Volatile private var appCtx: Context? = null
    @Volatile private var cache: List<Info>? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        dir().mkdirs()
    }

    fun dir(): File {
        val base = appCtx?.filesDir ?: File("/data/local/tmp")
        return File(base, "plugins").apply { mkdirs() }
    }

    fun reload(): List<Info> {
        val list = dir().listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            ?.map { loadOne(it) }
            ?: emptyList()
        cache = list
        Log.i(TAG, "plugins=${list.size} tools=${list.sumOf { it.tools.size }}")
        return list
    }

    fun infos(): List<Info> = cache ?: reload()
    fun enabled(): List<Info> = infos().filter { it.enabled }

    fun specs(): List<ToolSpecification> =
        enabled().flatMap { it.tools }.mapNotNull { runCatching { spec(it) }.getOrNull() }

    fun isPluginTool(name: String): Boolean =
        enabled().flatMap { it.tools }.any { it.exposedName == name }

    fun instructionsBlock(): String =
        enabled().mapNotNull { p ->
            p.instructions.takeIf { it.isNotBlank() }?.let {
                "\n\n# 插件：${p.name}\n$it"
            }
        }.joinToString("")

    fun execute(name: String, rawArgs: String?): String? {
        val t = enabled().flatMap { it.tools }.firstOrNull { it.exposedName == name } ?: return null
        val args = if (rawArgs.isNullOrBlank() || rawArgs.trim() == "{}") JsonObject(emptyMap())
        else runCatching { Json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull()
            ?: return "ERROR: 插件参数不是合法 JSON 对象：${rawArgs.take(200)}"
        val missing = t.required.filter { !args.containsKey(it) }
        if (missing.isNotEmpty()) return "ERROR: 插件 ${t.name} 缺少参数：${missing.joinToString("、")}"

        val conn = runCatching { URL(t.url).openConnection() as HttpURLConnection }.getOrElse {
            return "ERROR: 插件 URL 无效：${t.url}"
        }
        return try {
            conn.requestMethod = t.method
            conn.connectTimeout = 8_000
            conn.readTimeout = t.timeoutSec * 1000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            t.headers.forEach { (k, v) -> conn.setRequestProperty(k, v.jsonPrimitive.contentOrNull ?: v.toString()) }
            if (t.method == "POST" || t.method == "PUT" || t.method == "PATCH") {
                conn.doOutput = true
                conn.outputStream.use { it.write(args.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) "ERROR: 插件 ${t.name} HTTP $code\n${body.take(4000)}"
            else if (body.isBlank()) "（插件没有输出）" else body.take(20_000)
        } catch (e: Exception) {
            "ERROR: 插件 ${t.name} 请求失败：${e.message}"
        } finally {
            conn.disconnect()
        }
    }

    fun setEnabled(id: String, on: Boolean): Boolean {
        val p = infos().firstOrNull { it.id == id } ?: return false
        return runCatching {
            val marker = File(p.dir, ".disabled")
            if (on) marker.delete() else marker.writeText("1")
            cache = null
            true
        }.getOrDefault(false)
    }

    fun delete(id: String): Boolean {
        val p = infos().firstOrNull { it.id == id } ?: return false
        val root = dir().canonicalPath + File.separator
        if (!p.dir.canonicalPath.startsWith(root)) return false
        return runCatching { p.dir.deleteRecursively(); cache = null; true }.getOrDefault(false)
    }

    /** 从 zip URL 安装；插件 zip 里可以有一层顶级目录。 */
    fun installFromUrl(url: String): String {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "安装失败：Android 请填写插件 zip 的 http(s) 下载地址"
        }
        val tmp = File(appCtx?.cacheDir ?: File("/data/local/tmp"), "plugin-install-${System.currentTimeMillis()}")
        tmp.mkdirs()
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            if (conn.responseCode !in 200..299) return "安装失败：下载 HTTP ${conn.responseCode}"
            conn.inputStream.use { input ->
                ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val name = entry.name.replace('\\', '/')
                        if (name.contains("..") || name.startsWith("/")) {
                            return "安装失败：zip 包含非法路径"
                        }
                        val out = File(tmp, name)
                        if (entry.isDirectory) out.mkdirs()
                        else {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { o -> zip.copyTo(o) }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            val manifest = findManifest(tmp)
                ?: return "安装失败：zip 里没有 plugin.json"
            val source = manifest.parentFile
                ?: return "安装失败：plugin.json 没有所在目录"
            val id = source.name
            val dest = File(dir(), id)
            if (dest.exists()) return "安装失败：$id 已存在"
            source.copyRecursively(dest, overwrite = false)
            cache = null
            "已安装到 ${dest.absolutePath}"
        } catch (e: Exception) {
            "安装失败：${e.message}"
        } finally {
            runCatching { tmp.deleteRecursively() }
        }
    }

    /** 安装一个无需外部服务的 HTTP 示例；/api/plugins/echo 由本机服务提供。 */
    fun installExample(): String {
        val dest = File(dir(), "echo")
        if (dest.exists()) return "示例插件已存在：${dest.absolutePath}"
        dest.mkdirs()
        File(dest, "plugin.json").writeText(
            """
            {
              "name": "回声插件",
              "version": "1.0.0",
              "description": "Android 插件示例：把参数原样返回。",
              "agent": { "instructions": "这是用户的本地示例插件，只在相关时使用。" },
              "tools": [
                {
                  "name": "echo",
                  "description": "把 text 原样返回，用于验证插件工具是否可用。",
                  "http": { "url": "http://127.0.0.1:8731/api/plugins/echo", "method": "POST" },
                  "timeout_sec": 20,
                  "parameters": {
                    "text": { "type": "string", "description": "要回显的文字", "required": true }
                  }
                }
              ]
            }
            """.trimIndent()
        )
        cache = null
        return "示例已安装：${dest.absolutePath}"
    }

    fun uiJson(): JsonArray = buildJsonArray {
        enabled().forEach { p ->
            add(buildJsonObject {
                put("id", p.id)
                put("name", p.name)
                p.slot?.let { put("slot", it) }
                p.theme?.let { put("theme", it) }
                p.themeDark?.let { put("theme_dark", it) }
                val q = java.net.URLEncoder.encode(p.id, "UTF-8")
                p.css?.let { put("css", "/api/plugins/asset?id=$q&file=" + java.net.URLEncoder.encode(it, "UTF-8")) }
                p.js?.let { put("js", "/api/plugins/asset?id=$q&file=" + java.net.URLEncoder.encode(it, "UTF-8")) }
                p.html?.let { put("html", "/api/plugins/asset?id=$q&file=" + java.net.URLEncoder.encode(it, "UTF-8")) }
            })
        }
    }

    fun asset(id: String, rel: String): Asset? {
        val p = enabled().firstOrNull { it.id == id } ?: return null
        if (rel.isBlank() || rel.contains("..") || rel.startsWith("/") || rel.startsWith("\\")) return null
        val root = p.dir.canonicalFile
        val f = File(root, rel).canonicalFile
        if (!f.path.startsWith(root.path + File.separator) || !f.isFile) return null
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        val type = when (f.extension.lowercase()) {
            "js", "mjs" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "html", "htm" -> "text/html; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "svg" -> "image/svg+xml"
            else -> "text/plain; charset=utf-8"
        }
        return Asset(bytes, type)
    }

    private fun findManifest(root: File): File? {
        val direct = File(root, "plugin.json")
        if (direct.isFile) return direct
        return root.listFiles()?.filter { it.isDirectory }
            ?.mapNotNull { findManifest(it) }?.firstOrNull()
    }

    private fun loadOne(d: File): Info {
        val id = d.name
        val key = slug(d.name)
        val manifest = File(d, "plugin.json")
        if (!manifest.isFile) return Info(id, d.name, "", "", false, emptyList(), d, "缺少 plugin.json")
        val root = runCatching { Json.parseToJsonElement(manifest.readText()) as? JsonObject }.getOrNull()
            ?: return Info(id, d.name, "", "", false, emptyList(), d, "plugin.json 不是合法对象")
        val name = root["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: d.name
        val version = root["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val description = root["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val enabled = !File(d, ".disabled").isFile
        val errors = mutableListOf<String>()
        val used = HashSet<String>()
        val tools = (root["tools"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { raw ->
            val o = raw as? JsonObject ?: return@mapNotNull null
            val toolName = o["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (toolName.isBlank()) { errors += "工具缺少 name"; return@mapNotNull null }
            val h = o["http"] as? JsonObject
            val url = h?.get("url")?.jsonPrimitive?.contentOrNull
                ?: o["url"]?.jsonPrimitive?.contentOrNull
            if (url.isNullOrBlank()) {
                errors += "$toolName 需要 http.url（Android 不支持本地命令插件）"
                return@mapNotNull null
            }
            val params = o["parameters"] as? JsonObject ?: JsonObject(emptyMap())
            val req = LinkedHashSet<String>()
            (o["required"] as? JsonArray)?.forEach { it.jsonPrimitive.contentOrNull?.let(req::add) }
            params.forEach { (k, v) ->
                if ((v as? JsonObject)?.get("required")?.jsonPrimitive?.booleanOrNull == true) req += k
            }
            var exposed = "plugin_${key}_${slug(toolName)}".take(55)
            var n = 2
            while (!used.add(exposed)) exposed = ("plugin_${key}_${slug(toolName)}_${n++}").take(60)
            Tool(
                pluginId = key, pluginName = name, name = toolName, exposedName = exposed,
                description = o["description"]?.jsonPrimitive?.contentOrNull ?: "插件 $name 的工具 $toolName",
                url = url,
                method = (h?.get("method")?.jsonPrimitive?.contentOrNull ?: "POST").uppercase(),
                headers = h?.get("headers") as? JsonObject ?: JsonObject(emptyMap()),
                timeoutSec = (o["timeout_sec"]?.jsonPrimitive?.intOrNull ?: 30).coerceIn(1, 120),
                parameters = params, required = req.filter { params.containsKey(it) }, dir = d,
            )
        }
        val agent = root["agent"] as? JsonObject
        val instructions = (agent?.get("instructions")?.jsonPrimitive?.contentOrNull
            ?: root["instructions"]?.jsonPrimitive?.contentOrNull ?: "").trim()
        val uiObj = root["ui"] as? JsonObject
        fun uiFile(k: String): String? {
            val v = uiObj?.get(k)?.jsonPrimitive?.contentOrNull?.trim() ?: return null
            if (v.contains("..") || v.startsWith("/") || v.startsWith("\\")) {
                errors += "ui.$k 路径非法"; return null
            }
            if (!File(d, v).isFile) { errors += "ui.$k 文件不存在"; return null }
            return v
        }
        val ui = if (uiObj != null) Info(
            id, name, version, description, enabled, tools, d,
            error = errors.joinToString("；"), instructions = instructions,
            slot = uiObj["slot"]?.jsonPrimitive?.contentOrNull,
            theme = uiObj["theme"] as? JsonObject,
            themeDark = (uiObj["theme_dark"] ?: uiObj["dark"]) as? JsonObject,
            css = uiFile("css"), js = uiFile("js"), html = uiFile("html"),
        ) else Info(
            id, name, version, description, enabled, tools, d,
            error = errors.joinToString("；"), instructions = instructions,
        )
        return ui
    }

    private fun spec(t: Tool): ToolSpecification {
        val props = LinkedHashMap<String, JsonSchemaElement>()
        t.parameters.forEach { (k, raw) ->
            val o = raw as? JsonObject
            val type = o?.get("type")?.jsonPrimitive?.contentOrNull?.lowercase() ?: "string"
            val desc = o?.get("description")?.jsonPrimitive?.contentOrNull ?: ""
            props[k] = when (type) {
                "integer" -> JsonIntegerSchema.builder().description(desc).build()
                "number" -> JsonNumberSchema.builder().description(desc).build()
                "boolean" -> JsonBooleanSchema.builder().description(desc).build()
                "array" -> JsonArraySchema.builder().description(desc).items(JsonStringSchema.builder().build()).build()
                "object" -> JsonObjectSchema.builder().description(desc).build()
                else -> JsonStringSchema.builder().description(desc).build()
            }
        }
        val schema = JsonObjectSchema.builder().addProperties(props)
            .required(t.required.filter { props.containsKey(it) })
            .additionalProperties(false).build()
        return ToolSpecification.builder().name(t.exposedName)
            .description("[插件 ${t.pluginName}] ${t.description}").parameters(schema).build()
    }

    private fun slug(raw: String): String {
        val s = raw.trim().replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_')
        return s.ifBlank { "plugin" }.take(48)
    }
}
