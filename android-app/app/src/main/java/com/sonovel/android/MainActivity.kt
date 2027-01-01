package com.sonovel.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayout
import com.sonovel.android.data.SettingsStore
import com.sonovel.android.databinding.ActivityMainBinding
import com.sonovel.android.engine.ImportResult
import com.sonovel.android.engine.SourceManageItem
import com.sonovel.android.model.BookSearchItem
import com.sonovel.android.model.LocalBook
import com.sonovel.android.network.AppReleaseInfo
import com.sonovel.android.network.AppUpdater
import com.sonovel.android.network.BookApiClient
import com.sonovel.android.network.WebDavUploader
import com.sonovel.android.ui.BookSourceAdapter
import com.sonovel.android.ui.LocalBookAdapter
import com.sonovel.android.ui.SearchResultAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsStore: SettingsStore
    private lateinit var apiClient: BookApiClient
    private lateinit var appUpdater: AppUpdater
    private val webDavUploader = WebDavUploader()
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var pendingInstallApk: File? = null

    private lateinit var searchAdapter: SearchResultAdapter
    private lateinit var sourceAdapter: BookSourceAdapter
    private lateinit var localAdapter: LocalBookAdapter
    private var allSearchResults: List<BookSearchItem> = emptyList()
    private var lastSearchErrorNote: String = ""
    private var activeSearchJob: Job? = null

    private val scopeValues = listOf("fast", "all", "sonovel", "lncrawl_zh", "lncrawl_all")
    private val scopeLabels = listOf(
        "全部：SoNovel + lncrawl(中文源)",
        "全部：SoNovel + lncrawl(300+源)",
        "仅 SoNovel",
        "仅 lncrawl (中文源)",
        "仅 lncrawl (300+源)",
    )
    private val formatValues = listOf("epub", "txt", "pdf", "html")
    private val formatLabels = listOf("EPUB", "TXT", "PDF(SoNovel)", "HTML(SoNovel)")
    private val filterModeLabels = listOf("书名+作者", "仅书名", "仅作者")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsStore = SettingsStore(this)
        apiClient = BookApiClient(this)
        appUpdater = AppUpdater(this)

        requestLegacyStoragePermissionIfNeeded()
        setupTabs()
        setupSpinners()
        setupRecyclerViews()
        loadSettingsIntoViews()
        bindActions()
        refreshSourcesList()
        refreshLocalBooks()
        checkServerStatus()
        checkAppUpdate(manual = false)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_SOURCE_FILE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            importSourceFromFileUri(uri)
        }
    }

    override fun onResume() {
        super.onResume()
        checkServerStatus()
        val pendingApk = pendingInstallApk
        if (pendingApk != null && pendingApk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = null
                launchApkInstaller(pendingApk)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun requestLegacyStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1001,
                )
            }
        }
    }

    private fun setupTabs() {
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                binding.panelSearch.visibility = if (tab.position == 0) View.VISIBLE else View.GONE
                binding.panelSources.visibility = if (tab.position == 1) View.VISIBLE else View.GONE
                binding.panelSettings.visibility = if (tab.position == 2) View.VISIBLE else View.GONE
                when (tab.position) {
                    1 -> refreshSourcesList()
                    2 -> refreshLocalBooks()
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    private fun setupSpinners() {
        binding.spScope.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            scopeLabels,
        )
        binding.spFormat.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            formatLabels,
        )
        binding.spFilterMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            filterModeLabels,
        )
    }

    private fun setupRecyclerViews() {
        searchAdapter = SearchResultAdapter { item -> startDownloadAndSync(item) }
        binding.rvResults.layoutManager = LinearLayoutManager(this)
        binding.rvResults.adapter = searchAdapter

        sourceAdapter = BookSourceAdapter(
            onToggleSource = { item, enabled ->
                apiClient.sourceManager.setSourceEnabled(item.key, enabled)
                refreshSourcesList()
                checkServerStatus()
            },
            onDeleteCustom = { item -> confirmDeleteCustomSource(item) },
        )
        binding.rvSources.layoutManager = LinearLayoutManager(this)
        binding.rvSources.adapter = sourceAdapter

        localAdapter = LocalBookAdapter(
            onUploadDav = { book -> uploadLocalBookToJianguoyun(book) },
            onOpenFile = { book -> openLocalBook(book) },
            onDeleteFile = { book -> confirmDeleteLocalBook(book) },
        )
        binding.rvLocalBooks.layoutManager = LinearLayoutManager(this)
        binding.rvLocalBooks.adapter = localAdapter
    }

    private fun loadSettingsIntoViews() {
        val s = settingsStore.load()
        binding.swBuiltInEngine.isChecked = s.useBuiltInEngine
        binding.etServerUrl.setText(s.serverUrl)
        binding.etDavUrl.setText(s.davUrl)
        binding.etDavUser.setText(s.davUser)
        binding.etDavPass.setText(s.davPassword)
        binding.etDavPath.setText(s.davRemoteDir)
        binding.swAutoUpload.isChecked = s.autoUploadDav
        binding.etGhProxy.setText(s.ghProxyPrefix)
        binding.tvAppVersion.text = "当前版本：v${appUpdater.currentVersionName()}"
        updateEngineModeUi(s.useBuiltInEngine)
    }

    private fun updateEngineModeUi(useBuiltIn: Boolean) {
        binding.externalServerBox.visibility = if (useBuiltIn) View.GONE else View.VISIBLE
        binding.spScope.visibility = if (useBuiltIn) View.GONE else View.VISIBLE
        if (useBuiltIn) {
            binding.termuxBanner.visibility = View.GONE
        }
    }

    private fun bindActions() {
        binding.btnSearch.setOnClickListener {
            if (activeSearchJob?.isActive == true) {
                stopActiveSearch("已停止继续检索")
                setProgress(false)
            } else {
                performSearch()
            }
        }
        binding.etKeyword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
        }

        binding.swBuiltInEngine.setOnCheckedChangeListener { _, isChecked ->
            settingsStore.saveEngineMode(isChecked, binding.etServerUrl.text.toString())
            updateEngineModeUi(isChecked)
            checkServerStatus(showToast = false)
        }

        binding.btnSaveServer.setOnClickListener {
            settingsStore.saveEngineMode(
                binding.swBuiltInEngine.isChecked,
                binding.etServerUrl.text.toString(),
            )
            checkServerStatus(showToast = true)
        }

        binding.btnPresetTermux.setOnClickListener {
            binding.etServerUrl.setText("http://127.0.0.1:8765")
            settingsStore.saveEngineMode(false, "http://127.0.0.1:8765")
            checkServerStatus(showToast = true)
        }

        binding.btnPresetLan.setOnClickListener {
            binding.etServerUrl.setText("http://192.168.1.")
            binding.etServerUrl.requestFocus()
            binding.etServerUrl.setSelection(binding.etServerUrl.text.length)
        }

        binding.btnPresetEmulator.setOnClickListener {
            binding.etServerUrl.setText("http://10.0.2.2:8765")
            settingsStore.saveEngineMode(false, "http://10.0.2.2:8765")
            checkServerStatus(showToast = true)
        }

        binding.btnOpenTermux.setOnClickListener {
            openTermuxApp()
        }

        binding.btnRetryStatus.setOnClickListener {
            checkServerStatus(showToast = true)
        }

        binding.btnSaveDav.setOnClickListener {
            persistWebDavInputs()
            toast("坚果云配置已保存")
        }

        binding.btnTestDav.setOnClickListener {
            persistWebDavInputs()
            val s = settingsStore.load()
            uiScope.launch {
                binding.btnTestDav.isEnabled = false
                try {
                    val msg = webDavUploader.testConnection(
                        s.davUrl,
                        s.davUser,
                        s.davPassword,
                        s.davRemoteDir,
                    )
                    toast(msg)
                } catch (e: Exception) {
                    toast(e.message ?: "连接失败")
                } finally {
                    binding.btnTestDav.isEnabled = true
                }
            }
        }

        binding.btnCheckUpdate.setOnClickListener {
            settingsStore.saveGhProxy(binding.etGhProxy.text.toString())
            checkAppUpdate(manual = true)
        }

        binding.etResultFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                applyResultFilter()
            }
        })

        binding.spFilterMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (allSearchResults.isNotEmpty()) applyResultFilter()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnImportFile.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_SOURCE_FILE)
        }

        binding.btnImportPaste.setOnClickListener { showPasteImportDialog() }
        binding.btnImportUrl.setOnClickListener { showUrlImportDialog() }

        binding.btnEnableAllSources.setOnClickListener {
            apiClient.sourceManager.enableAllSources()
            refreshSourcesList()
            checkServerStatus()
            toast("已启用全部书源")
        }

        binding.btnClearCustomSources.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空自定义书源")
                .setMessage("确定删除所有自己导入的书源吗？（内置书源不会受影响）")
                .setPositiveButton("清空") { _, _ ->
                    val removed = apiClient.sourceManager.clearCustomSources()
                    refreshSourcesList()
                    checkServerStatus()
                    toast("已清空 $removed 条自定义书源")
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun persistWebDavInputs() {
        settingsStore.saveWebDav(
            davUrl = binding.etDavUrl.text.toString(),
            user = binding.etDavUser.text.toString(),
            password = binding.etDavPass.text.toString(),
            remoteDir = binding.etDavPath.text.toString(),
            autoUpload = binding.swAutoUpload.isChecked,
        )
    }

    private fun openTermuxApp() {
        val intent = packageManager.getLaunchIntentForPackage("com.termux")
        if (intent != null) {
            startActivity(intent)
        } else {
            toast("未检测到 Termux，请先安装 Termux 与 Termux:Widget 并运行安装脚本")
        }
    }

    private fun checkServerStatus(showToast: Boolean = false) {
        val settings = settingsStore.load()
        if (settings.useBuiltInEngine) {
            val count = apiClient.builtInSourceCount()
            val summary = "内置引擎已就绪 · $count 个书源（免后台/免Termux）"
            binding.tvHeaderStatus.text = summary
            binding.termuxBanner.visibility = View.GONE
            if (showToast) toast(summary)
            return
        }

        val baseUrl = settings.serverUrl
        uiScope.launch {
            try {
                val st = apiClient.getStatus(baseUrl)
                val lnText = if (st.lncrawlReady) "lncrawl(${st.lncrawlSources}源)" else "lncrawl初始化中"
                val statusSummary = if (!st.sonovelEnabled) {
                    "本机模式已就绪 · $lnText"
                } else {
                    val snText = if (st.sonovelOk) "SoNovel v${st.sonovelVersion}" else "SoNovel离线"
                    "已连接 · $snText · $lnText"
                }
                binding.tvHeaderStatus.text = statusSummary
                binding.termuxBanner.visibility = View.GONE
                if (showToast) toast(statusSummary)
            } catch (e: Exception) {
                binding.tvHeaderStatus.text = "未连接服务 ($baseUrl)"
                binding.termuxBanner.visibility = View.VISIBLE
                if (showToast) toast("连接失败：${e.message}")
            }
        }
    }

    private fun stopActiveSearch(note: String? = null) {
        val job = activeSearchJob
        activeSearchJob = null
        job?.cancel()
        binding.btnSearch.text = "搜书"
        if (!note.isNullOrBlank()) {
            lastSearchErrorNote = if (lastSearchErrorNote.isBlank()) {
                "（$note）"
            } else {
                "$lastSearchErrorNote · $note"
            }
            applyResultFilter()
        }
    }

    private fun performSearch() {
        val kw = binding.etKeyword.text.toString().trim()
        if (kw.isEmpty()) {
            toast("请输入书名或作者")
            return
        }
        stopActiveSearch()

        val scope = scopeValues.getOrElse(binding.spScope.selectedItemPosition) { "fast" }
        val settings = settingsStore.load()

        allSearchResults = emptyList()
        lastSearchErrorNote = ""
        binding.etResultFilter.setText("")
        binding.resultFilterBar.visibility = View.GONE
        searchAdapter.submitList(emptyList())
        binding.tvResultSummary.text = "正在并发搜书「$kw」..."

        var searchJobRef: Job? = null
        searchJobRef = uiScope.launch {
            binding.btnSearch.text = "停止"
            setProgress(true, "正在并发搜书「$kw」...", 0, 0)
            try {
                val resp = apiClient.search(settings, kw, scope) { partialItems, done, total, partialErrors ->
                    withContext(Dispatchers.Main) {
                        if (!isActive || activeSearchJob !== searchJobRef) return@withContext
                        allSearchResults = partialItems
                        lastSearchErrorNote = if (partialErrors.isNotEmpty()) {
                            "（部分源异常: ${partialErrors.joinToString("; ")}）"
                        } else {
                            ""
                        }
                        if (allSearchResults.isNotEmpty() && binding.resultFilterBar.visibility != View.VISIBLE) {
                            binding.resultFilterBar.visibility = View.VISIBLE
                        }
                        applyResultFilter()
                        setProgress(
                            true,
                            "正在搜书（已完成 $done/$total 源 · 已出 ${partialItems.size} 条）",
                            done,
                            total,
                        )
                    }
                }
                if (activeSearchJob === searchJobRef) {
                    allSearchResults = resp.items
                    lastSearchErrorNote = if (resp.errors.isNotEmpty()) {
                        "（部分源异常: ${resp.errors.joinToString("; ")}）"
                    } else {
                        ""
                    }
                    binding.resultFilterBar.visibility = if (allSearchResults.isNotEmpty()) View.VISIBLE else View.GONE
                    applyResultFilter()
                }
            } catch (_: CancellationException) {
                // Stopped intentionally by user starting download, clicking stop, or starting a new search.
            } catch (e: Exception) {
                if (activeSearchJob === searchJobRef) {
                    toast("搜索失败：${e.message}")
                }
            } finally {
                if (activeSearchJob === searchJobRef) {
                    activeSearchJob = null
                    binding.btnSearch.text = "搜书"
                    setProgress(false)
                }
            }
        }
        activeSearchJob = searchJobRef
    }

    private fun applyResultFilter() {
        val query = binding.etResultFilter.text.toString().trim().lowercase()
        val mode = binding.spFilterMode.selectedItemPosition // 0=书名+作者, 1=仅书名, 2=仅作者
        val tokens = query.split(Regex("\\s+")).filter { it.isNotBlank() }

        val filtered = if (tokens.isEmpty()) {
            allSearchResults
        } else {
            allSearchResults.filter { item ->
                val title = item.bookName.lowercase()
                val author = item.author.lowercase()
                when (mode) {
                    1 -> tokens.all { title.contains(it) }
                    2 -> tokens.all { author.contains(it) }
                    else -> {
                        val combined = "$title $author"
                        tokens.all { combined.contains(it) }
                    }
                }
            }
        }

        searchAdapter.submitList(filtered)
        binding.tvResultSummary.text = if (tokens.isEmpty()) {
            "共找到 ${allSearchResults.size} 条结果 $lastSearchErrorNote"
        } else {
            "筛选后显示 ${filtered.size} / ${allSearchResults.size} 条 $lastSearchErrorNote"
        }
    }

    private fun startDownloadAndSync(item: BookSearchItem) {
        if (activeSearchJob?.isActive == true) {
            stopActiveSearch("已点开下载，停止继续检索")
        }
        val settings = settingsStore.load()
        val fmt = formatValues.getOrElse(binding.spFormat.selectedItemPosition) { "epub" }

        uiScope.launch {
            searchAdapter.setBusy(true)
            setProgress(true, "准备下载《${item.bookName}》...", 0, 100)
            try {
                val localFile = apiClient.downloadBookToPhone(
                    baseUrl = settings.serverUrl,
                    item = item,
                    format = fmt,
                ) { msg, current, total ->
                    withContext(Dispatchers.Main) {
                        setProgress(true, msg, current, total)
                    }
                }
                refreshLocalBooks()

                if (settings.autoUploadDav &&
                    settings.davUser.isNotBlank() &&
                    settings.davPassword.isNotBlank()
                ) {
                    setProgress(true, "正在上传到坚果云 (${settings.davRemoteDir})...", 95, 100)
                    val remotePath = webDavUploader.uploadFile(
                        baseUrl = settings.davUrl,
                        username = settings.davUser,
                        password = settings.davPassword,
                        remoteDir = settings.davRemoteDir,
                        file = localFile,
                    )
                    toast("已保存到本地并上传坚果云：$remotePath")
                } else {
                    toast("已保存到手机 Downloads/SoNovel/${localFile.name}")
                }
            } catch (e: Exception) {
                toast("操作失败：${e.message}")
            } finally {
                searchAdapter.setBusy(false)
                setProgress(false)
            }
        }
    }

    private fun uploadLocalBookToJianguoyun(book: LocalBook) {
        persistWebDavInputs()
        val s = settingsStore.load()
        uiScope.launch {
            toast("开始上传《${book.name}》到坚果云...")
            try {
                val remotePath = webDavUploader.uploadFile(
                    baseUrl = s.davUrl,
                    username = s.davUser,
                    password = s.davPassword,
                    remoteDir = s.davRemoteDir,
                    file = book.file,
                )
                toast("上传成功：$remotePath")
            } catch (e: Exception) {
                toast("上传失败：${e.message}")
            }
        }
    }

    private fun openLocalBook(book: LocalBook) {
        val uri = FileProvider.getUriForFile(
            this,
            "$packageName.fileprovider",
            book.file,
        )
        val mime = when (book.file.extension.lowercase()) {
            "epub" -> "application/epub+zip"
            "txt" -> "text/plain"
            "pdf" -> "application/pdf"
            else -> "*/*"
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(intent, "选择阅读器打开"))
        }.onFailure {
            toast("未找到可打开该格式的阅读器应用")
        }
    }

    private fun confirmDeleteLocalBook(book: LocalBook) {
        AlertDialog.Builder(this)
            .setTitle("删除本地书籍")
            .setMessage("确定从手机应用目录删除《${book.name}》吗？")
            .setPositiveButton("删除") { _, _ ->
                book.file.delete()
                refreshLocalBooks()
                toast("已删除")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshLocalBooks() {
        localAdapter.submitList(apiClient.listLocalBooks())
    }

    private fun setProgress(active: Boolean, label: String = "", current: Int = 0, total: Int = 0) {
        binding.progressLayout.visibility = if (active) View.VISIBLE else View.GONE
        if (!active) return
        binding.tvProgress.text = if (total > 0) "$label ($current/$total)" else label
        if (total > 0) {
            binding.progressBar.isIndeterminate = false
            binding.progressBar.max = total
            binding.progressBar.progress = current
        } else {
            binding.progressBar.isIndeterminate = true
        }
    }

    private fun checkAppUpdate(manual: Boolean) {
        val ghProxy = settingsStore.load().ghProxyPrefix
        uiScope.launch {
            if (manual) {
                binding.btnCheckUpdate.isEnabled = false
                binding.btnCheckUpdate.text = "检查中..."
            }
            try {
                val release = appUpdater.checkForUpdate(ghProxy)
                if (release != null) {
                    showUpdateDialog(release)
                } else if (manual) {
                    toast("当前已是最新版本 (v${appUpdater.currentVersionName()})")
                }
            } catch (e: Exception) {
                if (manual) toast("检查更新失败：${e.message}")
            } finally {
                if (manual) {
                    binding.btnCheckUpdate.isEnabled = true
                    binding.btnCheckUpdate.text = "检查更新"
                }
            }
        }
    }

    private fun showUpdateDialog(release: AppReleaseInfo) {
        val current = appUpdater.currentVersionName()
        AlertDialog.Builder(this)
            .setTitle("发现新版本 ${release.tagName}")
            .setMessage("当前版本：v$current\n最新版本：${release.tagName}\n\n更新说明：\n${release.releaseNotes}")
            .setPositiveButton("立即下载安装") { _, _ ->
                startDownloadAndInstallUpdate(release)
            }
            .setNegativeButton("稍后再说", null)
            .show()
    }

    private fun startDownloadAndInstallUpdate(release: AppReleaseInfo) {
        uiScope.launch {
            binding.btnCheckUpdate.isEnabled = false
            binding.btnCheckUpdate.text = "下载中..."
            setProgress(true, "正在下载更新 ${release.tagName}...", 0, 100)
            try {
                val apkFile = appUpdater.downloadApk(release) { downloaded, total ->
                    withContext(Dispatchers.Main) {
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                            val mbTotal = String.format("%.1f", total / (1024.0 * 1024.0))
                            binding.btnCheckUpdate.text = "下载 $pct%"
                            setProgress(true, "下载更新 ${release.tagName} (${mbDone}/${mbTotal} MB)", pct, 100)
                        } else {
                            val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                            binding.btnCheckUpdate.text = "${mbDone}MB"
                            setProgress(true, "下载更新 ${release.tagName} (已下载 $mbDone MB)", 0, 0)
                        }
                    }
                }
                setProgress(false)
                installApkWithPermissionCheck(apkFile)
            } catch (e: Exception) {
                setProgress(false)
                toast("下载更新失败：${e.message}")
            } finally {
                binding.btnCheckUpdate.isEnabled = true
                binding.btnCheckUpdate.text = "检查更新"
            }
        }
    }

    private fun installApkWithPermissionCheck(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            AlertDialog.Builder(this)
                .setTitle("需要安装权限")
                .setMessage("更新安装包已下载完成。请允许本应用「安装未知来源应用」，授权后返回即可自动开始安装。")
                .setPositiveButton("去授权") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    )
                    startActivity(intent)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            startActivity(intent)
        }.onFailure {
            toast("无法调起系统安装器：${it.message}")
        }
    }

    private fun refreshSourcesList() {
        val items = apiClient.sourceManager.getManageItems()
        sourceAdapter.submitList(items)
        val enabledCount = items.count { it.enabled && it.searchable }
        val customCount = items.count { it.isCustom }
        val builtInCount = items.size - customCount
        binding.tvSourceSummary.text =
            "共 ${items.size} 条书源 · 已启用 $enabledCount 条（内置 $builtInCount / 自定义 $customCount）"
    }

    private fun importSourceFromFileUri(uri: Uri) {
        uiScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("无法读取所选文件")
                }
                val result = withContext(Dispatchers.IO) {
                    apiClient.sourceManager.importFromText(text)
                }
                onSourcesImported(result)
            } catch (e: Exception) {
                toast("导入失败：${e.message}")
            }
        }
    }

    private fun showPasteImportDialog() {
        val input = EditText(this).apply {
            hint = "在此粘贴 SoNovel 或阅读（Legado BookSource）书源 JSON 文本"
            minLines = 6
            maxLines = 12
            textSize = 13f
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴导入书源")
            .setView(input)
            .setPositiveButton("导入") { _, _ ->
                val raw = input.text.toString()
                if (raw.isBlank()) {
                    toast("内容为空")
                    return@setPositiveButton
                }
                uiScope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            apiClient.sourceManager.importFromText(raw)
                        }
                        onSourcesImported(result)
                    } catch (e: Exception) {
                        toast("导入失败：${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showUrlImportDialog() {
        val input = EditText(this).apply {
            hint = "输入书源 JSON 订阅链接（https://...）"
            isSingleLine = true
            textSize = 14f
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("从链接导入书源")
            .setView(input)
            .setPositiveButton("下载并导入") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isBlank()) {
                    toast("请输入链接")
                    return@setPositiveButton
                }
                uiScope.launch {
                    binding.btnImportUrl.isEnabled = false
                    binding.btnImportUrl.text = "导入中..."
                    try {
                        val result = apiClient.sourceManager.importFromUrl(url)
                        onSourcesImported(result)
                    } catch (e: Exception) {
                        toast("链接导入失败：${e.message}")
                    } finally {
                        binding.btnImportUrl.isEnabled = true
                        binding.btnImportUrl.text = "链接导入"
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun onSourcesImported(result: ImportResult) {
        refreshSourcesList()
        checkServerStatus()
        val skippedNote = if (result.skipped > 0) "，跳过无效 ${result.skipped} 条" else ""
        toast("导入成功：新增 ${result.added} 条，更新 ${result.updated} 条$skippedNote")
    }

    private fun confirmDeleteCustomSource(item: SourceManageItem) {
        AlertDialog.Builder(this)
            .setTitle("删除自定义书源")
            .setMessage("确定删除书源「${item.name}」吗？")
            .setPositiveButton("删除") { _, _ ->
                apiClient.sourceManager.deleteCustomSource(item.key)
                refreshSourcesList()
                checkServerStatus()
                toast("已删除「${item.name}」")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REQ_PICK_SOURCE_FILE = 2001
    }
}
