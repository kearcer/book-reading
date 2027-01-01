package com.sonovel.android.network

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.sonovel.android.engine.NativeBookEngine
import com.sonovel.android.engine.SourceManager
import com.sonovel.android.model.AppSettings
import com.sonovel.android.model.BookSearchItem
import com.sonovel.android.model.LocalBook
import com.sonovel.android.model.SearchResponse
import com.sonovel.android.model.ServerStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class BookApiClient(private val context: Context) {
    val sourceManager = SourceManager(context)
    private val nativeEngine = NativeBookEngine(context, sourceManager)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun builtInSourceCount(): Int = nativeEngine.sourceCount()

    fun localBooksDir(): File {
        return File(context.filesDir, "books").apply { mkdirs() }
    }

    fun listLocalBooks(): List<LocalBook> {
        val dir = localBooksDir()
        return (dir.listFiles() ?: emptyArray())
            .filter { it.isFile }
            .map {
                LocalBook(
                    file = it,
                    name = it.name,
                    sizeBytes = it.length(),
                    modifiedMs = it.lastModified(),
                )
            }
            .sortedByDescending { it.modifiedMs }
    }

    suspend fun getStatus(baseUrl: String): ServerStatus = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$baseUrl/api/status").get().build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("服务返回异常 HTTP ${resp.code}")
            }
            val json = JSONObject(body)
            val sn = json.optJSONObject("sonovel") ?: JSONObject()
            val ln = json.optJSONObject("lncrawl") ?: JSONObject()
            ServerStatus(
                sonovelOk = sn.optBoolean("ok", false),
                sonovelEnabled = sn.optBoolean("enabled", true),
                sonovelVersion = sn.optString("version", ""),
                lncrawlReady = ln.optBoolean("ready", false),
                lncrawlSources = ln.optInt("totalSources", 0),
            )
        }
    }

    suspend fun search(
        settings: AppSettings,
        keyword: String,
        scope: String,
        onPartialUpdate: (suspend (items: List<BookSearchItem>, completedSources: Int, totalSources: Int, errors: List<String>) -> Unit)? = null,
    ): SearchResponse {
        if (settings.useBuiltInEngine) {
            return nativeEngine.search(keyword, onPartialUpdate)
        }
        return searchExternal(settings.serverUrl, keyword, scope)
    }

    private suspend fun searchExternal(baseUrl: String, keyword: String, scope: String): SearchResponse =
        withContext(Dispatchers.IO) {
            val url = "$baseUrl/api/search/unified?kw=${Uri.encode(keyword)}&scope=${Uri.encode(scope)}"
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("搜索失败 HTTP ${resp.code}")
                }
                val root = JSONObject(body)
                val data = root.optJSONObject("data") ?: JSONObject()
                val arr = data.optJSONArray("items")
                val errArr = data.optJSONArray("errors")

                val items = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            add(
                                BookSearchItem(
                                    engine = obj.optString("engine", "sonovel"),
                                    bookName = obj.optString("bookName", ""),
                                    author = obj.optString("author", "-"),
                                    latestChapter = obj.optString("latestChapter", "-"),
                                    lastUpdateTime = obj.optString("lastUpdateTime", "-"),
                                    sourceName = obj.optString("sourceName", "-"),
                                    url = obj.optString("url", ""),
                                    rawJson = obj.optJSONObject("raw") ?: JSONObject(),
                                )
                            )
                        }
                    }
                }
                val errors = buildList {
                    if (errArr != null) {
                        for (i in 0 until errArr.length()) {
                            add(errArr.optString(i))
                        }
                    }
                }
                SearchResponse(items = items, errors = errors)
            }
        }

    suspend fun downloadBookToPhone(
        baseUrl: String,
        item: BookSearchItem,
        format: String,
        onProgress: suspend (message: String, current: Int, total: Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (item.engine == "native") {
            val localFile = nativeEngine.downloadBook(item, localBooksDir(), format, onProgress)
            exportToPublicDownloads(localFile)
            onProgress("已保存到手机 Downloads/SoNovel", 100, 100)
            return@withContext localFile
        }

        val filename = if (item.engine == "lncrawl") {
            fetchViaLncrawl(baseUrl, item, format, onProgress)
        } else {
            fetchViaSonovel(baseUrl, item, format, onProgress)
        }

        onProgress("正在从电脑拉取电子书到手机...", 90, 100)
        val localFile = downloadFileFromServer(baseUrl, filename)
        exportToPublicDownloads(localFile)
        onProgress("已保存到手机 Downloads/SoNovel", 100, 100)
        localFile
    }

    private suspend fun fetchViaSonovel(
        baseUrl: String,
        item: BookSearchItem,
        format: String,
        onProgress: suspend (String, Int, Int) -> Unit,
    ): String {
        onProgress("[SoNovel] 正在抓取《${item.bookName}》...", 10, 100)
        val beforeNames = fetchServerBookNames(baseUrl)

        val builder = Uri.parse("$baseUrl/api/book-fetch").buildUpon()
        val raw = item.rawJson
        val keys = raw.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = raw.opt(k)
            if (v != null && v != JSONObject.NULL) {
                builder.appendQueryParameter(k, v.toString())
            }
        }
        builder.appendQueryParameter("format", format)

        val req = Request.Builder().url(builder.build().toString()).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val msg = resp.body?.string().orEmpty()
                throw IllegalStateException("SoNovel 下载失败 (${resp.code}): $msg")
            }
        }

        val afterBooks = fetchServerBooks(baseUrl)
        val newest = afterBooks.firstOrNull { !beforeNames.contains(it.first) }
            ?: afterBooks.firstOrNull()
            ?: throw IllegalStateException("服务端未找到生成后的电子书文件")
        return newest.first
    }

    private suspend fun fetchViaLncrawl(
        baseUrl: String,
        item: BookSearchItem,
        format: String,
        onProgress: suspend (String, Int, Int) -> Unit,
    ): String {
        val actualFmt = if (format == "pdf" || format == "html") "epub" else format
        onProgress("[lncrawl] 正在提交《${item.bookName}》...", 0, 100)

        val payload = JSONObject()
            .put("url", item.url)
            .put("format", actualFmt)
            .put("bookName", item.bookName)
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val startReq = Request.Builder()
            .url("$baseUrl/api/lncrawl/download")
            .post(payload)
            .build()

        val jobId = client.newCall(startReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val json = JSONObject(body)
            if (!resp.isSuccessful) {
                throw IllegalStateException(json.optString("message", "lncrawl 任务提交失败"))
            }
            json.getString("jobId")
        }

        while (true) {
            delay(650)
            val statusReq = Request.Builder()
                .url("$baseUrl/api/lncrawl/job?jobId=${Uri.encode(jobId)}")
                .get()
                .build()
            val job = client.newCall(statusReq).execute().use { resp ->
                JSONObject(resp.body?.string().orEmpty())
            }
            val status = job.optString("status")
            val message = job.optString("message", "正在下载...")
            val current = job.optInt("current", 0)
            val total = job.optInt("total", 0)
            onProgress("[lncrawl] $message", current, total)

            if (status == "done") {
                return job.getString("filename")
            }
            if (status == "error") {
                throw IllegalStateException(job.optString("error", "lncrawl 下载失败"))
            }
        }
    }

    private fun fetchServerBookNames(baseUrl: String): Set<String> {
        return fetchServerBooks(baseUrl).map { it.first }.toSet()
    }

    private fun fetchServerBooks(baseUrl: String): List<Pair<String, Long>> {
        val req = Request.Builder().url("$baseUrl/api/local-books").get().build()
        return client.newCall(req).execute().use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            val arr = root.optJSONArray("data") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(obj.optString("name") to obj.optLong("timestamp", 0L))
                }
            }.sortedByDescending { it.second }
        }
    }

    private fun downloadFileFromServer(baseUrl: String, filename: String): File {
        val url = "$baseUrl/api/book-download?filename=${Uri.encode(filename)}"
        val req = Request.Builder().url(url).get().build()
        val target = File(localBooksDir(), filename)

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("拉取文件失败 HTTP ${resp.code}")
            }
            val stream = resp.body?.byteStream()
                ?: throw IllegalStateException("服务端返回空文件流")
            FileOutputStream(target).use { out ->
                stream.copyTo(out)
            }
        }
        return target
    }

    private fun exportToPublicDownloads(sourceFile: File) {
        val mime = when (sourceFile.extension.lowercase()) {
            "epub" -> "application/epub+zip"
            "txt" -> "text/plain"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SoNovel")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
            }
        } else {
            @Suppress("DEPRECATION")
            val pubDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SoNovel"
            ).apply { mkdirs() }
            runCatching {
                sourceFile.copyTo(File(pubDir, sourceFile.name), overwrite = true)
            }
        }
    }
}
