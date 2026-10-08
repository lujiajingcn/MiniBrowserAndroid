package com.minibrowser.model

/**
 * 一条历史记录：url、标题、访问时间戳。
 */
data class HistoryEntry(
    val url: String,
    val title: String,
    val time: Long = System.currentTimeMillis()
)
