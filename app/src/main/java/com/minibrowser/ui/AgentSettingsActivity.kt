package com.minibrowser.ui

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.minibrowser.R
import com.minibrowser.agent.AgentConfig

/** 智能体配置页：接口地址 / 模型 / API Key / 系统提示词 / 最大工具轮数。 */
class AgentSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_agent_settings)
        val config = AgentConfig.getInstance(this)
        val baseUrl = findViewById<EditText>(R.id.asBaseUrl)
        val model = findViewById<EditText>(R.id.asModel)
        val apiKey = findViewById<EditText>(R.id.asApiKey)
        val prompt = findViewById<EditText>(R.id.asSystemPrompt)
        val rounds = findViewById<EditText>(R.id.asMaxRounds)

        baseUrl.setText(config.baseUrl)
        model.setText(config.model)
        apiKey.setText(config.apiKey)
        prompt.setText(config.systemPrompt)
        rounds.setText(config.maxRounds.toString())

        findViewById<Button>(R.id.asBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.asSave).setOnClickListener {
            val b = baseUrl.text.toString().trim()
            val m = model.text.toString().trim()
            if (b.isEmpty()) { toast("接口地址不能为空"); return@setOnClickListener }
            if (m.isEmpty()) { toast("模型不能为空"); return@setOnClickListener }
            config.baseUrl = b
            config.model = m
            config.apiKey = apiKey.text.toString().trim()
            config.systemPrompt = prompt.text.toString()
            config.maxRounds = rounds.text.toString().toIntOrNull() ?: 6
            toast("已保存")
            finish()
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
