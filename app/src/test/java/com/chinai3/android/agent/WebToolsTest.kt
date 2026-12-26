package com.chinai3.android.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web reading is only useful if the text that comes out is actually readable —
 * a naive tag-strip leaves JavaScript and CSS glued into the prose.
 */
class WebToolsTest {

    // ------------------------------------------------------------ html -> text

    @Test
    fun `scripts and styles never reach the output`() {
        val html = """
            <html><head>
              <style>body { color: red; } .x { display: none }</style>
              <script>var a = 1; alert("hi");</script>
            </head><body><p>正文在这里</p></body></html>
        """.trimIndent()
        val text = WebTools.htmlToText(html)
        assertTrue(text.contains("正文在这里"))
        assertFalse("css leaked: $text", text.contains("display"))
        assertFalse("js leaked: $text", text.contains("alert"))
    }

    @Test
    fun `block elements become line breaks`() {
        val html = "<div>第一行</div><div>第二行</div><p>第三行</p>"
        val lines = WebTools.htmlToText(html).lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf("第一行", "第二行", "第三行"), lines)
    }

    @Test
    fun `list items get a bullet`() {
        val text = WebTools.htmlToText("<ul><li>甲</li><li>乙</li></ul>")
        assertTrue(text.contains("- 甲"))
        assertTrue(text.contains("- 乙"))
    }

    @Test
    fun `entities are decoded`() {
        val text = WebTools.htmlToText("<p>A &amp; B &lt;tag&gt; &quot;q&quot; &#65;&nbsp;end</p>")
        assertTrue(text.contains("A & B <tag> \"q\" A end"))
    }

    @Test
    fun `comments are dropped`() {
        val text = WebTools.htmlToText("<p>keep</p><!-- secret --><p>also</p>")
        assertFalse(text.contains("secret"))
        assertTrue(text.contains("keep"))
    }

    @Test
    fun `excessive blank lines are collapsed`() {
        val text = WebTools.htmlToText("<p>a</p><div></div><div></div><div></div><p>b</p>")
        assertFalse("too many blank lines: '$text'", text.contains("\n\n\n"))
    }

    @Test
    fun `raw tags never survive`() {
        val text = WebTools.htmlToText("<div class='x'><span>hi</span></div>")
        assertFalse(text.contains("<"))
        assertFalse(text.contains("class="))
    }

    // --------------------------------------------------------------- bing rss

    private val rss = """
        <?xml version="1.0" encoding="utf-8" ?>
        <rss version="2.0"><channel>
        <item>
          <title>结果一</title>
          <link>https://example.com/a</link>
          <description>第一条摘要 &amp; 说明</description>
        </item>
        <item>
          <title><![CDATA[结果二]]></title>
          <link>https://example.com/b</link>
          <description><![CDATA[<b>第二条</b>摘要]]></description>
        </item>
        </channel></rss>
    """.trimIndent()

    @Test
    fun `bing rss is parsed into title link and snippet`() {
        val out = WebTools.parseBingRss(rss, 8)
        assertTrue(out.contains("结果一"))
        assertTrue(out.contains("https://example.com/a"))
        assertTrue("entity not decoded: $out", out.contains("第一条摘要 & 说明"))
    }

    @Test
    fun `cdata is unwrapped and inner markup stripped of nothing`() {
        val out = WebTools.parseBingRss(rss, 8)
        assertTrue(out.contains("结果二"))
        assertFalse("cdata markers leaked: $out", out.contains("CDATA"))
        assertFalse(out.contains("[CDATA["))
    }

    @Test
    fun `limit is respected`() {
        val out = WebTools.parseBingRss(rss, 1)
        assertTrue(out.contains("结果一"))
        assertFalse("limit ignored: $out", out.contains("结果二"))
    }

    @Test
    fun `empty rss yields empty string, not a crash`() {
        assertEquals("", WebTools.parseBingRss("<rss><channel></channel></rss>", 8))
    }

    // ------------------------------------------------ 服务商 API 搜索结果解析

    @Test
    fun `deepseek results become a numbered list with urls`() {
        val json = """
            {"results":[
              {"title":"杭州天气","url":"https://a.example/1","summary":"明天多云转晴",
               "snippet":"短摘要","content":"正文第一段"},
              {"title":"第二篇","url":"https://a.example/2","snippet":"没有 summary 时退到 snippet",
               "content":""}
            ]}
        """.trimIndent()
        val out = WebTools.parseSearchResults(json, 8)
        assertTrue(out, out.startsWith("1. 杭州天气"))
        assertTrue(out, out.contains("https://a.example/1"))
        // summary (600-800 chars, meant for the model) wins over snippet.
        assertTrue(out, out.contains("明天多云转晴"))
        assertFalse(out, out.contains("短摘要"))
        assertTrue(out, out.contains("2. 第二篇"))
        assertTrue(out, out.contains("没有 summary 时退到 snippet"))
    }

    @Test
    fun `an empty result list is an error, not an empty answer`() {
        val out = WebTools.parseSearchResults("""{"results":[]}""", 8)
        assertTrue(out, out.startsWith("ERROR:"))
    }

    @Test
    fun `malformed json is reported instead of throwing`() {
        val out = WebTools.parseSearchResults("<html>502 Bad Gateway</html>", 8)
        assertTrue(out, out.startsWith("ERROR:"))
        assertTrue(out, out.contains("JSON"))
    }

    @Test
    fun `the limit is respected`() {
        val json = """{"results":[
            {"title":"a","url":"u1"},{"title":"b","url":"u2"},{"title":"c","url":"u3"}]}"""
        val out = WebTools.parseSearchResults(json, 2)
        assertTrue(out, out.contains("2. b"))
        assertFalse(out, out.contains("3. c"))
    }
}
