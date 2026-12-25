package com.minibrowser.ui

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.minibrowser.R
import com.minibrowser.agent.AgentClient
import com.minibrowser.agent.AgentConfig
import com.minibrowser.agent.AgentHostHolder
import com.minibrowser.agent.AgentTools
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 智能体聊天页（对应 Electron 版 agent-panel.js 的侧边栏面板）。
 * 流式展示回复与工具调用过程；支持新对话、设置、技能列表、执行产物面板。
 */
class AgentActivity : AppCompatActivity() {

    private lateinit var config: AgentConfig
    private lateinit var scroll: ScrollView
    private lateinit var messagesBox: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendBtn: Button

    private var history = JSONArray()
    @Volatile private var running = false
    @Volatile private var cancelRequested = false
    private var currentAssistant: TextView? = null
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val pad = 24

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_agent)
        config = AgentConfig.getInstance(this)
        scroll = findViewById(R.id.agentScroll)
        messagesBox = findViewById(R.id.agentMessages)
        input = findViewById(R.id.agentInput)
        sendBtn = findViewById(R.id.agentSend)

        findViewById<Button>(R.id.agentBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.agentNew).setOnClickListener { newChat() }
        findViewById<Button>(R.id.agentArtifacts).setOnClickListener { showArtifacts() }
        findViewById<Button>(R.id.agentSkills).setOnClickListener { showSkills() }
        findViewById<Button>(R.id.agentSettings).setOnClickListener {
            startActivity(Intent(this, AgentSettingsActivity::class.java))
        }
        sendBtn.setOnClickListener {
            if (running) {
                cancelRequested = true
                sendBtn.text = "停止中…"
            } else {
                sendMessage()
            }
        }
        newChat()
    }

    override fun onResume() {
        super.onResume()
        if (!config.isConfigured()) {
            addSystemHint("尚未配置智能体接口与 API Key，请点击右上角「设置」填写。")
        }
    }

    private fun newChat() {
        cancelRequested = true
        running = false
        sendBtn.text = "发送"
        sendBtn.isEnabled = true
        messagesBox.removeAllViews()
        currentAssistant = null
        history = JSONArray()
        val sys = JSONObject().apply {
            put("role", "system")
            put("content", config.effectiveSystemPrompt() + "\n\n【可用技能】\n" + AgentTools.skillsSummary(this@AgentActivity))
        }
        history.put(sys)
    }

    private fun sendMessage() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        if (!config.isConfigured()) {
            toast("请先在「设置」里配置接口地址、模型与 API Key")
            startActivity(Intent(this, AgentSettingsActivity::class.java))
            return
        }
        input.setText("")
        addUserBubble(text)
        synchronized(history) {
            history.put(JSONObject().apply {
                put("role", "user")
                put("content", text)
            })
        }
        running = true
        cancelRequested = false
        sendBtn.text = "停止"
        currentAssistant = null

        val host = AgentHostHolder.host
        Thread {
            AgentClient.runTurn(
                context = this,
                config = config,
                history = history,
                host = host,
                cancelled = { cancelRequested },
                listener = object : AgentClient.AgentListener {
                    override fun onDelta(text: String) {
                        ui.post {
                            if (currentAssistant == null) {
                                currentAssistant = addAssistantBubble("")
                            }
                            currentAssistant?.append(text)
                            scrollToBottom()
                        }
                    }

                    override fun onToolStart(name: String, args: String) {
                        ui.post {
                            currentAssistant = null
                            addToolLine("🔧 调用工具：$name ${args.take(160)}")
                            scrollToBottom()
                        }
                    }

                    override fun onToolResult(name: String, result: String) {
                        ui.post {
                            addToolLine("   ↳ $name 返回：${result.replace(Regex("\\s+"), " ").take(200)}")
                            scrollToBottom()
                        }
                    }

                    override fun onAssistantDone(content: String) {
                        ui.post {
                            // 流式 delta 已经创建并填充了气泡；仅在没有任何 delta 时补一个
                            if (content.isNotBlank() && currentAssistant == null) {
                                addAssistantBubble(content)
                            }
                            currentAssistant = null
                        }
                    }

                    override fun onDone(message: String) {
                        ui.post {
                            if (message.isNotBlank()) addSystemHint(message)
                            finishTurn()
                        }
                    }

                    override fun onError(message: String) {
                        ui.post {
                            addSystemHint("❌ 出错：$message")
                            finishTurn()
                        }
                    }
                }
            )
        }.start()
    }

    private fun finishTurn() {
        running = false
        sendBtn.text = "发送"
        sendBtn.isEnabled = true
        persistSession()
        scrollToBottom()
    }

    private fun persistSession() {
        Thread {
            runCatching {
                val dir = File(filesDir, "AgentSessions").apply { mkdirs() }
                val obj = JSONObject().apply {
                    put("savedAt", System.currentTimeMillis())
                    put("messages", JSONArray(history.toString()))
                }
                File(dir, "latest.json").writeText(obj.toString(), Charsets.UTF_8)
            }
        }.start()
    }

    // ---------------- 消息气泡 ----------------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun addUserBubble(text: String): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(0xFF2563EB.toInt())
            setTextColor(0xFFFFFFFF.toInt())
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END
            topMargin = dp(6); bottomMargin = dp(6)
            leftMargin = dp(40)
        }
        messagesBox.addView(tv, lp)
        scrollToBottom()
        return tv
    }

    private fun addAssistantBubble(text: String): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(0xFFECEFF3.toInt())
            setTextColor(0xFF1F2328.toInt())
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(4); bottomMargin = dp(4)
            rightMargin = dp(20)
        }
        messagesBox.addView(tv, lp)
        currentAssistant = tv
        return tv
    }

    private fun addToolLine(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(0xFF6B7280.toInt())
            setTypeface(Typeface.MONOSPACE)
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        messagesBox.addView(tv)
        currentAssistant = null
    }

    private fun addSystemHint(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(0xFF8C959F.toInt())
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        messagesBox.addView(tv)
        currentAssistant = null
    }

    private fun scrollToBottom() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------------- 技能 / 产物 ----------------
    private fun showSkills() {
        val skills = AgentTools.loadSkills(this)
        if (skills.isEmpty()) {
            toast("暂无技能")
            return
        }
        val names = skills.map { "${it.name}（${it.id}）" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("可用技能")
            .setItems(names) { _, which ->
                val s = skills[which]
                MaterialAlertDialogBuilder(this)
                    .setTitle("${s.name}\n${s.description}")
                    .setMessage(s.body)
                    .setPositiveButton("关闭", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showArtifacts() {
        val files = AgentTools.listArtifacts(this)
        if (files.isEmpty()) {
            toast("还没有执行产物。让智能体写文件或截图后会出现在这里。")
            return
        }
        val labels = files.map { "${it.name}（${it.length()} B）" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("执行产物")
            .setItems(labels) { _, which -> openArtifact(files[which]) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun openArtifact(file: File) {
        val ext = file.extension.lowercase()
        val preview = if (ext in setOf("png", "jpg", "jpeg", "webp", "gif")) {
            null
        } else runCatching {
            file.readText(Charsets.UTF_8).take(6000)
        }.getOrNull()
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
        if (preview != null) {
            builder.setMessage(preview)
        } else if (ext in setOf("png", "jpg", "jpeg", "webp", "gif")) {
            val iv = android.widget.ImageView(this)
            val bmp = runCatching { android.graphics.BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (bmp != null) {
                iv.setImageBitmap(bmp)
                iv.adjustViewBounds = true
                builder.setView(iv)
            } else builder.setMessage(file.absolutePath)
        } else {
            builder.setMessage(file.absolutePath)
        }
        builder.setPositiveButton("分享") { _, _ ->
            runCatching {
                val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = if (preview == null) "image/*" else "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "分享产物"))
            }.onFailure { toast("分享失败：${it.message}") }
        }
        builder.setNegativeButton("关闭", null)
        builder.show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
