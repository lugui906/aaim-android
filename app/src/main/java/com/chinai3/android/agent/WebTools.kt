package com.chinai3.android.agent

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

/**
 * Web reading for the agent: fetch a page as text, and search the web.
 *
 * Deliberately built on HttpURLConnection rather than OkHttp. OkHttp is already
 * on the classpath transitively, but adding it as a direct dependency caused
 * duplicate-class failures, and the JDK's HttpClient does not exist on Android
 * at all. HttpURLConnection is part of Android, so there is nothing to get wrong.
 *
 * Two backends, chosen in 设置 → 联网:
 *
 *  - **本机 (device)**: Bing's RSS endpoint for search, plus downloading and
 *    stripping pages here. Google/DuckDuckGo/Wikipedia are unreachable from
 *    this device's network; Bing (cn.bing.com) and Baidu are not, and Bing's
 *    RSS output is far more stable to parse than any search-results HTML.
 *  - **服务商 API (api)**: the provider's own servers do the work.
 *    DeepSeek exposes `POST /v1/tools/search` and `POST /v1/tools/fetch`, so both
 *    the search and the page fetch happen there (see
 *    https://api-docs.deepseek.com/zh-cn/api/search). Qwen/DashScope instead
 *    takes `enable_search: true` inside the chat completion, so for Qwen the
 *    model searches by itself and only 抓取 has to happen here.
 *
 * All calls BLOCK. Callers run them on Dispatchers.IO.
 */
object WebTools {

    private const val TAG = "WebTools"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    // ------------------------------------------------------------- api settings

    /**
     * Pushed in from AgentRuntime (see syncWebConfig). @Volatile because a
     * settings save happens on a different thread than a running tool call.
     */
    @Volatile var mode: String = "device"
    /** deepseek | qwen | custom */
    @Volatile var style: String = "deepseek"
    @Volatile var base: String = ""
    @Volatile var key: String = ""
    /** Qwen only: turbo | max | agent */
    @Volatile var strategy: String = "turbo"

    /**
     * Qwen puts `enable_search` inside the chat request instead of exposing a
     * search endpoint, so there is nothing for this class to call: the model
     * searches by itself. Only 抓取 remains local for Qwen.
     */
    private val providerSearchesInsideModel: Boolean get() = mode == "api" && style == "qwen"

    // ------------------------------------------------------------------ fetch

    /** @return readable text, or "ERROR: ..." */
    fun fetch(rawUrl: String): String {
        val url = normaliseUrl(rawUrl) ?: return "ERROR: 无效的网址：$rawUrl"
        // Qwen has no fetch endpoint on Chat Completions, so 抓取 stays here.
        // Everything else is handed to the provider's servers.
        if (mode == "api" && !providerSearchesInsideModel) {
            // No silent fallback to 本机: the user asked for API-side access, so a
            // failure has to be visible, not quietly fixed by scraping the page here.
            if (key.isBlank()) {
                return "ERROR: 联网方式设成了「服务商 API」但没填 Key。" +
                    "可以留空——留空时使用模型的 API Key；也可以切回「本机」。"
            }
            return fetchViaApi(url)
        }
        return fetchViaDevice(url)
    }

    private fun fetchViaDevice(url: String): String {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                setRequestProperty("Accept-Encoding", "gzip")
            }
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                return "ERROR: HTTP $code (${conn.responseMessage}) for $url"
            }
            val ctype = conn.contentType.orEmpty()
            val stream = conn.inputStream.let {
                if (conn.contentEncoding?.contains("gzip", true) == true) GZIPInputStream(it) else it
            }
            // NB: ByteArrayOutputStream.toString(Charset) is API 33 — use the
            // String constructor, which has always existed.
            val body = String(stream.use { readAll(it) }.toByteArray(), charsetOf(ctype))
            if (ctype.contains("json", true) || ctype.contains("xml", true) ||
                ctype.startsWith("text/plain")
            ) {
                return "$url\n(${ctype.trim()})\n\n$body"
            }
            if (!ctype.contains("html", true) && !ctype.startsWith("text/")) {
                return "ERROR: 不是可读文本（Content-Type: ${ctype.trim()}），无法作为网页解析。"
            }
            val text = htmlToText(body)
            if (text.isBlank()) return "ERROR: 页面没有可读文本（可能是纯 JS 渲染）：$url"
            "$url\n(${ctype.trim()})\n\n$text"
        } catch (t: Throwable) {
            Log.w(TAG, "fetch failed: $url", t)
            "ERROR: 抓取失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun normaliseUrl(raw: String): String? {
        val s = raw.trim().trim('"', '\'', '“', '”')
        if (s.isBlank()) return null
        val withScheme = when {
            s.startsWith("http://") || s.startsWith("https://") -> s
            s.startsWith("//") -> "https:$s"
            else -> "https://$s"
        }
        return runCatching { URL(withScheme); withScheme }.getOrNull()
    }

    /**
     * Read the whole response. No byte ceiling: a page that is cut in half is
     * worse than a long page, and the model can be told to read in ranges.
     */
    private fun readAll(input: java.io.InputStream): ByteArrayOutputStream {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out
    }

    private fun charsetOf(contentType: String): java.nio.charset.Charset =
        Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.get(1)
            ?.let { runCatching { java.nio.charset.Charset.forName(it.trim().trim('"')) }.getOrNull() }
            ?: Charsets.UTF_8

    // ----------------------------------------------------------------- search

    /** Search, through whichever backend the user chose. */
    fun search(query: String, limit: Int = 8): String {
        val q = query.trim()
        if (q.isBlank()) return "ERROR: 搜索词为空"
        if (providerSearchesInsideModel) {
            return "ERROR: 当前联网方式是「通义千问服务端搜索」——模型在回答时自己联网，" +
                "不需要调用 web_search。请直接回答，或改用 fetch_url 读取具体网址。"
        }
        if (mode == "api") {
            if (key.isBlank()) {
                return "ERROR: 联网方式设成了「服务商 API」但没填搜索 Key。" +
                    "可以留空——留空时使用模型的 API Key；也可以切回「本机」。"
            }
            return searchViaApi(q, limit)
        }
        return searchViaBingRss(q, limit)
    }

    /** Bing RSS, with the plain Bing host as a fallback. */
    private fun searchViaBingRss(q: String, limit: Int): String {
        val encoded = try {
            URLEncoder.encode(q, "UTF-8")
        } catch (t: Throwable) {
            return "ERROR: 无法编码搜索词"
        }
        val endpoints = listOf(
            "https://cn.bing.com/search?q=$encoded&format=rss&count=${limit * 2}",
            "https://www.bing.com/search?q=$encoded&format=rss&count=${limit * 2}",
        )
        var last = ""
        for (ep in endpoints) {
            val xml = try {
                val conn = (URL(ep).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 25_000
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                }
                if (conn.responseCode !in 200..299) {
                    last = "HTTP ${conn.responseCode}"
                    continue
                }
                conn.inputStream.use { readAll(it) }.toByteArray().toString(Charsets.UTF_8)
            } catch (t: Throwable) {
                last = "${t.javaClass.simpleName}: ${t.message}"
                continue
            }
            val parsed = parseBingRss(xml, limit)
            if (parsed.isNotBlank()) return parsed
            last = "no results parsed"
        }
        return "ERROR: 搜索失败（$last）。可以直接用 fetch_url 打开具体网址。"
    }

    internal fun parseBingRss(xml: String, limit: Int): String {
        val items = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
        val sb = StringBuilder()
        var n = 0
        for (item in items) {
            if (n >= limit) break
            val body = item.groupValues[1]
            val title = tag(body, "title") ?: continue
            val link = tag(body, "link").orEmpty()
            val desc = tag(body, "description").orEmpty()
            n++
            sb.append(n).append(". ").append(title.trim()).append('\n')
            if (link.isNotBlank()) sb.append("   ").append(link.trim()).append('\n')
            if (desc.isNotBlank()) sb.append("   ").append(desc.trim()).append('\n')
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    private fun tag(block: String, name: String): String? {
        val m = Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(block)
            ?: return null
        var v = m.groupValues[1]
        v = Regex("<!\\[CDATA\\[(.*?)]]>", RegexOption.DOT_MATCHES_ALL)
            .find(v)?.groupValues?.get(1) ?: v
        return decodeEntities(v)
    }

    // ------------------------------------------------------------ api backend

    /**
     * DeepSeek shape: the key is the model's own key by default, and the tools
     * live under /v1/tools on the same host. A custom base URL can point at any
     * proxy that implements the same two endpoints.
     */
    private fun apiBase(default: String = "https://api.deepseek.com"): String =
        (if (base.isBlank()) default else base).trimEnd('/')

    private fun authHeaders(): Map<String, String> = mapOf("Authorization" to "Bearer $key")

    /**
     * POST /v1/tools/search — see api-docs.deepseek.com/zh-cn/api/search.
     *
     * `need_content` is on: one round trip returns the page text as well, which
     * is what the agent would otherwise spend a second fetch_url call on.
     */
    private fun searchViaApi(q: String, limit: Int): String {
        val url = apiBase() + "/v1/tools/search"
        val body = buildJson {
            put("query", q)
            put("count", limit.coerceIn(1, 50))
            put("need_content", true)
        }
        val raw = httpPost(url, body, authHeaders())
            ?: return "ERROR: 搜索接口请求失败（$url）。请检查 设置 → 联网 里的地址和 Key。"
        return parseSearchResults(raw, limit)
    }

    /**
     * DeepSeek `results[]` -> the text the model reads.
     *
     * Kept separate from the HTTP call so the shape can be tested without a
     * network (see WebToolsTest).
     */
    internal fun parseSearchResults(raw: String, limit: Int): String {
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return "ERROR: 搜索接口返回的不是 JSON：${raw.take(200)}"
        val arr = runCatching { root["results"]?.jsonArray }.getOrNull()
            ?: return "ERROR: 搜索接口没有返回 results：${raw.take(200)}"

        val sb = StringBuilder()
        var n = 0
        for (el in arr) {
            if (n >= limit) break
            val o = runCatching { el.jsonObject }.getOrNull() ?: continue
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val link = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            // summary is the 600-800 char blurb meant for the model; snippet is
            // the 100-200 char one meant for a UI. Prefer summary.
            val desc = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isBlank() && link.isBlank()) continue
            n++
            sb.append(n).append(". ").append(title.trim()).append('\n')
            if (link.isNotBlank()) sb.append("   ").append(link.trim()).append('\n')
            if (desc.isNotBlank()) {
                sb.append("   ").append(desc.trim().replace(Regex("\\s+"), " ")).append('\n')
            }
            if (content.isNotBlank()) {
                sb.append("   正文：")
                    .append(content.trim().replace(Regex("\\s+"), " ")).append('\n')
            }
            sb.append('\n')
        }
        return if (n == 0) "ERROR: 搜索没有结果" else sb.toString().trim()
    }

    /** DeepSeek Search API 图片搜索：text_to_image / image_to_image（可带 region 与 base64 图片）。 */
    fun imageSearch(
        mode: String,
        query: String,
        imageBase64: String = "",
        imageUrl: String = "",
        regionJson: String = "",
        count: Int = 10,
    ): String {
        if (mode != "text_to_image" && mode != "image_to_image") return "ERROR: mode 只能是 text_to_image 或 image_to_image"
        if (mode == "text_to_image" && query.isBlank()) return "ERROR: 以文搜图必须提供 query"
        if (mode == "image_to_image" && ((imageBase64.isBlank()) == (imageUrl.isBlank()))) {
            return "ERROR: 以图搜图必须且只能传 image_path 或 image_url 之一"
        }
        val body = buildJson {
            put("type", mode)
            if (query.isNotBlank()) put("query", query.take(10_000))
            put("count", count.coerceIn(1, 50))
            put("need_content", false)
            if (mode == "image_to_image") {
                val img = buildJsonObject {
                    if (imageUrl.isNotBlank()) put("url", imageUrl.take(8192)) else put("base64", imageBase64)
                    if (regionJson.isNotBlank()) {
                        val r = runCatching {
                            Json.parseToJsonElement(regionJson).jsonObject
                        }.getOrNull()
                        if (r != null) {
                            val x0 = r["x_min"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                            val y0 = r["y_min"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                            val x1 = r["x_max"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 1.0
                            val y1 = r["y_max"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 1.0
                            if (x0 in 0.0..1.0 && y0 in 0.0..1.0 && x1 in 0.0..1.0 && y1 in 0.0..1.0 && x1 > x0 && y1 > y0) {
                                put("region", buildJsonObject {
                                    put("x_min", x0); put("y_min", y0); put("x_max", x1); put("y_max", y1)
                                })
                            }
                        }
                    }
                }
                put("image", img)
            }
        }
        val url = apiBase() + "/v1/tools/search"
        val raw = httpPost(url, body, authHeaders())
            ?: return "ERROR: 图片搜索接口请求失败（$url）"
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return "ERROR: 搜索接口返回的不是 JSON：${raw.take(200)}"
        val arr = runCatching { root["results"]?.jsonArray ?: kotlinx.serialization.json.JsonArray(emptyList()) }.getOrElse { kotlinx.serialization.json.JsonArray(emptyList()) }
        if (arr.isEmpty()) return "（无匹配图片）"
        val sb = StringBuilder("图片搜索（${if (mode == "text_to_image") "以文搜图" else "以图搜图"}，${arr.size} 条；临时图片链接 7 天有效）：\n")
        var n = 0
        for (el in arr) {
            if (n >= count.coerceIn(1, 50)) break
            val o = runCatching { el.jsonObject }.getOrNull() ?: continue
            val img = o["image"] as? kotlinx.serialization.json.JsonObject
            fun f(k: String) = img?.get(k)?.jsonPrimitive?.contentOrNull.orEmpty()
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val link = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val desc = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            val pic = f("url").ifBlank { f("originurl") }
            val alt = f("image_alt")
            if (pic.isBlank() && title.isBlank() && link.isBlank()) continue
            n++
            sb.append(n).append(". ").append(title.ifBlank { alt }).append('\n')
            if (pic.isNotBlank()) sb.append("   图片：").append(pic).append('\n')
            if (alt.isNotBlank() && title.isNotBlank()) sb.append("   替代文字：").append(alt).append('\n')
            if (link.isNotBlank()) sb.append("   来源：").append(link).append('\n')
            if (desc.isNotBlank()) sb.append("   摘要：").append(desc.replace(Regex("\\s+"), " ").take(300)).append('\n')
            sb.append('\n')
        }
        if (n == 0) return "（无匹配图片）"
        return sb.toString().trim() + "\n\n[Search API 文本/图片搜索同价：¥5 / 1000 次成功请求]"
    }

    /** POST /v1/tools/fetch — returns the page as Markdown, already stripped. */
    private fun fetchViaApi(url: String): String {
        val endpoint = apiBase() + "/v1/tools/fetch"
        val raw = httpPost(endpoint, buildJson { put("url", url) }, authHeaders())
            ?: return "ERROR: 抓取接口请求失败（$url）"
        val o = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return "ERROR: 抓取接口返回的不是 JSON：${raw.take(200)}"
        val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val text = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (text.isBlank()) return "ERROR: 抓取接口没取到正文：$url"
        return "$url\n" + (if (title.isBlank()) "(API 抓取)" else "($title · API 抓取)") + "\n\n$text"
    }

    private fun buildJson(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        buildJsonObject(block).toString()

    /** POST JSON; @return body, or null on failure. */
    private fun httpPost(url: String, body: String, headers: Map<String, String>): String? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "gzip")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching {
                    String(conn.errorStream?.use { readAll(it) }?.toByteArray() ?: ByteArray(0), Charsets.UTF_8)
                }.getOrDefault("")
                Log.w(TAG, "POST $url -> HTTP $code $err")
                return null
            }
            val stream = conn.inputStream.let {
                if (conn.contentEncoding?.contains("gzip", true) == true) GZIPInputStream(it) else it
            }
            String(stream.use { readAll(it) }.toByteArray(), Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "POST $url failed", t)
            null
        }
    }

    // ------------------------------------------------------------- html -> text

    internal fun htmlToText(html: String): String {
        var s = html
        // Drop everything that never renders as prose.
        s = Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(s, " ")
        s = Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(s, " ")
        s = Regex("<noscript[^>]*>.*?</noscript>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(s, " ")
        s = Regex("<svg[^>]*>.*?</svg>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(s, " ")
        s = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL).replace(s, " ")
        // Block boundaries become line breaks.
        s = Regex("(?i)<br\\s*/?>").replace(s, "\n")
        s = Regex("(?i)</(p|div|li|tr|h[1-6]|section|article|header|footer|blockquote|pre)>")
            .replace(s, "\n")
        s = Regex("(?i)<(h[1-6])[^>]*>").replace(s, "\n")
        s = Regex("(?i)<li[^>]*>").replace(s, "\n- ")
        s = Regex("(?i)<td[^>]*>").replace(s, "\t")
        s = Regex("<[^>]+>").replace(s, "")
        s = decodeEntities(s)
        // Tidy whitespace without destroying paragraph structure.
        s = s.replace('\u00A0', ' ')
            .replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
        return s.trim()
    }

    internal fun decodeEntities(s: String): String {
        var out = s
            .replace("&nbsp;", " ").replace("&ensp;", " ").replace("&emsp;", " ")
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&mdash;", "—").replace("&ndash;", "–")
            .replace("&hellip;", "…").replace("&middot;", "·")
            .replace("&amp;", "&")
        out = Regex("&#(\\d+);").replace(out) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        return out
    }
}
