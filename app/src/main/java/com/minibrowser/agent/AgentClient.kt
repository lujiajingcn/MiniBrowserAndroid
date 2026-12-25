package com.minibrowser.agent

import android.content.Context
import com.minibrowser.manager.ProxyConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader

/**
 * OpenAI 兼容 /chat/completions 流式客户端 + 工具调用循环
 * （对应桌面端 agent-core.js 的 SSE 请求与工具白名单循环）。
 */
object AgentClient {

    data class ToolCall(val id: String, val name: String, val arguments: String)
    data class ChatResult(val content: String, val toolCalls: List<ToolCall>, val finishReason: String)

    interface AgentListener {
        fun onDelta(text: String)
        fun onToolStart(name: String, args: String) {}
        fun onToolResult(name: String, result: String) {}
        fun onAssistantDone(content: String) {}
        fun onDone(message: String) {}
        fun onError(message: String) {}
    }

    /** 单次流式请求；阻塞直到读完。 */
    fun chat(
        config: AgentConfig,
        messages: JSONArray,
        tools: JSONArray,
        cancelled: () -> Boolean,
        onDelta: (String) -> Unit
    ): ChatResult {
        val body = JSONObject().apply {
            put("model", config.model)
            put("messages", messages)
            put("stream", true)
            put("temperature", 0.3)
            if (tools.length() > 0) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
        }.toString()
        val conn = ProxyConfig.open(config.endpoint()).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
            if (config.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            }
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errText = runCatching {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull() ?: ""
                throw IOException("HTTP $code ${errText.take(500)}")
            }
            val content = StringBuilder()
            val toolIds = HashMap<Int, String>()
            val toolNames = HashMap<Int, String>()
            val toolArgs = HashMap<Int, StringBuilder>()
            var finishReason = ""
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    if (cancelled()) break
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
                    if (!trimmed.startsWith("data:")) continue
                    val payload = trimmed.removePrefix("data:").trim()
                    if (payload == "[DONE]") break
                    val obj = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                    val choices = obj.optJSONArray("choices") ?: continue
                    val choice = choices.optJSONObject(0) ?: continue
                    val fr = choice.optString("finish_reason")
                    if (fr.isNotEmpty() && fr != "null") finishReason = fr
                    val delta = choice.optJSONObject("delta") ?: continue
                    val text = delta.optString("content")
                    if (text.isNotEmpty() && text != "null") {
                        content.append(text)
                        onDelta(text)
                    }
                    val calls = delta.optJSONArray("tool_calls")
                    if (calls != null) {
                        for (i in 0 until calls.length()) {
                            val c = calls.optJSONObject(i) ?: continue
                            val idx = c.optInt("index", i)
                            val id = c.optString("id")
                            if (id.isNotEmpty() && id != "null") toolIds[idx] = id
                            val fn = c.optJSONObject("function")
                            if (fn != null) {
                                val name = fn.optString("name")
                                if (name.isNotEmpty() && name != "null") toolNames[idx] = name
                                val argsDelta = fn.optString("arguments")
                                if (argsDelta.isNotEmpty() && argsDelta != "null") {
                                    toolArgs.getOrPut(idx) { StringBuilder() }.append(argsDelta)
                                }
                            }
                        }
                    }
                }
            }
            val calls = toolIds.keys.union(toolNames.keys).union(toolArgs.keys).sorted().map { idx ->
                ToolCall(
                    id = toolIds[idx]?.ifEmpty { "call_$idx" } ?: "call_$idx",
                    name = toolNames[idx] ?: "",
                    arguments = toolArgs[idx]?.toString() ?: "{}"
                )
            }.filter { it.name.isNotEmpty() }
            return ChatResult(content.toString(), calls, finishReason)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 完整的一轮对话（含最多 config.maxRounds 轮工具调用循环）。
     * history 会原地追加 assistant/user/tool 消息，供调用方持久化。
     */
    fun runTurn(
        context: Context,
        config: AgentConfig,
        history: JSONArray,
        host: AgentHost?,
        cancelled: () -> Boolean,
        listener: AgentListener
    ) {
        val tools = AgentTools.toolDefinitions()
        try {
            for (round in 1..config.maxRounds) {
                if (cancelled()) {
                    listener.onDone("已停止")
                    return
                }
                val result = chat(config, history, tools, cancelled) { delta -> listener.onDelta(delta) }
                if (cancelled()) {
                    listener.onDone("已停止")
                    return
                }
                val assistant = JSONObject().apply {
                    put("role", "assistant")
                    if (result.content.isNotEmpty()) put("content", result.content)
                    else put("content", JSONObject.NULL)
                }
                if (result.toolCalls.isNotEmpty()) {
                    val arr = JSONArray()
                    result.toolCalls.forEach { tc ->
                        arr.put(JSONObject().apply {
                            put("id", tc.id)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", tc.name)
                                put("arguments", tc.arguments.ifEmpty { "{}" })
                            })
                        })
                    }
                    assistant.put("tool_calls", arr)
                }
                synchronized(history) { history.put(assistant) }
                listener.onAssistantDone(result.content)

                if (result.toolCalls.isEmpty()) {
                    listener.onDone("")
                    return
                }
                for (tc in result.toolCalls) {
                    if (cancelled()) return
                    listener.onToolStart(tc.name, tc.arguments)
                    val args = runCatching { JSONObject(tc.arguments.ifBlank { "{}" }) }.getOrElse { JSONObject() }
                    val res = AgentTools.execute(context, tc.name, args, host)
                    listener.onToolResult(tc.name, res)
                    val toolMsg = JSONObject().apply {
                        put("role", "tool")
                        put("tool_call_id", tc.id)
                        put("content", res)
                    }
                    synchronized(history) { history.put(toolMsg) }
                }
            }
            listener.onDone("（工具调用轮数已达上限）")
        } catch (e: Exception) {
            listener.onError(e.message ?: e.toString())
        }
    }
}
