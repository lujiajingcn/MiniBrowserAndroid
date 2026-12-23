package com.minibrowser.agent

import android.content.Context

/** 智能体页面工具需要访问浏览器标签页时，由 MainActivity 注册的实现。 */
data class AgentTab(val index: Int, val title: String, val url: String, val active: Boolean)

interface AgentHost {
    fun listTabs(): List<AgentTab>
    /** 读取指定标签（index 为 null 时取当前标签）的正文文本；返回含 URL/标题的文本。 */
    fun readTab(index: Int?, maxChars: Int): String?
    fun activeTabUrl(): String?
    fun openTab(url: String): Boolean
    fun domSnapshot(index: Int?, selector: String?): String?
    /** 截取标签页位图并保存为 PNG，返回文件路径。 */
    fun screenshotTab(context: Context, index: Int?): String?
}

/** 全局宿主引用：MainActivity 存活期间由它实现页面工具。 */
object AgentHostHolder {
    @Volatile var host: AgentHost? = null
}
