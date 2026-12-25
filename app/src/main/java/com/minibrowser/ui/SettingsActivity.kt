package com.minibrowser.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.minibrowser.R
import com.minibrowser.manager.BookmarkManager
import com.minibrowser.manager.HistoryManager
import com.minibrowser.manager.ReadingProgressManager
import com.minibrowser.manager.SettingsManager
import com.minibrowser.manager.WebdavSyncManager

/**
 * 设置（对应 Electron 版 settings-panel）。
 * 主题、主页、搜索引擎、会话恢复、新标签打开、下载目录、清除数据、收藏夹导入/导出。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: SettingsManager
    private lateinit var bm: BookmarkManager
    private lateinit var history: HistoryManager
    private lateinit var homeEdit: EditText
    private lateinit var dlLabel: TextView
    private lateinit var syncMgr: WebdavSyncManager
    private lateinit var syncUrlEdit: EditText
    private lateinit var syncUserEdit: EditText
    private lateinit var syncPassEdit: EditText
    private lateinit var syncEnabledSwitch: SwitchCompat
    private lateinit var syncStatusLabel: TextView
    private lateinit var syncNowBtn: Button

    private lateinit var dirLauncher: ActivityResultLauncher<Intent>
    private lateinit var importLauncher: ActivityResultLauncher<Intent>
    private lateinit var exportLauncher: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = SettingsManager.getInstance(this)
        bm = BookmarkManager.getInstance(this)
        history = HistoryManager.getInstance(this)

        homeEdit = findViewById(R.id.setHome)
        dlLabel = findViewById(R.id.setDlLabel)
        val proxyEdit = findViewById<EditText>(R.id.setProxy)
        proxyEdit.setText(settings.proxy)
        proxyEdit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                settings.proxy = proxyEdit.text.toString()
                com.minibrowser.manager.ProxyConfig.refresh(this)
            }
        }

        registerLaunchers()
        setupThemeSpinner()
        setupEngineSpinner()
        setupHome()
        setupSwitches()
        setupDownloadsDir()
        setupDataActions()
        setupSync()
    }

    private fun registerLaunchers() {
        dirLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val uri = r.data?.data ?: return@registerForActivityResult
            // 持久化 tree URI（下次启动自动套用；实际下载仍走 DownloadManager 目录）
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            settings.downloadDir = uri.toString()
            dlLabel.text = displayDownloadDir(uri.toString())
        }
        importLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val uri = r.data?.data ?: return@registerForActivityResult
            // 读文件 + 解析 HTML + 合并树 + 落盘都是 I/O/CPU 活，书签文件可以大到
            // MB 级——放主线程会明显卡顿。挪到后台；synchronized(bm) 与导出/其它
            // 读操作串行化，避免并发读写同一棵书签树。
            Thread {
                val added = synchronized(bm) {
                    runCatching {
                        contentResolver.openInputStream(uri)?.bufferedReader()?.use { text ->
                            bm.importFromNetscape(text.readText())
                        } ?: error("无法读取所选文件")
                    }.getOrNull()
                }
                runOnUiThread { toast(if (added != null) "已导入 $added 项收藏" else "导入失败") }
            }.start()
        }
        exportLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val uri = r.data?.data ?: return@registerForActivityResult
            Thread {
                val ok = runCatching {
                    // 生成放在锁内（与导入互斥），写文件是纯 I/O 不必占着锁
                    val html = synchronized(bm) { bm.exportToNetscape() }
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { w -> w.write(html) }
                        ?: error("无法写入所选文件")
                }.isSuccess
                runOnUiThread { toast(if (ok) "已导出收藏夹" else "导出失败") }
            }.start()
        }
    }

    private fun setupThemeSpinner() {
        val spinner = findViewById<Spinner>(R.id.setTheme)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            listOf(getString(R.string.theme_system), getString(R.string.theme_light), getString(R.string.theme_dark))
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.setSelection(when (settings.theme) { "light" -> 1; "dark" -> 2; else -> 0 })
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View, pos: Int, id: Long) {
                val value = when (pos) { 1 -> "light"; 2 -> "dark"; else -> "system" }
                // 关键：Spinner 在布局阶段会回调一次 onItemSelected。
                // 若不判断值是否真的变化就调用 applyTheme() -> recreate()，会形成
                // recreate -> setSelection -> onItemSelected -> recreate 的死循环。
                if (value == settings.theme) return
                settings.theme = value
                applyTheme()
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    private fun setupEngineSpinner() {
        val spinner = findViewById<Spinner>(R.id.setEngine)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            listOf(getString(R.string.engine_bing), getString(R.string.engine_google), getString(R.string.engine_baidu))
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.setSelection(when (settings.searchEngine) { "google" -> 1; "baidu" -> 2; else -> 0 })
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View, pos: Int, id: Long) {
                settings.searchEngine = when (pos) { 1 -> "google"; 2 -> "baidu"; else -> "bing" }
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    private fun setupHome() {
        homeEdit.setText(settings.homeUrl)
        homeEdit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) settings.homeUrl = homeEdit.text.toString()
        }
    }

    private fun setupSwitches() {
        val restore = findViewById<SwitchCompat>(R.id.setRestore)
        restore.isChecked = settings.restoreSession
        restore.setOnCheckedChangeListener { _, c -> settings.restoreSession = c }

        val newTab = findViewById<SwitchCompat>(R.id.setNewTab)
        newTab.isChecked = settings.openLinksInNewTab
        newTab.setOnCheckedChangeListener { _, c -> settings.openLinksInNewTab = c }

        val askSave = findViewById<SwitchCompat>(R.id.setAskSave)
        askSave.isChecked = settings.askWhereToSave
        askSave.setOnCheckedChangeListener { _, c -> settings.askWhereToSave = c }
        askSave.isEnabled = true
    }

    private fun setupDownloadsDir() {
        dlLabel.text = displayDownloadDir(settings.downloadDir)
        findViewById<Button>(R.id.setDlChoose).setOnClickListener {
            dirLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        }
    }

    private fun displayDownloadDir(raw: String): String {
        if (raw.isEmpty()) return "默认（应用下载目录）"
        val uri = android.net.Uri.parse(raw)
        val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val last = id?.substringAfterLast(':')?.ifEmpty { id } ?: uri.lastPathSegment ?: raw
        return last
    }

    private fun clearSiteData() {
        runCatching { CookieManager.getInstance().removeAllCookies(null) }
        runCatching { CookieManager.getInstance().flush() }
        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching {
            WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
            WebViewDatabase.getInstance(this).clearFormData()
        }
        // 清掉 WebView HTTP 缓存（创建临时 WebView 执行；用完立即 destroy）
        runCatching {
            WebView(this).apply {
                clearCache(true)
                destroy()
            }
        }
        toast("站点数据已清除")
    }

    private fun setupDataActions() {
        findViewById<Button>(R.id.setClearHistory).setOnClickListener { history.clear(); toast("历史已清除") }
        findViewById<Button>(R.id.setClearBookmarks).setOnClickListener { bm.clearBookmarks(); toast("收藏已清除") }
        findViewById<Button>(R.id.setClearAll).setOnClickListener {
            history.clear(); bm.clearBookmarks(); settings.clearTabs()
            ReadingProgressManager.getInstance(this).clear()
            toast("已清除全部")
        }
        findViewById<Button>(R.id.setClearSiteData).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage("清除所有站点的 Cookie、本地存储、表单与缓存？")
                .setPositiveButton(android.R.string.ok) { _, _ -> clearSiteData() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        findViewById<Button>(R.id.setImport).setOnClickListener {
            importLauncher.launch(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/html"
                }
            )
        }
        findViewById<Button>(R.id.setExport).setOnClickListener {
            exportLauncher.launch(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/html"
                    putExtra(Intent.EXTRA_TITLE, "mini-browser-bookmarks.html")
                }
            )
        }
    }

    private fun setupSync() {
        syncMgr = WebdavSyncManager.getInstance(application)
        syncUrlEdit = findViewById(R.id.setSyncUrl)
        syncUserEdit = findViewById(R.id.setSyncUser)
        syncPassEdit = findViewById(R.id.setSyncPass)
        syncEnabledSwitch = findViewById(R.id.setSyncEnabled)
        syncStatusLabel = findViewById(R.id.setSyncStatus)
        syncNowBtn = findViewById(R.id.setSyncNow)

        syncUrlEdit.setText(syncMgr.url)
        syncUserEdit.setText(syncMgr.username)
        syncPassEdit.hint = getString(if (syncMgr.hasPassword) R.string.sync_pass_saved else R.string.sync_pass_hint)
        syncEnabledSwitch.isChecked = syncMgr.enabled
        syncStatusLabel.text = syncMgr.statusText()

        syncEnabledSwitch.setOnCheckedChangeListener { _, want ->
            if (want == syncMgr.enabled) return@setOnCheckedChangeListener
            val err = applySyncInputs(want)
            if (err != null) {
                // 回滚开关（监听器会再次进入，但此时 want == syncMgr.enabled 会直接返回）
                syncEnabledSwitch.isChecked = !want
                toast("开启同步失败：$err")
            } else {
                toast(if (want) "已开启多设备书签同步" else "已关闭多设备书签同步")
                refreshSyncUi()
            }
        }

        findViewById<Button>(R.id.setSyncSave).setOnClickListener {
            val err = applySyncInputs(syncEnabledSwitch.isChecked)
            if (err != null) {
                toast("保存同步设置失败：$err")
            } else {
                toast("同步设置已保存")
                refreshSyncUi()
            }
        }

        syncNowBtn.setOnClickListener {
            val err = applySyncInputs(syncEnabledSwitch.isChecked)
            if (err != null) {
                toast("同步设置不完整：$err")
                return@setOnClickListener
            }
            refreshSyncUi()
            syncNowBtn.isEnabled = false
            syncStatusLabel.text = "正在同步…"
            syncMgr.syncNow { r ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    syncNowBtn.isEnabled = true
                    syncStatusLabel.text = syncMgr.statusText()
                    toast(if (r.ok) "同步完成：${r.message}" else "同步失败：${r.message}")
                }
            }
        }
    }

    /** 把界面输入保存到同步配置；成功返回 null，失败返回错误文案。 */
    private fun applySyncInputs(enable: Boolean): String? {
        val pw = syncPassEdit.text.toString()
        val err = syncMgr.setConfig(
            syncUrlEdit.text.toString(),
            syncUserEdit.text.toString(),
            if (pw.isEmpty()) null else pw,
            enable
        )
        if (err == null) {
            if (pw.isNotEmpty()) {
                syncPassEdit.setText("")
                syncPassEdit.hint = getString(R.string.sync_pass_saved)
            }
            val normalized = syncMgr.url
            if (syncUrlEdit.text.toString().trim() != normalized) syncUrlEdit.setText(normalized)
            if (syncUserEdit.text.toString() != syncMgr.username) syncUserEdit.setText(syncMgr.username)
        }
        return err
    }

    private fun refreshSyncUi() {
        syncEnabledSwitch.isChecked = syncMgr.enabled
        syncStatusLabel.text = syncMgr.statusText()
        syncPassEdit.hint = getString(if (syncMgr.hasPassword) R.string.sync_pass_saved else R.string.sync_pass_hint)
    }

    override fun onPause() {
        // 用户可能在有焦点的情况下直接返回，这里补一次保存
        settings.homeUrl = homeEdit.text.toString()
        val proxyEdit = findViewById<EditText>(R.id.setProxy)
        settings.proxy = proxyEdit.text.toString()
        com.minibrowser.manager.ProxyConfig.refresh(this)
        super.onPause()
    }

    private fun applyTheme() {
        val mode = when (settings.theme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
        recreate()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
