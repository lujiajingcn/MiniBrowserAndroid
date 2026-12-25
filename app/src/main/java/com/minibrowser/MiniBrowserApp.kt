package com.minibrowser

import android.app.Application
import android.content.pm.ApplicationInfo
import android.webkit.WebView
import com.minibrowser.manager.SettingsManager
import com.minibrowser.manager.WebdavSyncManager
import androidx.appcompat.app.AppCompatDelegate

/**
 * 应用入口：在 onCreate 中套用已保存的主题（浅色 / 深色 / 跟随系统）。
 * 与 Electron 版的「启动前套用主题避免闪烁」思路一致。
 */
class MiniBrowserApp : Application() {

    override fun onCreate() {
        super.onCreate()
        applyTheme()
        // 远程调试：debuggable 包开启 WebView 远程调试（chrome://inspect 可看页面 DOM/网络/控制台），
        // 对应桌面版的开发者工具。release 包保持关闭，避免暴露页面内容。
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
        }
        runCatching { com.minibrowser.manager.ProxyConfig.refresh(this) }
        // 初始化书签云同步实例（BookmarkManager.save() 通过它去抖触发同步），启动后延迟同步一次
        WebdavSyncManager.getInstance(this).scheduleSync(2500L)
    }

    private fun applyTheme() {
        val mode = when (SettingsManager.getInstance(this).theme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }
}
