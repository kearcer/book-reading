package com.sonovel.android.data

import android.content.Context
import com.sonovel.android.model.AppSettings

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("sonovel_prefs", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        return AppSettings(
            useBuiltInEngine = prefs.getBoolean(KEY_USE_BUILTIN, true),
            serverUrl = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL,
            davUrl = prefs.getString(KEY_DAV_URL, DEFAULT_DAV_URL) ?: DEFAULT_DAV_URL,
            davUser = prefs.getString(KEY_DAV_USER, "") ?: "",
            davPassword = prefs.getString(KEY_DAV_PASS, "") ?: "",
            davRemoteDir = prefs.getString(KEY_DAV_DIR, DEFAULT_DAV_DIR) ?: DEFAULT_DAV_DIR,
            autoUploadDav = prefs.getBoolean(KEY_AUTO_UPLOAD, true),
            ghProxyPrefix = prefs.getString(KEY_GH_PROXY, "") ?: "",
        )
    }

    fun saveGhProxy(prefix: String) {
        prefs.edit().putString(KEY_GH_PROXY, prefix.trim()).apply()
    }

    fun saveEngineMode(useBuiltIn: Boolean, serverUrl: String) {
        prefs.edit()
            .putBoolean(KEY_USE_BUILTIN, useBuiltIn)
            .putString(KEY_SERVER_URL, normalizeBaseUrl(serverUrl))
            .apply()
    }

    fun saveWebDav(
        davUrl: String,
        user: String,
        password: String,
        remoteDir: String,
        autoUpload: Boolean,
    ) {
        prefs.edit()
            .putString(KEY_DAV_URL, ensureTrailingSlash(davUrl.ifBlank { DEFAULT_DAV_URL }))
            .putString(KEY_DAV_USER, user.trim())
            .putString(KEY_DAV_PASS, password.trim())
            .putString(KEY_DAV_DIR, remoteDir.trim().trim('/'))
            .putBoolean(KEY_AUTO_UPLOAD, autoUpload)
            .apply()
    }

    companion object {
        private const val KEY_USE_BUILTIN = "use_builtin_engine"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DAV_URL = "dav_url"
        private const val KEY_DAV_USER = "dav_user"
        private const val KEY_DAV_PASS = "dav_pass"
        private const val KEY_DAV_DIR = "dav_dir"
        private const val KEY_AUTO_UPLOAD = "auto_upload"
        private const val KEY_GH_PROXY = "gh_proxy"

        const val DEFAULT_SERVER_URL = "http://127.0.0.1:8765"
        const val DEFAULT_DAV_URL = "https://dav.jianguoyun.com/dav/"
        const val DEFAULT_DAV_DIR = "Books/SoNovel"

        fun normalizeBaseUrl(raw: String): String {
            return raw.trim().trimEnd('/').ifBlank { DEFAULT_SERVER_URL }
        }

        fun ensureTrailingSlash(raw: String): String {
            val cleaned = raw.trim()
            return if (cleaned.endsWith("/")) cleaned else "$cleaned/"
        }
    }
}
