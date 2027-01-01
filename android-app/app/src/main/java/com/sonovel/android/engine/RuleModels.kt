package com.sonovel.android.engine

data class SearchRule(
    val disabled: Boolean = false,
    val url: String = "",
    val method: String = "get",
    val data: String = "",
    val bodyTemplate: String = "",
    val charset: String = "UTF-8",
    val headersJson: String = "",
    val cookies: String = "",
    val result: String = "",
    val bookName: String = "",
    val bookUrl: String = "",
    val author: String = "",
    val latestChapter: String = "",
    val lastUpdateTime: String = "",
    val nextPage: String = "",
    val timeoutSec: Long = 15L,
)

data class BookRule(
    val url: String = "",
    val bookName: String = "",
    val author: String = "",
    val intro: String = "",
    val coverUrl: String = "",
    val latestChapter: String = "",
    val lastUpdateTime: String = "",
)

data class TocRule(
    val url: String = "",
    val urlRule: String = "",
    val baseUri: String = "",
    val list: String = "",
    val item: String = "",
    val itemTitle: String = "",
    val itemUrl: String = "",
    val nextPage: String = "",
    val isDesc: Boolean = false,
)

data class ChapterRule(
    val title: String = "",
    val content: String = "",
    val paragraphTagClosed: Boolean = false,
    val paragraphTag: String = "",
    val filterTxt: String = "",
    val filterTag: String = "",
    val replaceRegex: String = "",
    val nextPage: String = "",
    val nextPageInJs: String = "",
    val nextChapterLink: String = "",
    val timeoutSec: Long = 20L,
)

data class CrawlRule(
    val concurrency: Int = 6,
    val minIntervalMs: Long = 200L,
    val maxIntervalMs: Long = 400L,
    val maxAttempts: Int = 3,
    val retryMinIntervalMs: Long = 1000L,
)

data class SourceRule(
    val id: Int,
    val url: String,
    val name: String,
    val comment: String = "",
    val isCustom: Boolean = false,
    val isLegado: Boolean = false,
    val headersJson: String = "",
    val disabled: Boolean = false,
    val search: SearchRule? = null,
    val book: BookRule = BookRule(),
    val toc: TocRule = TocRule(),
    val chapter: ChapterRule = ChapterRule(),
    val crawl: CrawlRule = CrawlRule(),
) {
    val storageKey: String
        get() = url.trim().ifBlank { name.trim() }
}

data class SourceManageItem(
    val key: String,
    val name: String,
    val url: String,
    val comment: String,
    val isCustom: Boolean,
    val enabled: Boolean,
    val searchable: Boolean,
)

data class ImportResult(
    val added: Int,
    val updated: Int,
    val skipped: Int,
)

data class ChapterEntry(
    val index: Int,
    val title: String,
    val url: String,
)

data class ChapterContent(
    val index: Int,
    val title: String,
    val paragraphs: List<String>,
)
