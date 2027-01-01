package com.sonovel.android.engine

import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegadoRuleEngineTest {

    @Test
    fun detectsRssBookmarkVsBookSource() {
        val rssObj = JSONObject(
            """
            {
              "sourceName": "源仓库",
              "sourceUrl": "http://www.yckceo.vip",
              "enabled": true,
              "singleUrl": true
            }
            """.trimIndent()
        )
        assertTrue(LegadoRuleEngine.isRssSourceObject(rssObj))
        assertFalse(LegadoRuleEngine.isLegadoBookSource(rssObj))
    }

    @Test
    fun convertsLegadoBookSourceWithPostAndCharset() {
        val raw = JSONObject(
            """
            {
              "bookSourceName": "测试小说站",
              "bookSourceUrl": "https://example.com",
              "bookSourceGroup": "小说",
              "bookSourceType": 0,
              "enabled": true,
              "searchUrl": "/search.php,{\"method\":\"POST\",\"body\":\"searchkey={{key}}&submit=\",\"charset\":\"gbk\"}",
              "ruleSearch": {
                "bookList": "class.result-list@class.item",
                "name": "tag.a.0@text",
                "author": "class.author@text##作者：",
                "bookUrl": "tag.a.0@href"
              },
              "ruleBookInfo": {
                "tocUrl": "class.more@href"
              },
              "ruleToc": {
                "chapterList": "#list dd!0@a",
                "chapterName": "text",
                "chapterUrl": "href"
              },
              "ruleContent": {
                "content": "id.content@html",
                "replaceRegex": "##请记住本站域名##"
              }
            }
            """.trimIndent()
        )

        assertTrue(LegadoRuleEngine.isLegadoBookSource(raw))
        val parsed = LegadoRuleEngine.convertBookSource(raw)
        assertNotNull(parsed)
        val canonical = parsed!!.canonicalJson
        assertEquals("legado", canonical.getString("engineFormat"))
        assertEquals("测试小说站", canonical.getString("name"))
        val search = canonical.getJSONObject("search")
        assertEquals("https://example.com/search.php", search.getString("url"))
        assertEquals("post", search.getString("method"))
        assertEquals("gbk", search.getString("charset"))
        assertEquals("searchkey={{key}}&submit=", search.getString("bodyTemplate"))
        assertEquals("#list dd!0@a", canonical.getJSONObject("toc").getString("item"))
    }

    @Test
    fun skipsAudioOrComicSources() {
        val audio = JSONObject(
            """
            {
              "bookSourceName": "听书网",
              "bookSourceUrl": "https://audio.example.com",
              "bookSourceType": 1,
              "searchUrl": "/s?k={{key}}",
              "ruleSearch": {"bookList": ".item", "name": "a@text"},
              "ruleToc": {"chapterList": "#list a"},
              "ruleContent": {"content": "#audio@src"}
            }
            """.trimIndent()
        )
        assertNull(LegadoRuleEngine.convertBookSource(audio))
    }

    @Test
    fun evaluatesLegadoHtmlSelectorsRegexAndExclusions() {
        val html = """
            <html><body>
              <div class="result-list">
                <div class="item">
                  <a href="/book/101.html">所罗门的伪证</a>
                  <span class="author">作者：宫部美雪</span>
                </div>
              </div>
              <div id="list">
                <dd><a href="/book/101/latest.html">最新章节提示</a></dd>
                <dd><a href="/book/101/1.html">第一章</a></dd>
                <dd><a href="/book/101/2.html">第二章</a></dd>
              </div>
              <div id="content">
                <p>第一段正文。</p>
                <p>请记住本站域名，第二段正文。</p>
              </div>
            </body></html>
        """.trimIndent()

        val rows = LegadoRuleEngine.selectRows(html, "https://example.com", "class.result-list@class.item")
        assertEquals(1, rows.size)
        val row = rows.first()
        assertEquals("所罗门的伪证", LegadoRuleEngine.evaluateField(row, "tag.a.0@text", "https://example.com"))
        assertEquals("宫部美雪", LegadoRuleEngine.evaluateField(row, "class.author@text##作者：", "https://example.com"))
        assertEquals("/book/101.html", LegadoRuleEngine.evaluateField(row, "tag.a.0@href", "https://example.com"))

        // Exclude index 0 header row (`!0`)
        val chapters = LegadoRuleEngine.selectRows(html, "https://example.com", "#list dd!0@a")
        assertEquals(2, chapters.size)
        assertEquals("第一章", LegadoRuleEngine.evaluateField(chapters[0], "text", "https://example.com"))

        // Fallback `||` and CSS `@css:`
        val docNode = LegadoRuleEngine.RowNode.Html(Jsoup.parse(html, "https://example.com"))
        val contentHtml = LegadoRuleEngine.evaluateField(docNode, "#missing||@css:#content@html", "https://example.com", asHtml = true)
        val cleaned = LegadoRuleEngine.applyReplaceRegex(contentHtml, "##请记住本站域名，##")
        assertTrue(cleaned.contains("第一段正文"))
        assertTrue(!cleaned.contains("请记住本站域名，"))
    }

    @Test
    fun evaluatesJsonPathBookListAndFields() {
        val jsonBody = """
            {
              "code": 0,
              "data": {
                "books": [
                  {"title": "盘龙", "writer": "我吃西红柿", "id": "42"}
                ]
              }
            }
        """.trimIndent()

        val rows = LegadoRuleEngine.selectRows(jsonBody, "https://api.example.com", "$.data.books[*]")
        assertEquals(1, rows.size)
        val row = rows.first()
        assertEquals("盘龙", LegadoRuleEngine.evaluateField(row, "$.title", "https://api.example.com"))
        assertEquals("我吃西红柿", LegadoRuleEngine.evaluateField(row, "writer", "https://api.example.com"))
    }
}
