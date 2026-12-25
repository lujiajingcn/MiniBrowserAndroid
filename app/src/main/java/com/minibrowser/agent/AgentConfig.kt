package com.minibrowser.agent

import android.content.Context
import android.content.SharedPreferences

/**
 * 智能体配置（对应 Electron 版 agent-config.json）：
 * OpenAI 兼容接口地址 / 模型 / API Key（加密存储）/ 系统提示词 / 工具循环轮数。
 */
class AgentConfig private constructor(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("mb_agent", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString("baseUrl", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(value) = prefs.edit().putString("baseUrl", value.trim().ifEmpty { DEFAULT_BASE_URL }).apply()

    var model: String
        get() = prefs.getString("model", "") ?: ""
        set(value) = prefs.edit().putString("model", value.trim()).apply()

    var apiKey: String
        get() = SecretStore.decrypt(prefs.getString("apiKey", "") ?: "")
        set(value) = prefs.edit().putString("apiKey", SecretStore.encrypt(value.trim())).apply()

    var systemPrompt: String
        get() = prefs.getString("systemPrompt", "") ?: ""
        set(value) = prefs.edit().putString("systemPrompt", value).apply()

    var maxRounds: Int
        get() = prefs.getInt("maxRounds", 6)
        set(value) = prefs.edit().putInt("maxRounds", value.coerceIn(1, 12)).apply()

    fun isConfigured(): Boolean = baseUrl.isNotBlank() && model.isNotBlank()

    fun effectiveSystemPrompt(): String {
        val custom = systemPrompt.trim()
        return if (custom.isNotEmpty()) custom else DEFAULT_SYSTEM_PROMPT
    }

    fun endpoint(): String {
        val base = baseUrl.trim().trimEnd('/')
        if (base.endsWith("/chat/completions")) return base
        return "$base/chat/completions"
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_SYSTEM_PROMPT =
            "你是 MiniBrowser 内置智能体。回答简洁、准确，优先使用工具获取当前网页或本地文档的真实内容；" +
                "涉及文件操作时只在工作区内读写；不确定时如实说明。"

        @Volatile private var instance: AgentConfig? = null

        fun getInstance(context: Context): AgentConfig =
            instance ?: synchronized(this) {
                instance ?: AgentConfig(context.applicationContext).also { instance = it }
            }
    }
}
