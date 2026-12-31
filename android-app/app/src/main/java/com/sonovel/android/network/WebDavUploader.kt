package com.sonovel.android.network

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * WebDAV uploader tailored for Jianguoyun (坚果云) and standard WebDAV servers.
 */
class WebDavUploader {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    suspend fun testConnection(
        baseUrl: String,
        username: String,
        password: String,
        remoteDir: String,
    ): String = withContext(Dispatchers.IO) {
        validateCredentials(baseUrl, username, password)
        val auth = Credentials.basic(username.trim(), password.trim(), Charsets.UTF_8)
        val normalizedBase = ensureTrailingSlash(baseUrl)

        val propfindBody = """
            <?xml version="1.0" encoding="utf-8" ?>
            <D:propfind xmlns:D="DAV:">
              <D:prop><D:displayname/></D:prop>
            </D:propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())

        val req = Request.Builder()
            .url(normalizedBase)
            .header("Authorization", auth)
            .header("Depth", "0")
            .method("PROPFIND", propfindBody)
            .build()

        client.newCall(req).execute().use { resp ->
            if (resp.code == 401) {
                throw IllegalStateException("坚果云认证失败 (401)，请确认使用的是网页端生成的「第三方应用密码」")
            }
            if (resp.code !in listOf(200, 207)) {
                throw IllegalStateException("坚果云连接失败：HTTP ${resp.code}")
            }
        }

        ensureRemoteDirectories(normalizedBase, auth, remoteDir)
        val cleanDir = remoteDir.trim().trim('/')
        if (cleanDir.isEmpty()) "连接成功（根目录）" else "连接成功，目标目录已就绪：/$cleanDir"
    }

    suspend fun uploadFile(
        baseUrl: String,
        username: String,
        password: String,
        remoteDir: String,
        file: File,
    ): String = withContext(Dispatchers.IO) {
        validateCredentials(baseUrl, username, password)
        require(file.exists() && file.isFile) { "本地文件不存在: ${file.name}" }

        val auth = Credentials.basic(username.trim(), password.trim(), Charsets.UTF_8)
        val normalizedBase = ensureTrailingSlash(baseUrl)
        val targetFolderUrl = ensureRemoteDirectories(normalizedBase, auth, remoteDir)
        val targetFileUrl = targetFolderUrl + Uri.encode(file.name)

        val mediaType = when (file.extension.lowercase()) {
            "epub" -> "application/epub+zip"
            "txt" -> "text/plain; charset=utf-8"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }.toMediaType()

        val req = Request.Builder()
            .url(targetFileUrl)
            .header("Authorization", auth)
            .put(file.asRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            if (resp.code == 401) {
                throw IllegalStateException("坚果云认证失败 (401)，请检查应用密码")
            }
            if (resp.code !in listOf(200, 201, 204)) {
                throw IllegalStateException("上传坚果云失败：HTTP ${resp.code} ${resp.message}")
            }
        }

        val cleanDir = remoteDir.trim().trim('/')
        if (cleanDir.isEmpty()) "/${file.name}" else "/$cleanDir/${file.name}"
    }

    private fun ensureRemoteDirectories(
        normalizedBase: String,
        auth: String,
        remoteDir: String,
    ): String {
        val segments = remoteDir.trim().split('/').map { it.trim() }.filter { it.isNotEmpty() }
        var currentUrl = normalizedBase
        for (segment in segments) {
            currentUrl += Uri.encode(segment) + "/"
            val req = Request.Builder()
                .url(currentUrl)
                .header("Authorization", auth)
                .method("MKCOL", ByteArray(0).toRequestBody(null))
                .build()

            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200, 201, 204, 301, 405 -> Unit // Created or already exists.
                    401 -> throw IllegalStateException("坚果云认证失败 (401)")
                    403 -> throw IllegalStateException("坚果云无权创建目录: $segment (403)")
                    else -> throw IllegalStateException("创建坚果云目录 $segment 失败：HTTP ${resp.code}")
                }
            }
        }
        return currentUrl
    }

    private fun validateCredentials(baseUrl: String, username: String, password: String) {
        require(baseUrl.isNotBlank()) { "请填写坚果云 WebDAV 地址" }
        require(username.isNotBlank()) { "请填写坚果云账号" }
        require(password.isNotBlank()) { "请填写坚果云第三方应用密码" }
    }

    private fun ensureTrailingSlash(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }
}
