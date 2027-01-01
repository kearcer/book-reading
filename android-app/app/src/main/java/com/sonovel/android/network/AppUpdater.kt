package com.sonovel.android.network

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
)

/**
 * Checks GitHub Releases for newer versions and downloads installable APKs in-app.
 */
class AppUpdater(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun currentVersionName(): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    suspend fun checkForUpdate(ghProxyPrefix: String = ""): AppReleaseInfo? =
        withContext(Dispatchers.IO) {
            val latest = fetchLatestReleaseFromApi() ?: fetchLatestReleaseFromWeb()
            if (latest != null && isNewerVersion(latest.versionName, currentVersionName())) {
                val proxiedUrl = applyProxyPrefix(latest.apkUrl, ghProxyPrefix)
                latest.copy(apkUrl = proxiedUrl)
            } else {
                null
            }
        }

    suspend fun downloadApk(
        release: AppReleaseInfo,
        onProgress: suspend (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean up older cached APKs before downloading.
        updatesDir.listFiles()?.forEach { old ->
            if (old.isFile && old.name != release.apkName) old.delete()
        }

        val outFile = File(updatesDir, release.apkName.ifBlank { "BookReading-${release.tagName}.apk" })
        val req = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("下载更新失败：HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("更新包响应体为空")
            val total = body.contentLength().takeIf { it > 0 } ?: release.apkSizeBytes
            var downloaded = 0L
            var lastReported = 0L

            body.byteStream().use { input ->
                FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReported >= 64 * 1024 || downloaded == total) {
                            lastReported = downloaded
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
        }

        if (!outFile.exists() || outFile.length() < 100_000L) {
            outFile.delete()
            throw IllegalStateException("下载的安装包不完整，请重试或配置 GitHub 加速地址")
        }
        outFile
    }

    private fun fetchLatestReleaseFromApi(): AppReleaseInfo? {
        val req = Request.Builder()
            .url(GITHUB_API_LATEST)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/vnd.github+json")
            .get()
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val json = JSONObject(resp.body?.string().orEmpty())
                val tag = json.optString("tag_name").trim()
                if (tag.isBlank()) return@runCatching null
                val notes = json.optString("body", "").trim()
                val assets = json.optJSONArray("assets") ?: return@runCatching null

                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        val url = asset.optString("browser_download_url", "")
                        if (url.isNotBlank()) {
                            return@runCatching AppReleaseInfo(
                                tagName = tag,
                                versionName = tag.removePrefix("v").removePrefix("V"),
                                releaseNotes = notes.ifBlank { "包含功能优化与问题修复。" },
                                apkName = name,
                                apkUrl = url,
                                apkSizeBytes = asset.optLong("size", 0L),
                            )
                        }
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun fetchLatestReleaseFromWeb(): AppReleaseInfo? {
        // Fallback when api.github.com hits unauthenticated rate limit.
        return runCatching {
            val latestReq = Request.Builder()
                .url(GITHUB_WEB_LATEST)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val finalUrl = client.newCall(latestReq).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.request.url.toString()
            }
            val tag = finalUrl.substringAfterLast("/tag/").substringBefore('?').trim()
            if (tag.isBlank() || tag == finalUrl) return@runCatching null

            val assetsReq = Request.Builder()
                .url("https://github.com/$REPO_SLUG/releases/expanded_assets/$tag")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val html = client.newCall(assetsReq).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string().orEmpty()
            }
            val match = Regex("""/$REPO_SLUG/releases/download/[^"'\s<]+\.apk""").find(html)
                ?: return@runCatching null
            val relPath = match.value
            val apkName = relPath.substringAfterLast('/')
            AppReleaseInfo(
                tagName = tag,
                versionName = tag.removePrefix("v").removePrefix("V"),
                releaseNotes = "检测到新版本 $tag，可点击立即下载更新。",
                apkName = apkName,
                apkUrl = "https://github.com$relPath",
                apkSizeBytes = 0L,
            )
        }.getOrNull()
    }

    private fun applyProxyPrefix(url: String, proxyPrefix: String): String {
        val clean = proxyPrefix.trim()
        if (clean.isBlank()) return url
        val normalized = if (clean.endsWith("/")) clean else "$clean/"
        return normalized + url
    }

    companion object {
        private const val REPO_SLUG = "kearcer/book-reading"
        private const val GITHUB_API_LATEST = "https://api.github.com/repos/$REPO_SLUG/releases/latest"
        private const val GITHUB_WEB_LATEST = "https://github.com/$REPO_SLUG/releases/latest"
        private const val USER_AGENT = "BookReadingAndroidUpdater/1.0"

        fun isNewerVersion(remote: String, current: String): Boolean {
            val rParts = parseSemver(remote)
            val cParts = parseSemver(current)
            val maxLen = maxOf(rParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val rVal = rParts.getOrElse(i) { 0 }
                val cVal = cParts.getOrElse(i) { 0 }
                if (rVal != cVal) return rVal > cVal
            }
            return false
        }

        private fun parseSemver(raw: String): List<Int> {
            val clean = raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore('-')
            return clean.split('.').mapNotNull { it.toIntOrNull() }
        }
    }
}
