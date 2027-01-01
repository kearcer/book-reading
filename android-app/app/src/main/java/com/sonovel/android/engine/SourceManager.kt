package com.sonovel.android.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Manages built-in and user-imported SoNovel JSON/JSON5 book sources, including
 * enable/disable persistence and URL/text/file imports.
 */
class SourceManager(private val context: Context) {

    private val prefs = context.getSharedPreferences("sonovel_sources", Context.MODE_PRIVATE)
    private val customFile = File(File(context.filesDir, "rules").apply { mkdirs() }, "custom_sources.json")
    private val lock = Any()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedRules: List<SourceRule> = loadAllRules()

    fun getAllRules(): List<SourceRule> = cachedRules

    fun getActiveSearchRules(): List<SourceRule> {
        val disabledKeys = getDisabledKeys()
        return cachedRules.filter { rule ->
            !rule.disabled &&
                rule.search != null &&
                !rule.search.disabled &&
                rule.storageKey !in disabledKeys
        }
    }

    fun getManageItems(): List<SourceManageItem> {
        val disabledKeys = getDisabledKeys()
        return cachedRules.map { rule ->
            SourceManageItem(
                key = rule.storageKey,
                name = rule.name,
                url = rule.url,
                comment = rule.comment,
                isCustom = rule.isCustom,
                enabled = !rule.disabled && rule.storageKey !in disabledKeys,
                searchable = rule.search != null && !rule.search.disabled,
            )
        }
    }

    fun setSourceEnabled(key: String, enabled: Boolean) {
        synchronized(lock) {
            val next = getDisabledKeys().toMutableSet()
            if (enabled) next.remove(key) else next.add(key)
            prefs.edit().putStringSet(KEY_DISABLED, next).apply()
        }
    }

    fun enableAllSources() {
        synchronized(lock) {
            prefs.edit().remove(KEY_DISABLED).apply()
        }
    }

    fun deleteCustomSource(key: String): Boolean {
        synchronized(lock) {
            val currentArr = readCustomJsonArray()
            val kept = JSONArray()
            var removed = false
            for (i in 0 until currentArr.length()) {
                val obj = currentArr.optJSONObject(i) ?: continue
                val objKey = ruleKeyOf(obj)
                if (objKey == key) {
                    removed = true
                } else {
                    kept.put(obj)
                }
            }
            if (removed) {
                customFile.writeText(kept.toString(2), Charsets.UTF_8)
                val next = getDisabledKeys().toMutableSet()
                next.remove(key)
                prefs.edit().putStringSet(KEY_DISABLED, next).apply()
                cachedRules = loadAllRules()
            }
            return removed
        }
    }

    fun clearCustomSources(): Int {
        synchronized(lock) {
            val count = readCustomJsonArray().length()
            if (customFile.exists()) customFile.delete()
            cachedRules = loadAllRules()
            return count
        }
    }

    suspend fun importFromUrl(url: String): ImportResult = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            "请输入以 http:// 或 https:// 开头的书源链接"
        }
        val req = Request.Builder()
            .url(trimmed)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        val bodyText = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("获取书源失败：HTTP ${resp.code}")
            }
            resp.body?.string().orEmpty()
        }
        importFromText(bodyText)
    }

    fun importFromText(rawText: String): ImportResult {
        val sanitized = sanitizeJson5(rawText)
        val parsed = runCatching { JSONTokener(sanitized).nextValue() }
            .getOrElse { err -> throw IllegalArgumentException("JSON 格式解析失败：${err.message}") }

        val incoming = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> JSONArray().put(parsed)
            else -> throw IllegalArgumentException("书源内容必须是 JSON 数组 [...] 或单个 JSON 对象 {...}")
        }

        synchronized(lock) {
            val existingArr = readCustomJsonArray()
            val byKey = LinkedHashMap<String, JSONObject>()
            for (i in 0 until existingArr.length()) {
                val obj = existingArr.optJSONObject(i) ?: continue
                val key = ruleKeyOf(obj)
                if (key.isNotBlank()) byKey[key] = obj
            }

            var added = 0
            var updated = 0
            var skipped = 0
            var rssSkipped = 0
            val initialDisabledToAdd = mutableSetOf<String>()

            for (i in 0 until incoming.length()) {
                val rawObj = incoming.optJSONObject(i)
                if (rawObj == null) {
                    skipped++
                    continue
                }

                if (LegadoRuleEngine.isRssSourceObject(rawObj)) {
                    rssSkipped++
                    skipped++
                    continue
                }

                val (normalizedObj, initDisabled) = if (LegadoRuleEngine.isLegadoBookSource(rawObj) && !isValidRuleObject(rawObj)) {
                    val converted = LegadoRuleEngine.convertBookSource(rawObj)
                    if (converted == null) {
                        skipped++
                        continue
                    }
                    converted.canonicalJson to converted.initiallyDisabled
                } else {
                    if (!isValidRuleObject(rawObj)) {
                        skipped++
                        continue
                    }
                    rawObj to false
                }

                val key = ruleKeyOf(normalizedObj)
                if (key.isBlank()) {
                    skipped++
                    continue
                }
                if (byKey.containsKey(key)) {
                    updated++
                } else {
                    added++
                }
                if (initDisabled) {
                    initialDisabledToAdd.add(key)
                }
                byKey[key] = normalizedObj
            }

            if (added == 0 && updated == 0) {
                if (rssSkipped > 0) {
                    throw IllegalArgumentException(
                        "检测到阅读(Legado) RSS 网页书签（如 sourceName/sourceUrl），仅含网址导航、没有搜书与正文规则；请导入包含 bookSourceName 与 ruleSearch 的真实书源 JSON"
                    )
                }
                throw IllegalArgumentException(
                    "未发现有效书源规则（支持 SoNovel 格式或阅读 Legado BookSource 格式）"
                )
            }

            val merged = JSONArray()
            byKey.values.forEach { merged.put(it) }
            customFile.writeText(merged.toString(2), Charsets.UTF_8)
            if (initialDisabledToAdd.isNotEmpty()) {
                val nextDisabled = getDisabledKeys().toMutableSet()
                nextDisabled.addAll(initialDisabledToAdd)
                prefs.edit().putStringSet(KEY_DISABLED, nextDisabled).apply()
            }
            cachedRules = loadAllRules()
            return ImportResult(added = added, updated = updated, skipped = skipped)
        }
    }

    fun reloadRules() {
        synchronized(lock) {
            cachedRules = loadAllRules()
        }
    }

    private fun getDisabledKeys(): Set<String> {
        return prefs.getStringSet(KEY_DISABLED, emptySet()) ?: emptySet()
    }

    private fun readCustomJsonArray(): JSONArray {
        if (!customFile.exists()) return JSONArray()
        val text = runCatching { customFile.readText(Charsets.UTF_8) }.getOrDefault("")
        if (text.isBlank()) return JSONArray()
        return runCatching { JSONArray(text) }.getOrDefault(JSONArray())
    }

    private fun loadAllRules(): List<SourceRule> {
        val list = mutableListOf<SourceRule>()
        var nextId = 1

        // Custom sources are placed first so user-added rules take priority on identical matches.
        val customArr = readCustomJsonArray()
        for (i in 0 until customArr.length()) {
            val obj = customArr.optJSONObject(i) ?: continue
            list.add(parseSourceRule(nextId++, obj, isCustom = true))
        }

        val bundledFiles = listOf("rules/extra.json", "rules/main.json", "rules/rate-limit.json")
        for (assetPath in bundledFiles) {
            val jsonText = runCatching {
                context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull() ?: continue
            val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(parseSourceRule(nextId++, obj, isCustom = false))
            }
        }
        return list
    }

    private fun isValidRuleObject(obj: JSONObject): Boolean {
        val hasIdentity = obj.optString("name").isNotBlank() || obj.optString("url").isNotBlank()
        val search = obj.optJSONObject("search") ?: return false
        val hasSearch = search.optString("url").isNotBlank() &&
            search.optString("result").isNotBlank() &&
            search.optString("bookName").isNotBlank()
        val chapter = obj.optJSONObject("chapter") ?: return false
        val hasChapter = chapter.optString("content").isNotBlank()
        return hasIdentity && hasSearch && hasChapter
    }

    private fun ruleKeyOf(obj: JSONObject): String {
        return obj.optString("url", "").trim().ifBlank { obj.optString("name", "").trim() }
    }

    private fun parseSourceRule(id: Int, obj: JSONObject, isCustom: Boolean): SourceRule {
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
                bodyTemplate = it.optString("bodyTemplate", ""),
                charset = it.optString("charset", "UTF-8"),
                headersJson = it.optString("headersJson", ""),
                cookies = it.optString("cookies", ""),
                result = it.optString("result", ""),
                bookName = it.optString("bookName", ""),
                bookUrl = it.optString("bookUrl", ""),
                author = it.optString("author", ""),
                latestChapter = it.optString("latestChapter", ""),
                lastUpdateTime = it.optString("lastUpdateTime", ""),
                nextPage = it.optString("nextPage", ""),
                timeoutSec = it.optLong("timeout", 15L).coerceAtLeast(8L),
            )
        }

        val name = obj.optString("name", "").ifBlank {
            obj.optString("url", "书源$id")
        }

        return SourceRule(
            id = id,
            url = obj.optString("url", ""),
            name = name,
            comment = obj.optString("comment", ""),
            isCustom = isCustom,
            isLegado = obj.optString("engineFormat", "") == "legado",
            headersJson = obj.optString("headersJson", ""),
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
                urlRule = tObj.optString("urlRule", ""),
                baseUri = tObj.optString("baseUri", ""),
                list = tObj.optString("list", ""),
                item = tObj.optString("item", ""),
                itemTitle = tObj.optString("itemTitle", ""),
                itemUrl = tObj.optString("itemUrl", ""),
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
                replaceRegex = cObj.optString("replaceRegex", ""),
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
        private const val KEY_DISABLED = "disabled_source_keys"

        /**
         * Strip JSON5 single-line/block comments outside quoted strings and trailing commas
         * so standard org.json parsers accept SoNovel .json5 templates cleanly.
         */
        fun sanitizeJson5(input: String): String {
            val out = StringBuilder(input.length)
            var inString = false
            var quoteChar = '"'
            var escaped = false
            var i = 0
            val n = input.length

            while (i < n) {
                val c = input[i]
                if (inString) {
                    out.append(c)
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == quoteChar) {
                        inString = false
                    }
                    i++
                    continue
                }

                if (c == '"' || c == '\'') {
                    inString = true
                    quoteChar = c
                    out.append(c)
                    i++
                    continue
                }

                if (c == '/' && i + 1 < n && input[i + 1] == '/') {
                    i += 2
                    while (i < n && input[i] != '\n') i++
                    continue
                }

                if (c == '/' && i + 1 < n && input[i + 1] == '*') {
                    i += 2
                    while (i + 1 < n && !(input[i] == '*' && input[i + 1] == '/')) i++
                    i += 2
                    continue
                }

                out.append(c)
                i++
            }

            // Remove trailing commas before ']' or '}' outside strings.
            return out.toString().replace(Regex(",\\s*([}\\]])"), "$1").trim()
        }
    }
}
