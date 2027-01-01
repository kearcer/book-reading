package com.sonovel.android.engine

import android.content.Context
import android.util.Base64
import com.sonovel.android.model.BookSearchItem
import com.sonovel.android.model.SearchResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.io.File
import java.net.URL
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

/**
 * Native on-device book search & download engine executing SoNovel JSON rules directly
 * with OkHttp + Jsoup + Rhino, requiring zero Termux or external server setup.
 */
class NativeBookEngine(private val context: Context) {

    private val dispatcher = Dispatcher().apply {
        maxRequests = 48
        maxRequestsPerHost = 16
    }

    private val client = OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectionPool(ConnectionPool(20, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val rules: List<SourceRule> by lazy { loadBundledRules() }

    fun sourceCount(): Int = rules.count { !it.disabled && it.search != null && !it.search.disabled }

    suspend fun search(keyword: String): SearchResponse = withContext(Dispatchers.IO) {
        val activeRules = rules.filter { !it.disabled && it.search != null && !it.search.disabled }
        val gate = Semaphore(14)
        val errors = mutableListOf<String>()

        val rawResults = coroutineScope {
            activeRules.map { rule ->
                async {
                    gate.withPermit {
                        withTimeoutOrNull(9_500L) {
                            runCatching { searchSingleSource(rule, keyword) }
                                .onFailure { err ->
                                    synchronized(errors) {
                                        errors.add("${rule.name}: ${err.message ?: "请求失败"}")
                                    }
                                }
                                .getOrDefault(emptyList())
                        } ?: run {
                            synchronized(errors) { errors.add("${rule.name}: 搜索超时") }
                            emptyList()
                        }
                    }
                }
            }.awaitAll().flatten()
        }

        val tokens = keyword.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val kwLower = keyword.trim().lowercase()

        val filtered = rawResults.mapNotNull { item ->
            val score = matchScore(item.bookName, item.author, kwLower, tokens)
            if (score > 0) item to score else null
        }.sortedWith(
            compareByDescending<Pair<BookSearchItem, Int>> { it.second }
                .thenBy { it.first.bookName.length }
        ).map { it.first }

        SearchResponse(items = filtered, errors = errors.take(4))
    }

    private fun matchScore(
        bookName: String,
        author: String,
        kwLower: String,
        tokens: List<String>,
    ): Int {
        val title = bookName.trim().lowercase()
        val auth = author.trim().lowercase()
        if (title.isBlank()) return 0

        if (title == kwLower) return 1000
        if (auth == kwLower) return 900
        if (title.contains(kwLower)) return 800
        if (auth.contains(kwLower)) return 700

        val combined = "$title $auth"
        if (tokens.size > 1 && tokens.all { combined.contains(it) }) {
            return 600
        }
        if (tokens.any { it.length >= 2 && (title.contains(it) || auth.contains(it)) }) {
            return 450
        }

        val titleChars = kwLower.toSet().filter { !it.isWhitespace() }
        if (titleChars.isEmpty()) return 0
        val overlapTitle = titleChars.count { title.contains(it) }.toDouble() / titleChars.size
        val overlapAuth = titleChars.count { auth.contains(it) }.toDouble() / titleChars.size
        val bestOverlap = maxOf(overlapTitle, overlapAuth)
        return if (bestOverlap >= 0.55) (bestOverlap * 300).toInt() else 0
    }

    suspend fun downloadBook(
        item: BookSearchItem,
        outputDir: File,
        format: String,
        onProgress: suspend (message: String, current: Int, total: Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val ruleId = item.rawJson.optInt("ruleId", -1)
        val rule = rules.firstOrNull { it.id == ruleId }
            ?: rules.firstOrNull { it.name == item.sourceName }
            ?: throw IllegalStateException("未找到对应书源规则：${item.sourceName}")

        onProgress("正在获取书籍目录...", 0, 100)
        val bookUrl = item.url
        val bookHtml = fetchHtml(bookUrl, referer = rule.url, timeoutSec = rule.chapter.timeoutSec)
        val bookDoc = Jsoup.parse(bookHtml, bookUrl)

        val resolvedBookName = extractField(bookDoc, rule.book.bookName, asHtml = false)
            .ifBlank { item.bookName }
            .ifBlank { "未命名书籍" }
        val resolvedAuthor = extractField(bookDoc, rule.book.author, asHtml = false)
            .ifBlank { item.author }
            .ifBlank { "未知作者" }
        val intro = runCatching { extractField(bookDoc, rule.book.intro, asHtml = false) }.getOrDefault("")

        val tocEntries = fetchToc(rule, bookUrl, bookDoc)
        if (tocEntries.isEmpty()) {
            throw IllegalStateException("未解析到任何章节，请尝试切换其他书源")
        }

        val total = tocEntries.size
        onProgress("《$resolvedBookName》共 $total 章，开始下载...", 0, total)

        val concurrency = rule.crawl.concurrency.coerceIn(2, 12)
        val gate = Semaphore(concurrency)
        val completed = AtomicInteger(0)
        val perRequestDelay = when {
            rule.crawl.minIntervalMs <= 100L -> 0L
            rule.crawl.minIntervalMs <= 400L -> 50L
            else -> rule.crawl.minIntervalMs.coerceAtMost(500L)
        }

        val chapters = coroutineScope {
            tocEntries.map { entry ->
                async {
                    gate.withPermit {
                        if (perRequestDelay > 0L) {
                            delay(perRequestDelay)
                        }
                        val content = fetchChapterWithRetry(rule, entry, tocEntries)
                        val done = completed.incrementAndGet()
                        if (done == total || done % 10 == 0) {
                            onProgress("正在下载《$resolvedBookName》...", done, total)
                        }
                        content
                    }
                }
            }.awaitAll().sortedBy { it.index }
        }

        val actualFmt = if (format.lowercase() == "txt") "txt" else "epub"
        onProgress("正在打包生成 ${actualFmt.uppercase()}...", total, total)
        val cleanTitle = sanitizeFilename(resolvedBookName)
        val cleanAuthor = sanitizeFilename(resolvedAuthor)
        val outName = if (cleanAuthor.isNotBlank() && cleanAuthor != "未知作者" && cleanAuthor != "-") {
            "$cleanTitle($cleanAuthor).$actualFmt"
        } else {
            "$cleanTitle.$actualFmt"
        }
        val outFile = File(outputDir, outName)
        if (actualFmt == "txt") {
            EpubBuilder.writeTxt(outFile, resolvedBookName, resolvedAuthor, intro, chapters)
        } else {
            EpubBuilder.writeEpub(outFile, resolvedBookName, resolvedAuthor, intro, chapters)
        }
        outFile
    }

    private fun searchSingleSource(rule: SourceRule, keyword: String): List<BookSearchItem> {
        val search = rule.search ?: return emptyList()
        val html = if (search.method.equals("post", ignoreCase = true)) {
            postSearch(search.url, search.data, keyword, search.cookies, rule.url, search.timeoutSec)
        } else {
            val encodedKw = java.net.URLEncoder.encode(keyword, "UTF-8")
            val reqUrl = search.url.replace("%s", encodedKw)
            fetchHtml(reqUrl, referer = rule.url, cookies = search.cookies, timeoutSec = search.timeoutSec)
        }

        val doc = Jsoup.parse(html, search.url)
        val rows = doc.select(search.result)
        val out = mutableListOf<BookSearchItem>()
        for (row in rows) {
            val nameEl = selectFirstIgnoringScript(row, search.bookName)
            val bookName = extractElementField(row, search.bookName)
            if (bookName.isBlank()) continue

            val href = nameEl?.attr("href").orEmpty()
                .ifBlank { if (row.tagName() == "a") row.attr("href") else "" }
                .ifBlank { row.selectFirst("a")?.attr("href").orEmpty() }
            val fullUrl = resolveUrl(search.url, href)
            if (fullUrl.isBlank()) continue

            val author = extractElementField(row, search.author).ifBlank { "-" }
            val latest = extractElementField(row, search.latestChapter).ifBlank { "-" }
            val updated = extractElementField(row, search.lastUpdateTime).ifBlank { "-" }

            val raw = JSONObject()
                .put("ruleId", rule.id)
                .put("bookName", bookName)
                .put("author", author)
                .put("url", fullUrl)

            out.add(
                BookSearchItem(
                    engine = "native",
                    bookName = bookName,
                    author = author,
                    latestChapter = latest,
                    lastUpdateTime = updated,
                    sourceName = rule.name,
                    url = fullUrl,
                    rawJson = raw,
                )
            )
            if (out.size >= 15) break
        }
        return out
    }

    private fun fetchToc(rule: SourceRule, bookUrl: String, bookDoc: Document): List<ChapterEntry> {
        val toc = rule.toc
        var currentUrl = bookUrl
        var currentDoc = bookDoc

        if (toc.url.isNotBlank() && rule.book.url.isNotBlank()) {
            val matcher = Pattern.compile(rule.book.url).matcher(bookUrl)
            if (matcher.find() && matcher.groupCount() >= 1) {
                val bookId = matcher.group(1) ?: ""
                if (bookId.isNotBlank()) {
                    currentUrl = toc.url.replace("%s", bookId)
                    val html = fetchHtml(currentUrl, referer = bookUrl, timeoutSec = rule.chapter.timeoutSec)
                    currentDoc = Jsoup.parse(html, currentUrl)
                }
            }
        }

        val tocBaseUri = if (toc.baseUri.isNotBlank() && rule.book.url.isNotBlank()) {
            val m = Pattern.compile(rule.book.url).matcher(bookUrl)
            if (m.find() && m.groupCount() >= 1) toc.baseUri.replace("%s", m.group(1) ?: "") else currentUrl
        } else {
            currentUrl
        }

        val entries = mutableListOf<ChapterEntry>()
        val seenUrls = HashSet<String>()
        val visitedPages = HashSet<String>()
        var pageCount = 0

        while (pageCount < 50) {
            pageCount++
            visitedPages.add(currentUrl)

            val docForItems = if (toc.list.isNotBlank()) {
                val rewrittenHtml = evaluateRuleChain(currentDoc.outerHtml(), currentDoc, toc.list, rawHtml = true)
                Jsoup.parse(rewrittenHtml, tocBaseUri)
            } else {
                currentDoc
            }

            for (el in docForItems.select(toc.item)) {
                val href = el.attr("href").trim()
                val title = el.text().trim()
                if (href.isBlank() || title.isBlank() || href.startsWith("javascript")) continue
                val absUrl = resolveUrl(tocBaseUri, href)
                if (absUrl.isNotBlank() && seenUrls.add(absUrl)) {
                    entries.add(ChapterEntry(entries.size, title, absUrl))
                }
            }

            if (toc.nextPage.isBlank()) break
            val nextUrl = findNextTocPage(currentDoc, toc.nextPage, currentUrl, visitedPages) ?: break
            currentUrl = nextUrl
            val nextHtml = fetchHtml(currentUrl, referer = bookUrl, timeoutSec = rule.chapter.timeoutSec)
            currentDoc = Jsoup.parse(nextHtml, currentUrl)
        }

        val ordered = if (toc.isDesc) entries.reversed() else entries
        return ordered.mapIndexed { idx, entry -> entry.copy(index = idx) }
    }

    private fun findNextTocPage(
        doc: Document,
        nextPageExpr: String,
        currentUrl: String,
        visitedPages: Set<String>,
    ): String? {
        val candidates = doc.select(nextPageExpr)
        if (candidates.isEmpty()) return null
        if (nextPageExpr.contains("select")) {
            for (opt in candidates) {
                val v = opt.attr("value").ifBlank { opt.attr("href") }
                val u = resolveUrl(currentUrl, v)
                if (u.isNotBlank() && u !in visitedPages) return u
            }
            return null
        }
        val first = candidates.first() ?: return null
        val href = first.attr("href").ifBlank { first.attr("value") }
        val resolved = resolveUrl(currentUrl, href)
        return if (resolved.isNotBlank() && resolved !in visitedPages) resolved else null
    }

    private suspend fun fetchChapterWithRetry(
        rule: SourceRule,
        entry: ChapterEntry,
        allEntries: List<ChapterEntry>,
    ): ChapterContent {
        val nextChapterUrl = allEntries.getOrNull(entry.index + 1)?.url
        var lastError: Throwable? = null
        val attempts = rule.crawl.maxAttempts.coerceIn(1, 4)

        for (attempt in 1..attempts) {
            try {
                return fetchChapterOnce(rule, entry, nextChapterUrl)
            } catch (err: Throwable) {
                lastError = err
                if (attempt < attempts) {
                    delay(rule.crawl.retryMinIntervalMs.coerceIn(400, 3000))
                }
            }
        }
        return ChapterContent(
            index = entry.index,
            title = entry.title,
            paragraphs = listOf("【章节下载失败：${lastError?.message ?: "网络异常"}】"),
        )
    }

    private fun fetchChapterOnce(
        rule: SourceRule,
        entry: ChapterEntry,
        nextChapterUrl: String?,
    ): ChapterContent {
        val chRule = rule.chapter
        val paragraphs = mutableListOf<String>()
        var pageUrl = entry.url
        val visited = HashSet<String>()
        var finalTitle = entry.title

        for (pageIdx in 0 until 10) {
            if (!visited.add(pageUrl)) break
            val html = fetchHtml(pageUrl, referer = entry.url, timeoutSec = chRule.timeoutSec)
            val doc = Jsoup.parse(html, pageUrl)

            if (pageIdx == 0 && chRule.title.isNotBlank()) {
                val parsedTitle = extractField(doc, chRule.title, asHtml = false)
                if (parsedTitle.isNotBlank()) finalTitle = parsedTitle
            }

            val pageParagraphs = extractChapterParagraphs(doc, chRule)
            paragraphs.addAll(pageParagraphs)

            val nextUrl = resolveNextChapterPage(doc, chRule, pageUrl, nextChapterUrl, visited)
                ?: break
            pageUrl = nextUrl
        }

        return ChapterContent(index = entry.index, title = finalTitle, paragraphs = paragraphs)
    }

    private fun extractChapterParagraphs(doc: Document, chRule: ChapterRule): List<String> {
        val contentExpr = chRule.content
        val rawText = if (contentExpr.contains("@js:") || contentExpr.contains("@java:")) {
            val selector = contentExpr.substringBefore("@js:").substringBefore("@java:").trim()
            val selected = if (selector.isNotBlank()) doc.select(selector) else null
            val baseInput = if (selected != null && selected.isNotEmpty()) {
                if (chRule.filterTag.isNotBlank()) selected.select(chRule.filterTag).remove()
                selected.outerHtml()
            } else {
                doc.outerHtml()
            }
            val evaluated = evaluateRuleChain(baseInput, doc, contentExpr, rawHtml = true)
            htmlToLines(evaluated, chRule)
        } else {
            val elements = doc.select(contentExpr)
            if (elements.isEmpty()) return emptyList()
            val clone = elements.clone()
            if (chRule.filterTag.isNotBlank()) {
                clone.select(chRule.filterTag).remove()
            }
            if (chRule.paragraphTagClosed && clone.size > 1) {
                clone.map { it.text().trim() }.filter { it.isNotBlank() }
            } else {
                val combinedHtml = clone.joinToString("\n") { it.html() }
                htmlToLines(combinedHtml, chRule)
            }
        }

        val filterRegex = chRule.filterTxt.takeIf { it.isNotBlank() }?.let {
            runCatching { Regex(it, RegexOption.DOT_MATCHES_ALL) }.getOrNull()
        }

        return rawText.mapNotNull { line ->
            var cleaned = line.replace('\u00A0', ' ').trim()
            if (filterRegex != null) {
                cleaned = filterRegex.replace(cleaned, "").trim()
            }
            cleaned.takeIf { it.isNotBlank() }
        }
    }

    private fun htmlToLines(htmlOrText: String, chRule: ChapterRule): List<String> {
        var working = htmlOrText
        if (!chRule.paragraphTagClosed) {
            val sep = chRule.paragraphTag.ifBlank { "<br>+" }
            working = working.replace(Regex(sep, RegexOption.IGNORE_CASE), "\n")
        }
        working = working
            .replace(Regex("</(p|div|li|h[1-6])>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        val text = Jsoup.parse(working).wholeText()
        return text.lines().map { it.trim() }.filter { it.isNotBlank() }
    }

    private fun resolveNextChapterPage(
        doc: Document,
        chRule: ChapterRule,
        currentUrl: String,
        nextChapterUrl: String?,
        visited: Set<String>,
    ): String? {
        if (chRule.nextPageInJs.isNotBlank()) {
            val res = extractField(doc, chRule.nextPageInJs, asHtml = true).trim()
            if (res.isBlank() || res == "END") return null
            val abs = resolveUrl(currentUrl, res)
            if (abs.isBlank() || abs in visited || abs == nextChapterUrl) return null
            return abs
        }

        if (chRule.nextPage.isBlank()) return null
        val nextEl = doc.selectFirst(chRule.nextPage) ?: return null
        val text = nextEl.text().trim()
        if (text.contains("下一章") || text.contains("目录")) return null
        val href = nextEl.attr("href").trim()
        if (href.isBlank() || href.startsWith("javascript")) return null
        val abs = resolveUrl(currentUrl, href)
        if (abs.isBlank() || abs in visited || abs == nextChapterUrl) return null

        // If the rule didn't indicate multi-page pagination via URL suffix (_2.html), ensure
        // it actually belongs to the same chapter stem rather than jumping to the next chapter.
        val curStem = currentUrl.substringAfterLast('/').substringBefore('.').substringBefore('_')
        val nextStem = abs.substringAfterLast('/').substringBefore('.').substringBefore('_')
        return if (curStem.isNotBlank() && curStem == nextStem) abs else null
    }

    private fun postSearch(
        url: String,
        dataTemplate: String,
        keyword: String,
        cookies: String,
        referer: String,
        timeoutSec: Long,
    ): String {
        val formBuilder = FormBody.Builder(Charsets.UTF_8)
        val trimmed = dataTemplate.trim().removePrefix("{").removeSuffix("}")
        if (trimmed.isNotBlank()) {
            for (pair in trimmed.split(",")) {
                val idx = pair.indexOf(':')
                if (idx <= 0) continue
                val key = pair.substring(0, idx).trim().trim('"', '\'')
                val rawVal = pair.substring(idx + 1).trim().trim('"', '\'')
                val value = rawVal.replace("%s", keyword)
                formBuilder.add(key, value)
            }
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .post(formBuilder.build())
        if (cookies.isNotBlank()) {
            reqBuilder.header("Cookie", formatCookieHeader(cookies))
        }

        val callClient = if (timeoutSec != 20L) {
            client.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS).build()
        } else {
            client
        }

        callClient.newCall(reqBuilder.build()).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            return decodeHtmlBytes(bytes, resp.header("Content-Type"))
        }
    }

    private fun fetchHtml(
        url: String,
        referer: String,
        cookies: String = "",
        timeoutSec: Long = 18L,
    ): String {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
        if (cookies.isNotBlank()) {
            reqBuilder.header("Cookie", formatCookieHeader(cookies))
        }

        val callClient = if (timeoutSec != 20L) {
            client.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS).build()
        } else {
            client
        }

        callClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            return decodeHtmlBytes(bytes, resp.header("Content-Type"))
        }
    }

    private fun decodeHtmlBytes(bytes: ByteArray, contentType: String?): String {
        val headerCharset = contentType?.let {
            Regex("charset=([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)
        }
        val sniff = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
        val metaCharset = Regex("charset=[\"']?([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE)
            .find(sniff)?.groupValues?.get(1)

        val chosen = (headerCharset ?: metaCharset ?: "UTF-8").lowercase()
        val charset = when {
            chosen.contains("gb") -> Charset.forName("GB18030")
            else -> runCatching { Charset.forName(chosen) }.getOrDefault(Charsets.UTF_8)
        }
        return String(bytes, charset)
    }

    private fun extractElementField(root: Element, expr: String): String {
        if (expr.isBlank()) return ""
        return extractField(root, expr, asHtml = false)
    }

    private fun extractField(root: Element, expr: String, asHtml: Boolean): String {
        if (expr.isBlank()) return ""
        val jsIdx = expr.indexOf("@js:")
        val javaIdx = expr.indexOf("@java:")
        val splitIdx = listOf(jsIdx, javaIdx).filter { it >= 0 }.minOrNull() ?: -1
        val selectorPart = if (splitIdx >= 0) expr.substring(0, splitIdx).trim() else expr.trim()

        var value = ""
        if (selectorPart.isNotBlank()) {
            val attrMatch = Regex("""^(.*?)@([A-Za-z_][A-Za-z0-9_-]*)$""").matchEntire(selectorPart)
            if (attrMatch != null) {
                val css = attrMatch.groupValues[1].trim()
                val attr = attrMatch.groupValues[2].trim()
                val el = safeSelectElements(root, css).firstOrNull()
                value = el?.attr(attr).orEmpty()
            } else if (selectorPart == "html") {
                value = root.outerHtml()
            } else {
                val els = safeSelectElements(root, selectorPart)
                value = if (asHtml) els.outerHtml() else els.text()
            }
        }
        return if (splitIdx >= 0) {
            evaluateRuleChain(value, root, expr, rawHtml = asHtml)
        } else {
            value.trim()
        }
    }

    private fun safeSelectElements(root: Element, rawSelector: String): org.jsoup.select.Elements {
        val sel = rawSelector.trim()
        if (sel.isBlank()) return org.jsoup.select.Elements()

        if (sel.startsWith("//") || sel.startsWith("./")) {
            val converted = convertSimpleXpathToCss(sel) ?: return org.jsoup.select.Elements()
            val (css, oneBasedIdx) = converted
            val matched = runCatching { root.select(css) }.getOrNull() ?: return org.jsoup.select.Elements()
            return if (oneBasedIdx != null && oneBasedIdx >= 1 && oneBasedIdx <= matched.size) {
                org.jsoup.select.Elements(matched[oneBasedIdx - 1])
            } else {
                matched
            }
        }

        return runCatching { root.select(sel) }.getOrDefault(org.jsoup.select.Elements())
    }

    private fun convertSimpleXpathToCss(xpath: String): Pair<String, Int?>? {
        var working = xpath.trim().removePrefix(".//").removePrefix("//")
        var indexFilter: Int? = null
        val idxMatch = Regex("""\[(\d+)\]$""").find(working)
        if (idxMatch != null) {
            indexFilter = idxMatch.groupValues[1].toIntOrNull()
            working = working.removeRange(idxMatch.range)
        }
        val parts = working.split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null

        val cssParts = parts.map { part ->
            val tag = part.substringBefore('[').ifBlank { "*" }
            var attrs = ""
            Regex("""\[@([A-Za-z0-9_-]+)=['"]([^'"]+)['"]\]""").findAll(part).forEach { m ->
                val attrName = m.groupValues[1]
                val attrVal = m.groupValues[2].trim()
                attrs += when (attrName) {
                    "class" -> attrVal.split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString("") { ".$it" }
                    "id" -> "#$attrVal"
                    else -> "[$attrName=\"$attrVal\"]"
                }
            }
            "$tag$attrs"
        }
        return cssParts.joinToString(" > ") to indexFilter
    }

    private fun selectFirstIgnoringScript(root: Element, expr: String): Element? {
        if (expr.isBlank()) return null
        val noChain = expr.substringBefore("@js:").substringBefore("@java:").trim()
        val selector = Regex("""^(.*?)@[A-Za-z_][A-Za-z0-9_-]*$""").matchEntire(noChain)
            ?.groupValues?.get(1)?.trim() ?: noChain
        if (selector.isBlank() || selector == "html") return null
        return safeSelectElements(root, selector).firstOrNull()
    }

    private fun evaluateRuleChain(
        initialValue: String,
        @Suppress("UNUSED_PARAMETER") doc: Element,
        fullExpr: String,
        @Suppress("UNUSED_PARAMETER") rawHtml: Boolean,
    ): String {
        var current = initialValue
        val jsIdx = fullExpr.indexOf("@js:")
        val javaIdx = fullExpr.indexOf("@java:")

        if (jsIdx >= 0) {
            val jsEnd = if (javaIdx > jsIdx) javaIdx else fullExpr.length
            val script = fullExpr.substring(jsIdx + 4, jsEnd).trim()
            if (script.isNotBlank()) {
                current = runRhino(script, current)
            }
        }
        if (javaIdx >= 0) {
            val javaCmd = fullExpr.substring(javaIdx + 6).trim()
            if (javaCmd.startsWith("base64.decode", ignoreCase = true)) {
                current = current.lines().joinToString("\n") { line ->
                    val trimmed = line.trim()
                    if (trimmed.isBlank()) {
                        ""
                    } else {
                        runCatching {
                            String(Base64.decode(trimmed, Base64.DEFAULT), Charsets.UTF_8)
                        }.getOrDefault(trimmed)
                    }
                }
            }
        }
        return current.trim()
    }

    private fun runRhino(script: String, input: String): String {
        val cx = RhinoContext.enter()
        return try {
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            cx.evaluateString(
                scope,
                "if (!String.prototype.replaceAll) { String.prototype.replaceAll = function(s, r) { return this.split(s).join(r); }; }",
                "polyfill",
                1,
                null,
            )
            ScriptableObject.putProperty(scope, "r", input)
            val result = cx.evaluateString(scope, script, "rule", 1, null)
            val updated = ScriptableObject.getProperty(scope, "r")
            when {
                updated !== Scriptable.NOT_FOUND && updated != null -> RhinoContext.toString(updated)
                result != null && result !== Undefined.instance -> RhinoContext.toString(result)
                else -> input
            }
        } catch (_: Throwable) {
            input
        } finally {
            RhinoContext.exit()
        }
    }

    private fun formatCookieHeader(raw: String): String {
        val cleaned = raw.trim().removePrefix("{").removeSuffix("}")
        return cleaned.split(",").mapNotNull { part ->
            val idx = part.indexOf(':')
            if (idx <= 0) null else {
                val k = part.substring(0, idx).trim().trim('"', '\'')
                val v = part.substring(idx + 1).trim().trim('"', '\'')
                "$k=$v"
            }
        }.joinToString("; ")
    }

    private fun resolveUrl(baseUrl: String, relative: String): String {
        val trimmed = relative.trim()
        if (trimmed.isBlank() || trimmed.startsWith("#")) return ""
        return runCatching {
            URL(URL(baseUrl), trimmed).toString()
        }.getOrDefault("")
    }

    private fun sanitizeFilename(raw: String): String {
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(80)
    }

    private fun loadBundledRules(): List<SourceRule> {
        val list = mutableListOf<SourceRule>()
        val files = listOf("rules/extra.json", "rules/main.json", "rules/rate-limit.json")
        var nextId = 1
        for (assetPath in files) {
            val jsonText = runCatching {
                context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull() ?: continue
            val arr = JSONArray(jsonText)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(parseSourceRule(nextId++, obj))
            }
        }
        return list
    }

    private fun parseSourceRule(id: Int, obj: JSONObject): SourceRule {
        val sObj = obj.optJSONObject("search")
        val bObj = obj.optJSONObject("book") ?: JSONObject()
        val tObj = obj.optJSONObject("toc") ?: JSONObject()
        val cObj = obj.optJSONObject("chapter") ?: JSONObject()
        val crObj = obj.optJSONObject("crawl") ?: JSONObject()

        val search = sObj?.let {
            SearchRule(
                disabled = it.optBoolean("disabled", false),
                url = it.optString("url", ""),
                method = it.optString("method", "get"),
                data = it.optString("data", ""),
                cookies = it.optString("cookies", ""),
                result = it.optString("result", ""),
                bookName = it.optString("bookName", ""),
                author = it.optString("author", ""),
                latestChapter = it.optString("latestChapter", ""),
                lastUpdateTime = it.optString("lastUpdateTime", ""),
                nextPage = it.optString("nextPage", ""),
                timeoutSec = it.optLong("timeout", 15L).coerceAtLeast(8L),
            )
        }

        return SourceRule(
            id = id,
            url = obj.optString("url", ""),
            name = obj.optString("name", "书源$id"),
            disabled = obj.optBoolean("disabled", false),
            search = search,
            book = BookRule(
                url = bObj.optString("url", ""),
                bookName = bObj.optString("bookName", ""),
                author = bObj.optString("author", ""),
                intro = bObj.optString("intro", ""),
                coverUrl = bObj.optString("coverUrl", ""),
                latestChapter = bObj.optString("latestChapter", ""),
                lastUpdateTime = bObj.optString("lastUpdateTime", ""),
            ),
            toc = TocRule(
                url = tObj.optString("url", ""),
                baseUri = tObj.optString("baseUri", ""),
                list = tObj.optString("list", ""),
                item = tObj.optString("item", ""),
                nextPage = tObj.optString("nextPage", ""),
                isDesc = tObj.optBoolean("isDesc", false),
            ),
            chapter = ChapterRule(
                title = cObj.optString("title", ""),
                content = cObj.optString("content", ""),
                paragraphTagClosed = cObj.optBoolean("paragraphTagClosed", false),
                paragraphTag = cObj.optString("paragraphTag", ""),
                filterTxt = cObj.optString("filterTxt", ""),
                filterTag = cObj.optString("filterTag", ""),
                nextPage = cObj.optString("nextPage", ""),
                nextPageInJs = cObj.optString("nextPageInJs", ""),
                nextChapterLink = cObj.optString("nextChapterLink", ""),
                timeoutSec = cObj.optLong("timeout", 20L).coerceAtLeast(10L),
            ),
            crawl = CrawlRule(
                concurrency = crObj.optInt("concurrency", 6).coerceIn(1, 8),
                minIntervalMs = crObj.optLong("minInterval", 200L),
                maxIntervalMs = crObj.optLong("maxInterval", 400L),
                maxAttempts = crObj.optInt("maxAttempts", 3),
                retryMinIntervalMs = crObj.optLong("retryMinInterval", 1200L),
            ),
        )
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
