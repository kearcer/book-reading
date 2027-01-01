package com.sonovel.android.engine

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.select.Elements
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Converts Legado (阅读) BookSource JSON into canonical SourceRule JSON and evaluates
 * Legado selector chains (`@css:`, `class.x.0@tag.a@text`, `id.`, `text.`, `||`, `&&`,
 * `##regex##`, `<js>...</js>`, `@js:`, and basic JSONPath `$.`).
 */
object LegadoRuleEngine {

    data class ParsedImportItem(
        val canonicalJson: JSONObject,
        val initiallyDisabled: Boolean,
    )

    fun isRssSourceObject(obj: JSONObject): Boolean {
        val hasRssFields = obj.has("sourceName") && obj.has("sourceUrl")
        val hasBookFields = obj.has("bookSourceName") || obj.has("ruleSearch") || obj.has("searchUrl")
        return hasRssFields && !hasBookFields
    }

    fun isLegadoBookSource(obj: JSONObject): Boolean {
        return obj.has("bookSourceName") ||
            obj.has("bookSourceUrl") ||
            obj.has("ruleSearch") ||
            obj.has("ruleSearchUrl")
    }

    /**
     * Converts a Legado v3/v2 BookSource JSON object to our internal JSON representation.
     * Returns null if missing required search/toc/content fields or non-text bookSourceType.
     */
    fun convertBookSource(raw: JSONObject): ParsedImportItem? {
        // 0 = text novel; 1 = audio, 2 = image/manga, 3 = file
        val sourceType = raw.optInt("bookSourceType", 0)
        if (sourceType != 0) return null

        val name = raw.optString("bookSourceName").trim()
        val baseUrl = raw.optString("bookSourceUrl").trim()
        if (name.isBlank() && baseUrl.isBlank()) return null

        val searchUrlRaw = raw.optString("searchUrl").trim()
            .ifBlank { raw.optString("ruleSearchUrl").trim() }
        if (searchUrlRaw.isBlank()) return null

        val ruleSearch = optRuleObject(raw, "ruleSearch")
        val ruleBookInfo = optRuleObject(raw, "ruleBookInfo")
        val ruleToc = optRuleObject(raw, "ruleToc")
        val ruleContent = optRuleObject(raw, "ruleContent")

        val bookList = ruleSearch.optString("bookList").trim()
            .ifBlank { raw.optString("ruleSearchList").trim() }
        val searchBookName = ruleSearch.optString("name").trim()
            .ifBlank { raw.optString("ruleSearchName").trim() }
        val searchBookUrl = ruleSearch.optString("bookUrl").trim()
            .ifBlank { raw.optString("ruleSearchNoteUrl").trim() }
        val searchAuthor = ruleSearch.optString("author").trim()
            .ifBlank { raw.optString("ruleSearchAuthor").trim() }
        val searchLastChapter = ruleSearch.optString("lastChapter").trim()
            .ifBlank { raw.optString("ruleSearchLastChapter").trim() }

        if (bookList.isBlank() || searchBookName.isBlank()) return null

        var tocListExpr = ruleToc.optString("chapterList").trim()
            .ifBlank { raw.optString("ruleChapterList").trim() }
        var tocReverse = ruleToc.optBoolean("isReverse", false)
        if (tocListExpr.startsWith("-") && tocListExpr.length > 1) {
            tocReverse = true
            tocListExpr = tocListExpr.substring(1).trim()
        }
        val tocNameExpr = ruleToc.optString("chapterName").trim()
            .ifBlank { raw.optString("ruleChapterName").trim() }
            .ifBlank { "text" }
        val tocUrlExpr = ruleToc.optString("chapterUrl").trim()
            .ifBlank { raw.optString("ruleContentUrl").trim() }
            .ifBlank { "href" }
        val nextTocExpr = ruleToc.optString("nextTocUrl").trim()
        if (tocListExpr.isBlank()) return null

        val contentExpr = ruleContent.optString("content").trim()
            .ifBlank { raw.optString("ruleBookContent").trim() }
        if (contentExpr.isBlank()) return null

        val sourceHeaders = parseHeaderToJsonObject(raw.opt("header"))
        val parsedSearch = parseLegadoSearchUrl(searchUrlRaw, baseUrl, sourceHeaders) ?: return null

        val group = raw.optString("bookSourceGroup").trim()
        val rawComment = raw.optString("bookSourceComment").trim()
        val comment = buildString {
            append("阅读(Legado)书源")
            if (group.isNotBlank()) append(" · ").append(group)
            if (rawComment.isNotBlank()) {
                val firstLine = rawComment.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (firstLine.isNotBlank()) append(" · ").append(firstLine.take(60))
            }
        }

        val searchJson = JSONObject()
            .put("disabled", false)
            .put("url", parsedSearch.url)
            .put("method", parsedSearch.method)
            .put("bodyTemplate", parsedSearch.bodyTemplate)
            .put("charset", parsedSearch.charset)
            .put("headersJson", parsedSearch.headers.toString())
            .put("result", bookList)
            .put("bookName", searchBookName)
            .put("bookUrl", searchBookUrl)
            .put("author", searchAuthor)
            .put("latestChapter", searchLastChapter)
            .put("lastUpdateTime", "")
            .put("timeout", 18)

        val bookJson = JSONObject()
            .put("bookName", ruleBookInfo.optString("name").trim().ifBlank { raw.optString("ruleBookName").trim() })
            .put("author", ruleBookInfo.optString("author").trim().ifBlank { raw.optString("ruleBookAuthor").trim() })
            .put("intro", ruleBookInfo.optString("intro").trim().ifBlank { raw.optString("ruleIntroduce").trim() })
            .put("coverUrl", ruleBookInfo.optString("coverUrl").trim())
            .put("lastUpdateTime", ruleBookInfo.optString("lastChapter").trim())

        val tocUrlRule = ruleBookInfo.optString("tocUrl").trim()
            .ifBlank { raw.optString("ruleChapterUrl").trim() }
        val tocJson = JSONObject()
            .put("urlRule", tocUrlRule)
            .put("item", tocListExpr)
            .put("itemTitle", tocNameExpr)
            .put("itemUrl", tocUrlExpr)
            .put("nextPage", nextTocExpr)
            .put("isDesc", tocReverse)

        val replaceRegex = ruleContent.optString("replaceRegex").trim()
        val chapterJson = JSONObject()
            .put("title", ruleContent.optString("title").trim())
            .put("content", contentExpr)
            .put("replaceRegex", replaceRegex)
            .put("nextPage", ruleContent.optString("nextContentUrl").trim())
            .put("timeout", 20)

        val canonical = JSONObject()
            .put("engineFormat", "legado")
            .put("url", baseUrl.ifBlank { parsedSearch.url })
            .put("name", name.ifBlank { baseUrl })
            .put("comment", comment)
            .put("headersJson", sourceHeaders.toString())
            .put("disabled", false)
            .put("search", searchJson)
            .put("book", bookJson)
            .put("toc", tocJson)
            .put("chapter", chapterJson)
            .put(
                "crawl",
                JSONObject()
                    .put("concurrency", 4)
                    .put("minInterval", 200)
                    .put("maxAttempts", 3)
                    .put("retryMinInterval", 1000),
            )

        val initiallyDisabled = !raw.optBoolean("enabled", true)
        return ParsedImportItem(canonicalJson = canonical, initiallyDisabled = initiallyDisabled)
    }

    private data class ParsedSearchUrl(
        val url: String,
        val method: String,
        val bodyTemplate: String,
        val charset: String,
        val headers: JSONObject,
    )

    private fun parseLegadoSearchUrl(
        rawSearchUrl: String,
        baseUrl: String,
        sourceHeaders: JSONObject,
    ): ParsedSearchUrl? {
        var urlPart = rawSearchUrl.trim()
        var optionsObj: JSONObject? = null

        // Legado supports `<url>,{ "method": "POST", "body": "...", "charset": "gbk" }`
        val commaIdx = rawSearchUrl.indexOf(',')
        if (commaIdx > 0) {
            val maybeJson = rawSearchUrl.substring(commaIdx + 1).trim()
            if (maybeJson.startsWith("{")) {
                val sanitized = SourceManager.sanitizeJson5(maybeJson)
                optionsObj = runCatching { JSONObject(sanitized) }.getOrNull()
                if (optionsObj != null) {
                    urlPart = rawSearchUrl.substring(0, commaIdx).trim()
                }
            }
        }

        // Skip searchUrls that depend completely on @js: to construct the request URL.
        if (urlPart.startsWith("@js:", ignoreCase = true) || urlPart.startsWith("<js>", ignoreCase = true)) {
            return null
        }

        val resolvedUrl = resolveUrlTemplate(baseUrl, urlPart)
        if (!resolvedUrl.startsWith("http://") && !resolvedUrl.startsWith("https://")) {
            return null
        }

        val method = optionsObj?.optString("method")?.trim()?.lowercase().orEmpty()
            .ifBlank { "get" }
        val body = optionsObj?.optString("body").orEmpty()
        val charset = optionsObj?.optString("charset")?.trim().orEmpty()
            .ifBlank { "UTF-8" }

        val mergedHeaders = JSONObject(sourceHeaders.toString())
        val optHeaders = parseHeaderToJsonObject(optionsObj?.opt("headers"))
        val keys = optHeaders.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            mergedHeaders.put(k, optHeaders.optString(k))
        }

        return ParsedSearchUrl(
            url = resolvedUrl,
            method = if (method == "post") "post" else "get",
            bodyTemplate = body,
            charset = charset,
            headers = mergedHeaders,
        )
    }

    private fun resolveUrlTemplate(baseUrl: String, relativeOrAbs: String): String {
        val raw = relativeOrAbs.trim()
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (baseUrl.isBlank()) return raw
        // Keep {{key}} / {{page}} intact during URL resolution.
        val tokenKey = "__LEGADO_KEY_TOKEN__"
        val tokenPage = "__LEGADO_PAGE_TOKEN__"
        val safe = raw
            .replace("{{key}}", tokenKey)
            .replace("{{page}}", tokenPage)
        val resolved = runCatching { URL(URL(baseUrl), safe).toString() }.getOrDefault(safe)
        return resolved
            .replace(tokenKey, "{{key}}")
            .replace(tokenPage, "{{page}}")
    }

    private fun optRuleObject(parent: JSONObject, key: String): JSONObject {
        val v = parent.opt(key) ?: return JSONObject()
        return when (v) {
            is JSONObject -> v
            is String -> {
                val t = v.trim()
                if (t.startsWith("{")) runCatching { JSONObject(t) }.getOrDefault(JSONObject())
                else JSONObject()
            }
            else -> JSONObject()
        }
    }

    private fun parseHeaderToJsonObject(rawHeader: Any?): JSONObject {
        val out = JSONObject()
        when (rawHeader) {
            is JSONObject -> return rawHeader
            is String -> {
                val trimmed = rawHeader.trim()
                if (trimmed.isBlank()) return out
                if (trimmed.startsWith("{")) {
                    val obj = runCatching { JSONObject(SourceManager.sanitizeJson5(trimmed)) }.getOrNull()
                    if (obj != null) return obj
                }
                for (line in trimmed.lines()) {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        out.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim())
                    }
                }
            }
        }
        return out
    }

    // =========================================================================
    // Runtime Rule Evaluation (HTML Elements & JSON strings)
    // =========================================================================

    sealed class RowNode {
        data class Html(val element: Element) : RowNode()
        data class Json(val raw: Any?) : RowNode()
    }

    fun selectRows(
        body: String,
        baseUrl: String,
        listRule: String,
    ): List<RowNode> {
        val rule = listRule.trim()
        if (rule.isBlank()) return emptyList()

        val trimmedBody = body.trimStart()
        val isJsonBody = trimmedBody.startsWith("{") || trimmedBody.startsWith("[")
        if (isJsonBody) {
            val jsonRoot = runCatching { JSONTokener(trimmedBody).nextValue() }.getOrNull()
            if (jsonRoot != null) {
                for (alt in splitTopLevel(rule, "||")) {
                    val cleanAlt = stripRulePrefixes(alt).trim()
                    if (cleanAlt.isBlank()) continue
                    val items = evalJsonList(jsonRoot, cleanAlt)
                    if (items.isNotEmpty()) return items.map { RowNode.Json(it) }
                }
            }
        }

        val doc = Jsoup.parse(body, baseUrl)
        return selectHtmlElements(doc, rule).map { RowNode.Html(it) }
    }

    fun evaluateField(
        node: RowNode,
        expr: String,
        baseUrl: String,
        asHtml: Boolean = false,
    ): String {
        val rawExpr = expr.trim()
        if (rawExpr.isBlank()) return ""

        // Handle JS suffix `@js:...` or `<js>...</js>` after extracting base value
        val (baseRule, jsScripts) = extractJsStages(rawExpr)

        var value = if (baseRule.isNotBlank()) {
            evaluateWithoutJs(node, baseRule, asHtml = asHtml)
        } else {
            when (node) {
                is RowNode.Html -> if (asHtml) node.element.html() else node.element.text()
                is RowNode.Json -> node.raw?.toString().orEmpty()
            }
        }

        for (script in jsScripts) {
            value = runLegadoRhino(script, value, baseUrl)
        }
        return value.trim()
    }

    fun findElementForLink(node: RowNode, expr: String): Element? {
        if (node !is RowNode.Html) return null
        val (baseRule, _) = extractJsStages(expr.trim())
        if (baseRule.isBlank()) return node.element
        val firstAlt = splitTopLevel(baseRule, "||").firstOrNull()?.trim().orEmpty()
        val noRegex = splitRegexSuffix(firstAlt).first.trim()
        val els = selectHtmlElementsForRule(node.element, noRegex, stripTrailingOutput = true)
        return els.firstOrNull()
    }

    fun applyReplaceRegex(text: String, replaceRegexSpec: String): String {
        if (replaceRegexSpec.isBlank() || text.isBlank()) return text
        var current = text
        for (line in replaceRegexSpec.lines()) {
            val trimmed = line.trim()
            if (trimmed.isBlank()) continue
            current = applySingleLegadoRegex(current, trimmed)
        }
        return current
    }

    private fun evaluateWithoutJs(node: RowNode, rule: String, asHtml: Boolean): String {
        // Support `&&` combination
        val andParts = splitTopLevel(rule, "&&")
        if (andParts.size > 1) {
            val combined = andParts.mapNotNull { part ->
                evaluateWithoutJs(node, part.trim(), asHtml).takeIf { it.isNotBlank() }
            }
            return combined.joinToString("\n")
        }

        // Support `||` fallback
        for (alt in splitTopLevel(rule, "||")) {
            val trimmedAlt = alt.trim()
            if (trimmedAlt.isBlank()) continue
            val (selectorRule, regexRule) = splitRegexSuffix(trimmedAlt)
            var res = when (node) {
                is RowNode.Json -> evaluateJsonField(node.raw, stripRulePrefixes(selectorRule))
                is RowNode.Html -> evaluateHtmlField(node.element, selectorRule.trim(), asHtml)
            }
            if (regexRule != null) {
                res = applySingleLegadoRegex(res, regexRule)
            }
            if (res.isNotBlank()) return res.trim()
        }
        return ""
    }

    private fun evaluateHtmlField(root: Element, rawRule: String, asHtml: Boolean): String {
        val rule = rawRule.trim().removePrefix("@@").trim()
        if (rule.isBlank()) return if (asHtml) root.html() else root.text()

        if (rule.startsWith("@css:", ignoreCase = true)) {
            val cssBody = rule.substring(5).trim()
            val (cssSel, extractor) = splitTrailingOutputExtractor(cssBody)
            val els = if (cssSel.isBlank()) Elements(root) else safeCssSelect(root, cssSel)
            return extractFromElements(els, extractor, defaultHtml = asHtml)
        }

        if (rule.startsWith("//") || rule.startsWith("./") || rule.startsWith("@XPath:", ignoreCase = true)) {
            val xpath = rule.removePrefix("@XPath:").removePrefix("@xpath:").trim()
            return evaluateSimpleXpath(root, xpath, asHtml)
        }

        // Standalone output extractor like `text`, `href`, `html`, `textNodes`
        if (isOutputExtractor(rule) && !rule.contains("@") && !rule.contains(".")) {
            return extractFromElements(Elements(root), rule, defaultHtml = asHtml)
        }

        // Split by `@` for Legado selector chains (`class.info.0@tag.a.0@text`)
        val segments = rule.split("@").map { it.trim() }.filter { it.isNotBlank() }
        if (segments.isEmpty()) return ""

        val last = segments.last()
        val hasExtractor = isOutputExtractor(last)
        val navSegments = if (hasExtractor) segments.dropLast(1) else segments
        val extractor = if (hasExtractor) last else if (asHtml) "html" else "text"

        var current = Elements(root)
        for (seg in navSegments) {
            current = applySingleSelectorStep(current, seg)
            if (current.isEmpty()) return ""
        }
        return extractFromElements(current, extractor, defaultHtml = asHtml)
    }

    fun selectHtmlElements(root: Element, rawRule: String): List<Element> {
        val trimmed = rawRule.trim()
        if (trimmed.isBlank()) return emptyList()

        // Support `&&`
        val andParts = splitTopLevel(trimmed, "&&")
        if (andParts.size > 1) {
            return andParts.flatMap { selectHtmlElements(root, it) }
        }

        for (alt in splitTopLevel(trimmed, "||")) {
            val (selOnly, _) = splitRegexSuffix(alt.trim())
            val els = selectHtmlElementsForRule(root, selOnly, stripTrailingOutput = false)
            if (els.isNotEmpty()) return els
        }
        return emptyList()
    }

    private fun selectHtmlElementsForRule(
        root: Element,
        rawRule: String,
        stripTrailingOutput: Boolean,
    ): Elements {
        val rule = rawRule.trim().removePrefix("@@").trim()
        if (rule.isBlank()) return Elements(root)

        if (rule.startsWith("@css:", ignoreCase = true)) {
            val cssBody = rule.substring(5).trim()
            val (cssSel, _) = if (stripTrailingOutput) splitTrailingOutputExtractor(cssBody) else (cssBody to null)
            return if (cssSel.isBlank()) Elements(root) else safeCssSelect(root, cssSel)
        }

        if (rule.startsWith("//") || rule.startsWith("./") || rule.startsWith("@XPath:", ignoreCase = true)) {
            val xpath = rule.removePrefix("@XPath:").removePrefix("@xpath:").trim()
            val converted = convertSimpleXpath(xpath) ?: return Elements()
            val matched = safeCssSelect(root, converted.first)
            val idx = converted.second
            return if (idx != null && idx in 1..matched.size) Elements(matched[idx - 1]) else matched
        }

        val segments = rule.split("@").map { it.trim() }.filter { it.isNotBlank() }
        if (segments.isEmpty()) return Elements()

        val navSegments = if (stripTrailingOutput && isOutputExtractor(segments.last())) {
            segments.dropLast(1)
        } else {
            segments
        }

        var current = Elements(root)
        for (seg in navSegments) {
            current = applySingleSelectorStep(current, seg)
            if (current.isEmpty()) break
        }
        return current
    }

    private fun applySingleSelectorStep(inputs: Elements, rawSeg: String): Elements {
        val seg = rawSeg.trim()
        if (seg.isBlank() || inputs.isEmpty()) return Elements()

        // Parse trailing `!` exclusion or `.` index selector on Legado segments e.g. `dd!0` or `class.odd.0`
        val exclParts = seg.split("!")
        val mainSeg = exclParts[0].trim()
        val excludedIndices = if (exclParts.size > 1) {
            exclParts.drop(1).flatMap { it.split(":") }.mapNotNull { it.trim().toIntOrNull() }.toSet()
        } else {
            emptySet()
        }

        val matched = when {
            mainSeg == "children" -> {
                val out = Elements()
                for (el in inputs) out.addAll(el.children())
                out
            }
            mainSeg.startsWith("children.") -> {
                val idx = mainSeg.removePrefix("children.").toIntOrNull()
                val out = Elements()
                for (el in inputs) out.addAll(el.children())
                applyIndexFilter(out, idx)
            }
            mainSeg.startsWith("class.") -> {
                val (name, idx) = splitNameAndIndex(mainSeg.removePrefix("class."))
                val css = name.split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString("") { ".$it" }
                applyIndexFilter(selectEach(inputs, css), idx)
            }
            mainSeg.startsWith("id.") -> {
                val (name, idx) = splitNameAndIndex(mainSeg.removePrefix("id."))
                applyIndexFilter(selectEach(inputs, "#$name"), idx)
            }
            mainSeg.startsWith("tag.") -> {
                val (name, idx) = splitNameAndIndex(mainSeg.removePrefix("tag."))
                applyIndexFilter(selectEach(inputs, name), idx)
            }
            mainSeg.startsWith("text.") -> {
                val (needle, idx) = splitNameAndIndex(mainSeg.removePrefix("text."))
                val escaped = needle.replace("\"", "\\\"")
                val byAnchor = selectEach(inputs, "a:contains($escaped)")
                val hits = if (byAnchor.isNotEmpty()) byAnchor else selectEach(inputs, ":containsOwn($escaped)")
                applyIndexFilter(hits, idx)
            }
            else -> {
                // Plain CSS, possibly with trailing `.0` or `.-1` index (only if ending with `.digits` or `.-digits`)
                val idxMatch = Regex("""^(.*)\.(-?\d+)$""").matchEntire(mainSeg)
                if (idxMatch != null && !idxMatch.groupValues[1].endsWith("\\")) {
                    val css = idxMatch.groupValues[1].trim()
                    val idx = idxMatch.groupValues[2].toIntOrNull()
                    applyIndexFilter(selectEach(inputs, css), idx)
                } else {
                    selectEach(inputs, mainSeg)
                }
            }
        }

        if (excludedIndices.isEmpty()) return matched
        val filtered = Elements()
        val size = matched.size
        for (i in 0 until size) {
            val negIdx = i - size
            if (i !in excludedIndices && negIdx !in excludedIndices) {
                filtered.add(matched[i])
            }
        }
        return filtered
    }

    private fun splitNameAndIndex(rest: String): Pair<String, Int?> {
        val m = Regex("""^(.*)\.(-?\d+)$""").matchEntire(rest.trim())
        return if (m != null) {
            m.groupValues[1].trim() to m.groupValues[2].toIntOrNull()
        } else {
            rest.trim() to null
        }
    }

    private fun applyIndexFilter(elements: Elements, index: Int?): Elements {
        if (index == null || elements.isEmpty()) return elements
        val resolved = if (index < 0) elements.size + index else index
        return if (resolved in 0 until elements.size) {
            Elements(elements[resolved])
        } else {
            Elements()
        }
    }

    private fun selectEach(inputs: Elements, css: String): Elements {
        val out = Elements()
        if (css.isBlank()) return out
        val seen = HashSet<Element>()
        for (root in inputs) {
            val found = safeCssSelect(root, css)
            for (el in found) {
                if (seen.add(el)) out.add(el)
            }
        }
        return out
    }

    private fun safeCssSelect(root: Element, css: String): Elements {
        return runCatching { root.select(css) }.getOrDefault(Elements())
    }

    private fun extractFromElements(elements: Elements, extractor: String?, defaultHtml: Boolean): String {
        if (elements.isEmpty()) return ""
        val mode = extractor?.trim()?.ifBlank { null } ?: if (defaultHtml) "html" else "text"
        return when (mode) {
            "text" -> elements.joinToString("\n") { it.text().trim() }.trim()
            "ownText" -> elements.joinToString("\n") { it.ownText().trim() }.trim()
            "textNodes" -> elements.joinToString("\n") { el ->
                el.childNodes().mapNotNull { node ->
                    when (node) {
                        is TextNode -> node.wholeText.trim().takeIf { it.isNotBlank() }
                        is Element -> if (node.tagName().equals("br", true) || node.tagName().equals("p", true)) {
                            node.text().trim().takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                        else -> null
                    }
                }.joinToString("\n")
            }.trim()
            "html" -> elements.joinToString("\n") { it.html() }
            "all" -> elements.outerHtml()
            else -> {
                val first = elements.firstOrNull() ?: return ""
                first.attr(mode).trim()
            }
        }
    }

    private fun isOutputExtractor(token: String): Boolean {
        val t = token.trim()
        return t in setOf(
            "text", "ownText", "textNodes", "html", "all",
            "href", "src", "value", "content", "title", "alt",
            "data-src", "data-original", "data-url",
        )
    }

    private fun splitTrailingOutputExtractor(cssExpr: String): Pair<String, String?> {
        val atIdx = cssExpr.lastIndexOf('@')
        if (atIdx > 0) {
            val suffix = cssExpr.substring(atIdx + 1).trim()
            if (isOutputExtractor(suffix)) {
                return cssExpr.substring(0, atIdx).trim() to suffix
            }
        }
        return cssExpr.trim() to null
    }

    // =========================================================================
    // JSONPath subset (`$.data.list[*]`, `$.bookName`, `$[0].url`)
    // =========================================================================

    private fun evalJsonList(root: Any?, expr: String): List<Any?> {
        val path = expr.removePrefix("@json:").removePrefix("@Json:").trim()
        val value = evalJsonPathValue(root, path) ?: return emptyList()
        return when (value) {
            is JSONArray -> List(value.length()) { idx -> value.opt(idx) }
            is List<*> -> value
            else -> listOf(value)
        }
    }

    private fun evaluateJsonField(root: Any?, expr: String): String {
        val path = expr.removePrefix("@json:").removePrefix("@Json:").trim()
        if (path.isBlank() || path == "$") return root?.toString().orEmpty()
        val v = evalJsonPathValue(root, path) ?: return ""
        return when (v) {
            is JSONArray -> (0 until v.length()).mapNotNull { v.opt(it)?.toString() }.joinToString("\n")
            is List<*> -> v.mapNotNull { it?.toString() }.joinToString("\n")
            JSONObject.NULL -> ""
            else -> v.toString()
        }
    }

    private fun evalJsonPathValue(root: Any?, rawPath: String): Any? {
        var path = rawPath.trim()
        if (path.isBlank()) return root
        if (!path.startsWith("$")) {
            // Bare key like `bookName` relative to current JSONObject
            return if (root is JSONObject) root.opt(path) else null
        }
        path = path.removePrefix("$")
        if (path.isBlank()) return root

        var current: Any? = root
        val tokens = tokenizeJsonPath(path)
        for (tok in tokens) {
            val cur = current ?: return null
            if (cur == JSONObject.NULL) return null
            current = when {
                tok == "*" || tok == "[*]" -> {
                    when (cur) {
                        is JSONArray -> List(cur.length()) { i -> cur.opt(i) }
                        is List<*> -> cur
                        else -> null
                    }
                }
                tok.startsWith("[") && tok.endsWith("]") -> {
                    val idxStr = tok.removePrefix("[").removeSuffix("]").trim()
                    val idx = idxStr.toIntOrNull()
                    if (idx != null) {
                        when (cur) {
                            is JSONArray -> {
                                val realIdx = if (idx < 0) cur.length() + idx else idx
                                if (realIdx in 0 until cur.length()) cur.opt(realIdx) else null
                            }
                            is List<*> -> {
                                val realIdx = if (idx < 0) cur.size + idx else idx
                                cur.getOrNull(realIdx)
                            }
                            else -> null
                        }
                    } else {
                        val key = idxStr.trim('\'', '"')
                        if (cur is JSONObject) cur.opt(key) else null
                    }
                }
                else -> {
                    when (cur) {
                        is JSONObject -> cur.opt(tok)
                        is JSONArray -> {
                            (0 until cur.length()).mapNotNull { i ->
                                val item = cur.opt(i)
                                if (item is JSONObject) item.opt(tok) else null
                            }
                        }
                        is List<*> -> cur.mapNotNull { item ->
                            if (item is JSONObject) item.opt(tok) else null
                        }
                        else -> null
                    }
                }
            }
        }
        return current
    }

    private fun tokenizeJsonPath(path: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < path.length) {
            when (path[i]) {
                '.' -> i++
                '[' -> {
                    val end = path.indexOf(']', i)
                    if (end < 0) {
                        tokens.add(path.substring(i))
                        break
                    }
                    tokens.add(path.substring(i, end + 1))
                    i = end + 1
                }
                else -> {
                    var j = i
                    while (j < path.length && path[j] != '.' && path[j] != '[') j++
                    tokens.add(path.substring(i, j))
                    i = j
                }
            }
        }
        return tokens
    }

    // =========================================================================
    // Helpers: Regex suffix, <js>...</js>, @js:, XPath, Rhino sandbox
    // =========================================================================

    private fun splitRegexSuffix(rule: String): Pair<String, String?> {
        // Legado uses `##regex##replacement` or `##regex` (or `##regex##rep###` for first-only)
        val idx = rule.indexOf("##")
        if (idx < 0) return rule to null
        // Avoid treating `http://...##...` fragment anchors awkwardly, though in rules `##` is regex.
        return rule.substring(0, idx).trim() to rule.substring(idx).trim()
    }

    private fun applySingleLegadoRegex(text: String, spec: String): String {
        val body = spec.removePrefix("##")
        if (body.isBlank()) return text
        val firstOnly = body.endsWith("###")
        val cleanBody = if (firstOnly) body.removeSuffix("###") else body
        val sepIdx = cleanBody.indexOf("##")
        val patternStr = if (sepIdx >= 0) cleanBody.substring(0, sepIdx) else cleanBody
        val replacement = if (sepIdx >= 0) cleanBody.substring(sepIdx + 2) else ""
        if (patternStr.isBlank()) return text

        return runCatching {
            val regex = Regex(patternStr, setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
            if (firstOnly) {
                regex.replaceFirst(text, replacement)
            } else {
                regex.replace(text, replacement)
            }
        }.getOrDefault(text)
    }

    private fun extractJsStages(raw: String): Pair<String, List<String>> {
        val scripts = mutableListOf<String>()
        var remaining = raw

        // Extract `<js>...</js>` blocks in order
        val jsTagRegex = Regex("""<js>([\s\S]*?)</js>""", RegexOption.IGNORE_CASE)
        val sb = StringBuilder()
        var lastEnd = 0
        for (match in jsTagRegex.findAll(remaining)) {
            sb.append(remaining, lastEnd, match.range.first)
            val code = match.groupValues[1].trim()
            if (code.isNotBlank()) scripts.add(code)
            lastEnd = match.range.last + 1
        }
        sb.append(remaining, lastEnd, remaining.length)
        remaining = sb.toString().trim()

        // Extract trailing `@js:...`
        val atJsIdx = remaining.indexOf("@js:", ignoreCase = true)
        if (atJsIdx >= 0) {
            val code = remaining.substring(atJsIdx + 4).trim()
            if (code.isNotBlank()) scripts.add(code)
            remaining = remaining.substring(0, atJsIdx).trim()
        }

        return remaining to scripts
    }

    private fun stripRulePrefixes(raw: String): String {
        return raw.trim()
            .removePrefix("@@")
            .trim()
    }

    private fun splitTopLevel(input: String, delimiter: String): List<String> {
        if (!input.contains(delimiter)) return listOf(input)
        // Only split outside <js>...</js>
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        var inJsTag = false
        while (i < input.length) {
            if (!inJsTag && input.startsWith("<js>", i, ignoreCase = true)) {
                inJsTag = true
                cur.append("<js>")
                i += 4
                continue
            }
            if (inJsTag && input.startsWith("</js>", i, ignoreCase = true)) {
                inJsTag = false
                cur.append("</js>")
                i += 5
                continue
            }
            if (!inJsTag && input.startsWith(delimiter, i)) {
                result.add(cur.toString())
                cur.clear()
                i += delimiter.length
                continue
            }
            cur.append(input[i])
            i++
        }
        result.add(cur.toString())
        return result
    }

    private fun evaluateSimpleXpath(root: Element, xpath: String, asHtml: Boolean): String {
        val attrMatch = Regex("""^(.*?)/@([A-Za-z0-9_-]+)$""").matchEntire(xpath)
        val pathOnly = attrMatch?.groupValues?.get(1)?.trim() ?: xpath
        val attrName = attrMatch?.groupValues?.get(2)?.trim()
        val converted = convertSimpleXpath(pathOnly) ?: return ""
        val matched = safeCssSelect(root, converted.first)
        val idx = converted.second
        val targetEls = if (idx != null && idx in 1..matched.size) Elements(matched[idx - 1]) else matched
        return when {
            attrName != null -> targetEls.firstOrNull()?.attr(attrName).orEmpty().trim()
            asHtml -> targetEls.outerHtml()
            else -> targetEls.text().trim()
        }
    }

    private fun convertSimpleXpath(xpath: String): Pair<String, Int?>? {
        var working = xpath.trim().removePrefix(".//").removePrefix("//")
        working = working.removeSuffix("/text()").removeSuffix("/node()").trim()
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

    /**
     * Minimal Java helper exposed to Rhino `@js:` / `<js>` scripts as `java`.
     */
    class JavaBridge {
        fun base64Decode(str: String?): String {
            if (str.isNullOrBlank()) return ""
            return runCatching {
                String(Base64.decode(str.trim(), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault(str)
        }

        fun base64Encode(str: String?): String {
            if (str == null) return ""
            return Base64.encodeToString(str.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }

        fun encodeURI(str: String?): String {
            if (str == null) return ""
            return runCatching { URLEncoder.encode(str, "UTF-8") }.getOrDefault(str)
        }

        fun md5Encode(str: String?): String {
            if (str == null) return ""
            val bytes = MessageDigest.getInstance("MD5").digest(str.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    private fun runLegadoRhino(script: String, input: String, baseUrl: String): String {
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
            ScriptableObject.putProperty(scope, "result", input)
            ScriptableObject.putProperty(scope, "r", input)
            ScriptableObject.putProperty(scope, "baseUrl", baseUrl)
            ScriptableObject.putProperty(scope, "java", RhinoContext.javaToJS(JavaBridge(), scope))
            val evalRet = cx.evaluateString(scope, script, "legado_rule", 1, null)
            when {
                evalRet != null && evalRet !== Undefined.instance -> RhinoContext.toString(evalRet)
                else -> {
                    val updatedResult = ScriptableObject.getProperty(scope, "result")
                    val updatedR = ScriptableObject.getProperty(scope, "r")
                    when {
                        updatedResult !== Scriptable.NOT_FOUND && updatedResult != null -> RhinoContext.toString(updatedResult)
                        updatedR !== Scriptable.NOT_FOUND && updatedR != null -> RhinoContext.toString(updatedR)
                        else -> input
                    }
                }
            }
        } catch (_: Throwable) {
            input
        } finally {
            RhinoContext.exit()
        }
    }
}
