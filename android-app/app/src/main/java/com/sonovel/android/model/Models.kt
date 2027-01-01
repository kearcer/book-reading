package com.sonovel.android.model

import org.json.JSONObject
import java.io.File

data class BookSearchItem(
    val engine: String,
    val bookName: String,
    val author: String,
    val latestChapter: String,
    val lastUpdateTime: String,
    val sourceName: String,
    val url: String,
    val rawJson: JSONObject,
)

data class SearchResponse(
    val items: List<BookSearchItem>,
    val errors: List<String>,
)

data class ServerStatus(
    val sonovelOk: Boolean,
    val sonovelEnabled: Boolean,
    val sonovelVersion: String,
    val lncrawlReady: Boolean,
    val lncrawlSources: Int,
)

data class LocalBook(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
)

data class AppSettings(
    val useBuiltInEngine: Boolean,
    val serverUrl: String,
    val davUrl: String,
    val davUser: String,
    val davPassword: String,
    val davRemoteDir: String,
    val autoUploadDav: Boolean,
    val ghProxyPrefix: String,
)
