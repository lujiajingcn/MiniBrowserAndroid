package com.minibrowser

import android.app.Application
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
