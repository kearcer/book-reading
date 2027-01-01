package com.sonovel.android.engine

import android.content.Context
import android.util.Base64
import com.sonovel.android.model.BookSearchItem
import com.sonovel.android.model.SearchResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

/**
 * Native on-device book search & download engine executing SoNovel JSON rules directly
 * with OkHttp + Jsoup + Rhino, requiring zero Termux or external server setup.
 */
class NativeBookEngine(
    private val context: Context,
    val sourceManager: SourceManager = SourceManager(context),
) {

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

    fun sourceCount(): Int = sourceManager.getActiveSearchRules().size

    suspend fun search(
        keyword: String,
        onPartialUpdate: (suspend (items: List<BookSearchItem>, completedSources: Int, totalSources: Int, errors: List<String>) -> Unit)? = null,
    ): SearchResponse = withContext(Dispatchers.IO) {
        val activeRules = sourceManager.getActiveSearchRules()
        val totalSources = activeRules.size
        val gate = Semaphore(16)
        val errors = mutableListOf<String>()
        val scoredResults = mutableListOf<Pair<BookSearchItem, Int>>()
        val completedCount = AtomicInteger(0)
        val lastEmitMs = AtomicLong(0L)
        val emitLock = Any()
        val activeSearchCalls = Collections.synchronizedSet(HashSet<Call>())

        val tokens = keyword.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val kwLower = keyword.trim().lowercase()

        fun sortedSnapshot(): Pair<List<BookSearchItem>, List<String>> {
            synchronized(emitLock) {
                val sorted = scoredResults
                    .sortedWith(
                        compareByDescending<Pair<BookSearchItem, Int>> { it.second }
                            .thenBy { it.first.bookName.length }
                    )
                    .map { it.first }
                return sorted to errors.take(4)
            }
        }

        try {
            coroutineScope {
                activeRules.map { rule ->
                    async {
                        gate.withPermit {
                            coroutineContext.ensureActive()
                            val matchedForSource = try {
                                withTimeoutOrNull(9_500L) {
                                    searchSingleSource(rule, keyword, activeSearchCalls)
                                } ?: run {
                                    synchronized(emitLock) { errors.add("${rule.name}: 搜索超时") }
                                    emptyList()
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (err: Throwable) {
                                synchronized(emitLock) {
                                    errors.add("${rule.name}: ${err.message ?: "请求失败"}")
                                }
                                emptyList()
                            }

                            val scored = matchedForSource.mapNotNull { item ->
                                val score = matchScore(item.bookName, item.author, kwLower, tokens)
                                if (score > 0) item to score else null
                            }

                            var hadFirstBatch = false
                            synchronized(emitLock) {
                                if (scored.isNotEmpty()) {
                                    hadFirstBatch = scoredResults.isEmpty()
                                    scoredResults.addAll(scored)
                                }
                            }

                            val done = completedCount.incrementAndGet()
                            if (onPartialUpdate != null && coroutineContext.isActive) {
                                val now = System.currentTimeMillis()
                                val prev = lastEmitMs.get()
                                val shouldEmit = hadFirstBatch ||
                                    done == totalSources ||
                                    (scored.isNotEmpty() && now - prev >= 120L) ||
                                    (done % 8 == 0 && now - prev >= 200L)
                                if (shouldEmit && (hadFirstBatch || done == totalSources || lastEmitMs.compareAndSet(prev, now))) {
                                    if (hadFirstBatch || done == totalSources) lastEmitMs.set(now)
                                    val (itemsSnap, errSnap) = sortedSnapshot()
                                    onPartialUpdate(itemsSnap, done, totalSources, errSnap)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            activeSearchCalls.toList().forEach { call ->
                runCatching { call.cancel() }
            }
        }

        val (finalItems, finalErrors) = sortedSnapshot()
        SearchResponse(items = finalItems, errors = finalErrors)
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
        val allRules = sourceManager.getAllRules()
        val ruleId = item.rawJson.optInt("ruleId", -1)
        val rule = allRules.firstOrNull { it.id == ruleId }
            ?: allRules.firstOrNull { it.name == item.sourceName }
            ?: throw IllegalStateException("未找到对应书源规则：${item.sourceName}")

        onProgress("正在获取书籍目录...", 0, 100)
        val bookUrl = item.url
        val (bookHtml, resolvedBookUrl) = fetchHtmlWithFinalUrl(
            url = bookUrl,
            referer = rule.url,
            headersJson = rule.headersJson,
            timeoutSec = rule.chapter.timeoutSec,
        )
        val bookDoc = Jsoup.parse(bookHtml, resolvedBookUrl)

        val resolvedBookName = if (rule.isLegado) {
            LegadoRuleEngine.evaluateField(LegadoRuleEngine.RowNode.Html(bookDoc), rule.book.bookName, resolvedBookUrl)
        } else {
            extractField(bookDoc, rule.book.bookName, asHtml = false)
        }
            .ifBlank { item.bookName }
            .ifBlank { "未命名书籍" }
        val resolvedAuthor = if (rule.isLegado) {
            LegadoRuleEngine.evaluateField(LegadoRuleEngine.RowNode.Html(bookDoc), rule.book.author, resolvedBookUrl)
        } else {
            extractField(bookDoc, rule.book.author, asHtml = false)
        }
            .ifBlank { item.author }
            .ifBlank { "未知作者" }
        val intro = runCatching {
            if (rule.isLegado) {
                LegadoRuleEngine.evaluateField(LegadoRuleEngine.RowNode.Html(bookDoc), rule.book.intro, resolvedBookUrl)
            } else {
                extractField(bookDoc, rule.book.intro, asHtml = false)
            }
        }.getOrDefault("")

        val tocEntries = fetchToc(rule, resolvedBookUrl, bookHtml, bookDoc)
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

    private fun searchSingleSource(
        rule: SourceRule,
        keyword: String,
        activeCalls: MutableSet<Call>? = null,
    ): List<BookSearchItem> {
        if (rule.isLegado) {
            return searchLegadoSource(rule, keyword, activeCalls)
        }

        val search = rule.search ?: return emptyList()
        val (html, finalUrl) = if (search.method.equals("post", ignoreCase = true)) {
            postSearchWithFinalUrl(
                url = search.url,
                dataTemplate = search.data,
                keyword = keyword,
                cookies = search.cookies,
                referer = rule.url,
                timeoutSec = search.timeoutSec,
                charsetName = search.charset,
                headersJson = search.headersJson,
                activeCalls = activeCalls,
            )
        } else {
            val encodedKw = URLEncoder.encode(keyword, resolveCharsetName(search.charset))
            val reqUrl = search.url.replace("%s", encodedKw).replace("{{key}}", encodedKw).replace("{{page}}", "1")
            fetchHtmlWithFinalUrl(
                url = reqUrl,
                referer = rule.url,
                cookies = search.cookies,
                headersJson = search.headersJson,
                timeoutSec = search.timeoutSec,
                activeCalls = activeCalls,
            )
        }

        val doc = Jsoup.parse(html, finalUrl)
        val rows = doc.select(search.result)
        val out = mutableListOf<BookSearchItem>()
        for (row in rows) {
            val nameEl = selectFirstIgnoringScript(row, search.bookName)
            val bookName = extractElementField(row, search.bookName)
            if (bookName.isBlank()) continue

            val href = nameEl?.attr("href").orEmpty()
                .ifBlank { if (row.tagName() == "a") row.attr("href") else "" }
                .ifBlank { row.selectFirst("a")?.attr("href").orEmpty() }
            val fullUrl = resolveUrl(finalUrl, href)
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

    private fun searchLegadoSource(
        rule: SourceRule,
        keyword: String,
        activeCalls: MutableSet<Call>? = null,
    ): List<BookSearchItem> {
        val search = rule.search ?: return emptyList()
        val encCharset = resolveCharsetName(search.charset)
        val encodedKw = URLEncoder.encode(keyword, encCharset)
        val reqUrl = search.url
            .replace("{{key}}", encodedKw)
            .replace("{{page}}", "1")
            .replace("%s", encodedKw)

        val (body, finalUrl) = if (search.method.equals("post", ignoreCase = true)) {
            postLegadoSearchWithFinalUrl(
                url = reqUrl,
                bodyTemplate = search.bodyTemplate,
                keyword = keyword,
                charsetName = encCharset,
                referer = rule.url,
                headersJson = search.headersJson.ifBlank { rule.headersJson },
                timeoutSec = search.timeoutSec,
                activeCalls = activeCalls,
            )
        } else {
            fetchHtmlWithFinalUrl(
                url = reqUrl,
                referer = rule.url,
                cookies = search.cookies,
                headersJson = search.headersJson.ifBlank { rule.headersJson },
                timeoutSec = search.timeoutSec,
                activeCalls = activeCalls,
            )
        }

        val rows = LegadoRuleEngine.selectRows(body, finalUrl, search.result)
        val out = mutableListOf<BookSearchItem>()
        for (row in rows) {
            val bookName = LegadoRuleEngine.evaluateField(row, search.bookName, finalUrl)
            if (bookName.isBlank()) continue

            var href = if (search.bookUrl.isNotBlank()) {
                LegadoRuleEngine.evaluateField(row, search.bookUrl, finalUrl)
            } else {
                ""
            }
            if (href.isBlank()) {
                val linkEl = LegadoRuleEngine.findElementForLink(row, search.bookName)
                href = linkEl?.attr("href").orEmpty()
                    .ifBlank {
                        (row as? LegadoRuleEngine.RowNode.Html)?.let { h ->
                            if (h.element.tagName() == "a") h.element.attr("href")
                            else h.element.selectFirst("a")?.attr("href").orEmpty()
                        }.orEmpty()
                    }
            }

            val fullUrl = resolveUrl(finalUrl, href)
            if (fullUrl.isBlank()) continue

            val author = if (search.author.isNotBlank()) {
                LegadoRuleEngine.evaluateField(row, search.author, finalUrl).ifBlank { "-" }
            } else "-"
            val latest = if (search.latestChapter.isNotBlank()) {
                LegadoRuleEngine.evaluateField(row, search.latestChapter, finalUrl).ifBlank { "-" }
            } else "-"
            val updated = if (search.lastUpdateTime.isNotBlank()) {
                LegadoRuleEngine.evaluateField(row, search.lastUpdateTime, finalUrl).ifBlank { "-" }
            } else "-"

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

        // Some novel sites 302-redirect single-hit searches directly to the book detail page.
        if (out.isEmpty() && finalUrl != reqUrl && rule.toc.item.isNotBlank()) {
            val tocHit = LegadoRuleEngine.selectRows(body, finalUrl, rule.toc.item)
            if (tocHit.isNotEmpty()) {
                val doc = Jsoup.parse(body, finalUrl)
                val infoName = LegadoRuleEngine.evaluateField(
                    LegadoRuleEngine.RowNode.Html(doc),
                    rule.book.bookName,
                    finalUrl,
                ).ifBlank { keyword }
                val infoAuthor = LegadoRuleEngine.evaluateField(
                    LegadoRuleEngine.RowNode.Html(doc),
                    rule.book.author,
                    finalUrl,
                ).ifBlank { "-" }
                val raw = JSONObject()
                    .put("ruleId", rule.id)
                    .put("bookName", infoName)
                    .put("author", infoAuthor)
                    .put("url", finalUrl)
                out.add(
                    BookSearchItem(
                        engine = "native",
                        bookName = infoName,
                        author = infoAuthor,
                        latestChapter = "-",
                        lastUpdateTime = "-",
                        sourceName = rule.name,
                        url = finalUrl,
                        rawJson = raw,
                    )
                )
            }
        }
        return out
    }

    private fun fetchToc(
        rule: SourceRule,
        bookUrl: String,
        bookHtml: String,
        bookDoc: Document,
    ): List<ChapterEntry> {
        val toc = rule.toc
        var currentUrl = bookUrl
        var currentBody = bookHtml
        var currentDoc = bookDoc

        if (rule.isLegado && toc.urlRule.isNotBlank()) {
            val evaluatedTocUrl = LegadoRuleEngine.evaluateField(
                LegadoRuleEngine.RowNode.Html(bookDoc),
                toc.urlRule,
                bookUrl,
            )
            val resolved = resolveUrl(bookUrl, evaluatedTocUrl)
            if (resolved.isNotBlank() && resolved != bookUrl) {
                val (html, finalTocUrl) = fetchHtmlWithFinalUrl(
                    url = resolved,
                    referer = bookUrl,
                    headersJson = rule.headersJson,
                    timeoutSec = rule.chapter.timeoutSec,
                )
                currentUrl = finalTocUrl
                currentBody = html
                currentDoc = Jsoup.parse(html, currentUrl)
            }
        } else if (toc.url.isNotBlank() && rule.book.url.isNotBlank()) {
            val matcher = Pattern.compile(rule.book.url).matcher(bookUrl)
            if (matcher.find() && matcher.groupCount() >= 1) {
                val bookId = matcher.group(1) ?: ""
                if (bookId.isNotBlank()) {
                    currentUrl = toc.url.replace("%s", bookId)
                    currentBody = fetchHtml(currentUrl, referer = bookUrl, headersJson = rule.headersJson, timeoutSec = rule.chapter.timeoutSec)
                    currentDoc = Jsoup.parse(currentBody, currentUrl)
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

            if (rule.isLegado) {
                val rows = LegadoRuleEngine.selectRows(currentBody, tocBaseUri, toc.item)
                val titleExpr = toc.itemTitle.ifBlank { "text" }
                val urlExpr = toc.itemUrl.ifBlank { "href" }
                for (row in rows) {
                    val title = LegadoRuleEngine.evaluateField(row, titleExpr, tocBaseUri)
                    var href = LegadoRuleEngine.evaluateField(row, urlExpr, tocBaseUri)
                    if (href.isBlank() && row is LegadoRuleEngine.RowNode.Html) {
                        href = row.element.attr("href")
                            .ifBlank { row.element.selectFirst("a")?.attr("href").orEmpty() }
                    }
                    if (href.isBlank() || title.isBlank() || href.startsWith("javascript")) continue
                    val absUrl = resolveUrl(tocBaseUri, href)
                    if (absUrl.isNotBlank() && seenUrls.add(absUrl)) {
                        entries.add(ChapterEntry(entries.size, title, absUrl))
                    }
                }
                if (toc.nextPage.isBlank()) break
                val rawNext = LegadoRuleEngine.evaluateField(
                    LegadoRuleEngine.RowNode.Html(currentDoc),
                    toc.nextPage,
                    currentUrl,
                )
                val absNext = resolveUrl(currentUrl, rawNext)
                if (absNext.isBlank() || absNext in visitedPages) break
                val (nextHtml, finalNextUrl) = fetchHtmlWithFinalUrl(
                    url = absNext,
                    referer = bookUrl,
                    headersJson = rule.headersJson,
                    timeoutSec = rule.chapter.timeoutSec,
                )
                currentUrl = finalNextUrl
                currentBody = nextHtml
                currentDoc = Jsoup.parse(nextHtml, currentUrl)
            } else {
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
                currentBody = fetchHtml(currentUrl, referer = bookUrl, headersJson = rule.headersJson, timeoutSec = rule.chapter.timeoutSec)
                currentDoc = Jsoup.parse(currentBody, currentUrl)
            }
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
            val (html, finalPageUrl) = fetchHtmlWithFinalUrl(
                url = pageUrl,
                referer = entry.url,
                headersJson = rule.headersJson,
                timeoutSec = chRule.timeoutSec,
            )
            val doc = Jsoup.parse(html, finalPageUrl)

            if (pageIdx == 0 && chRule.title.isNotBlank()) {
                val parsedTitle = if (rule.isLegado) {
                    LegadoRuleEngine.evaluateField(LegadoRuleEngine.RowNode.Html(doc), chRule.title, finalPageUrl)
                } else {
                    extractField(doc, chRule.title, asHtml = false)
                }
                if (parsedTitle.isNotBlank()) finalTitle = parsedTitle
            }

            val pageParagraphs = if (rule.isLegado) {
                extractLegadoChapterParagraphs(html, doc, finalPageUrl, chRule)
            } else {
                extractChapterParagraphs(doc, chRule)
            }
            paragraphs.addAll(pageParagraphs)

            val nextUrl = if (rule.isLegado) {
                resolveNextLegadoChapterPage(doc, chRule, finalPageUrl, nextChapterUrl, visited)
            } else {
                resolveNextChapterPage(doc, chRule, finalPageUrl, nextChapterUrl, visited)
            } ?: break
            pageUrl = nextUrl
        }

        return ChapterContent(index = entry.index, title = finalTitle, paragraphs = paragraphs)
    }

    private fun extractLegadoChapterParagraphs(
        rawBody: String,
        doc: Document,
        pageUrl: String,
        chRule: ChapterRule,
    ): List<String> {
        val trimmedBody = rawBody.trimStart()
        val node = if (trimmedBody.startsWith("{") || trimmedBody.startsWith("[")) {
            val jsonVal = runCatching { org.json.JSONTokener(trimmedBody).nextValue() }.getOrNull()
            if (jsonVal != null && chRule.content.contains("$")) {
                LegadoRuleEngine.RowNode.Json(jsonVal)
            } else {
                LegadoRuleEngine.RowNode.Html(doc)
            }
        } else {
            LegadoRuleEngine.RowNode.Html(doc)
        }

        val evaluated = LegadoRuleEngine.evaluateField(node, chRule.content, pageUrl, asHtml = true)
        if (evaluated.isBlank()) return emptyList()

        val lines = htmlToLines(evaluated, chRule)
        val joined = lines.joinToString("\n")
        val afterReplace = if (chRule.replaceRegex.isNotBlank()) {
            LegadoRuleEngine.applyReplaceRegex(joined, chRule.replaceRegex)
        } else {
            joined
        }

        val filterRegex = chRule.filterTxt.takeIf { it.isNotBlank() }?.let {
            runCatching { Regex(it, RegexOption.DOT_MATCHES_ALL) }.getOrNull()
        }

        return afterReplace.lines().mapNotNull { line ->
            var cleaned = line.replace('\u00A0', ' ').trim()
            if (filterRegex != null) {
                cleaned = filterRegex.replace(cleaned, "").trim()
            }
            cleaned.takeIf { it.isNotBlank() }
        }
    }

    private fun resolveNextLegadoChapterPage(
        doc: Document,
        chRule: ChapterRule,
        currentUrl: String,
        nextChapterUrl: String?,
        visited: Set<String>,
    ): String? {
        if (chRule.nextPage.isBlank()) return null
        val node = LegadoRuleEngine.RowNode.Html(doc)
        val nextEl = LegadoRuleEngine.findElementForLink(node, chRule.nextPage)
        val linkText = nextEl?.text()?.trim().orEmpty()
        if (linkText.contains("下一章") || linkText.contains("目录") || linkText.contains("返回")) {
            return null
        }
        val rawHref = LegadoRuleEngine.evaluateField(node, chRule.nextPage, currentUrl).trim()
        if (rawHref.isBlank() || rawHref.startsWith("javascript")) return null
        val abs = resolveUrl(currentUrl, rawHref)
        if (abs.isBlank() || abs in visited || abs == nextChapterUrl) return null
        return abs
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

    private fun postSearchWithFinalUrl(
        url: String,
        dataTemplate: String,
        keyword: String,
        cookies: String,
        referer: String,
        timeoutSec: Long,
        charsetName: String = "UTF-8",
        headersJson: String = "",
        activeCalls: MutableSet<Call>? = null,
    ): Pair<String, String> {
        val postCharset = resolveCharsetObj(charsetName)
        val formBuilder = FormBody.Builder(postCharset)
        val trimmed = dataTemplate.trim().removePrefix("{").removeSuffix("}")
        if (trimmed.isNotBlank()) {
            for (pair in trimmed.split(",")) {
                val idx = pair.indexOf(':')
                if (idx <= 0) continue
                val key = pair.substring(0, idx).trim().trim('"', '\'')
                val rawVal = pair.substring(idx + 1).trim().trim('"', '\'')
                val value = rawVal.replace("%s", keyword).replace("{{key}}", keyword)
                formBuilder.add(key, value)
            }
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .post(formBuilder.build())
        applyHeadersJson(reqBuilder, headersJson)
        if (cookies.isNotBlank()) {
            reqBuilder.header("Cookie", formatCookieHeader(cookies))
        }

        return executeHttpCall(reqBuilder.build(), timeoutSec, activeCalls, throwOnHttpError = false)
    }

    private fun postLegadoSearchWithFinalUrl(
        url: String,
        bodyTemplate: String,
        keyword: String,
        charsetName: String,
        referer: String,
        headersJson: String,
        timeoutSec: Long,
        activeCalls: MutableSet<Call>? = null,
    ): Pair<String, String> {
        val trimmed = bodyTemplate.trim()
        val requestBody = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val payload = trimmed
                .replace("{{key}}", keyword.replace("\"", "\\\""))
                .replace("{{page}}", "1")
            payload.toRequestBody("application/json; charset=UTF-8".toMediaType())
        } else {
            val encodedKw = URLEncoder.encode(keyword, charsetName)
            val payload = trimmed
                .replace("{{key}}", encodedKw)
                .replace("{{page}}", "1")
                .replace("%s", encodedKw)
            payload.toRequestBody("application/x-www-form-urlencoded; charset=$charsetName".toMediaType())
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .post(requestBody)
        applyHeadersJson(reqBuilder, headersJson)

        return executeHttpCall(reqBuilder.build(), timeoutSec, activeCalls, throwOnHttpError = true)
    }

    private fun fetchHtml(
        url: String,
        referer: String,
        cookies: String = "",
        headersJson: String = "",
        timeoutSec: Long = 18L,
    ): String {
        return fetchHtmlWithFinalUrl(url, referer, cookies, headersJson, timeoutSec).first
    }

    private fun fetchHtmlWithFinalUrl(
        url: String,
        referer: String,
        cookies: String = "",
        headersJson: String = "",
        timeoutSec: Long = 18L,
        activeCalls: MutableSet<Call>? = null,
    ): Pair<String, String> {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
        applyHeadersJson(reqBuilder, headersJson)
        if (cookies.isNotBlank()) {
            reqBuilder.header("Cookie", formatCookieHeader(cookies))
        }

        return executeHttpCall(reqBuilder.build(), timeoutSec, activeCalls, throwOnHttpError = true)
    }

    private fun executeHttpCall(
        request: Request,
        timeoutSec: Long,
        activeCalls: MutableSet<Call>?,
        throwOnHttpError: Boolean,
    ): Pair<String, String> {
        val callClient = if (timeoutSec != 20L) {
            client.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS).build()
        } else {
            client
        }
        val call = callClient.newCall(request)
        activeCalls?.add(call)
        try {
            call.execute().use { resp ->
                if (throwOnHttpError && !resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                val finalUrl = resp.request.url.toString()
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                return decodeHtmlBytes(bytes, resp.header("Content-Type")) to finalUrl
            }
        } finally {
            activeCalls?.remove(call)
        }
    }

    private fun applyHeadersJson(reqBuilder: Request.Builder, headersJson: String) {
        if (headersJson.isBlank()) return
        val obj = runCatching { JSONObject(headersJson) }.getOrNull() ?: return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotBlank() && v.isNotBlank()) {
                reqBuilder.header(k, v)
            }
        }
    }

    private fun resolveCharsetName(raw: String): String {
        val lower = raw.trim().lowercase()
        return when {
            lower.contains("gb") -> "GB18030"
            lower.isBlank() -> "UTF-8"
            else -> runCatching { Charset.forName(raw.trim()).name() }.getOrDefault("UTF-8")
        }
    }

    private fun resolveCharsetObj(raw: String): Charset {
        return runCatching { Charset.forName(resolveCharsetName(raw)) }.getOrDefault(Charsets.UTF_8)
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

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
