package com.zerocode.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ModelOption(
    val id: String,
    val label: String,
    val supportsReasoning: Boolean = true,
    val variants: List<String> = emptyList(),
)
data class SessionItem(val id: String, val title: String, val updated: Long)
data class AgentItem(
    val id: String,
    val name: String,
    val role: String,
    val color: String,
    val status: String,
    val lastTask: String,
    val lastOutput: String,
    val error: String?,
    val systemPrompt: String = "",
    val model: String = "",
)
data class McpItem(val id: String, val name: String, val url: String, val enabled: Boolean)
data class PromptItem(val id: String, val name: String, val content: String, val active: Boolean)
data class CustomModelItem(val id: String, val endpoint: String, val model: String)
data class TradeplaceEntry(val id: String, val key: String, val value: String, val author: String)
data class SkillItem(val id: String, val name: String, val description: String, val path: String, val enabled: Boolean)
data class ChatMessage(
    val role: String,
    var text: String,
    var reasoning: String = "",
    val tools: MutableList<String> = mutableListOf(),
)

object ZeroCodeApiClient {
    private const val BASE = "http://127.0.0.1:8787"

    private fun requestJson(
        method: String,
        path: String,
        body: JSONObject? = null,
        timeoutMs: Int = 10_000,
    ): JSONObject? {
        val conn = (URL("$BASE$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(body.toString())
                }
            }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
            JSONObject(text)
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    data class HealthStatus(val ok: Boolean, val detail: String)

    suspend fun healthStatus(): HealthStatus = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/health", timeoutMs = 4_000)
            ?: return@withContext HealthStatus(false, "Нет server.py")
        if (res.optBoolean("ok", false)) {
            return@withContext HealthStatus(true, "Готов")
        }
        val st = res.optInt("status", 0)
        val detail = if (st > 0) "OpenCode $st..." else "Запуск OpenCode..."
        HealthStatus(false, detail)
    }

    suspend fun health(): Boolean = healthStatus().ok

    suspend fun listModels(): List<ModelOption> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/models", timeoutMs = 15_000) ?: return@withContext emptyList()
        val arr = res.optJSONArray("models") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                val name = o.optString("name").ifBlank { id }
                val prov = o.optString("providerName").ifBlank { o.optString("provider") }
                val label = if (prov.isNotBlank() && !name.contains(prov, true)) "$name · $prov" else name
                val supportsReasoning = o.optBoolean("reasoning", true)
                val vArr = o.optJSONArray("variants")
                val variants = buildList {
                    if (vArr != null) {
                        for (j in 0 until vArr.length()) {
                            val v = vArr.optString(j).trim()
                            if (v.isNotEmpty() && !contains(v)) add(v)
                        }
                    }
                }
                add(ModelOption(id, label, supportsReasoning, variants))
            }
        }
    }

    suspend fun listSessions(): List<SessionItem> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/sessions") ?: return@withContext emptyList()
        val arr = res.optJSONArray("sessions") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                val title = o.optString("title").ifBlank { "Сессия ${id.take(6)}" }
                add(SessionItem(id, title, o.optLong("updated", 0L)))
            }
        }
    }

    suspend fun loadMessages(sessionId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/sessions/$sessionId/messages", timeoutMs = 12_000)
            ?: return@withContext emptyList()
        val arr = res.optJSONArray("messages") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val role = o.optString("role", "assistant")
                val text = o.optString("text", "")
                val reasoning = o.optString("reasoning", "")
                val msg = ChatMessage(role, text, reasoning)
                val toolsArr = o.optJSONArray("tools")
                if (toolsArr != null) {
                    for (j in 0 until toolsArr.length()) {
                        val t = toolsArr.optJSONObject(j)
                        val tName = t?.optString("name")?.ifBlank { t.optString("tool") } ?: ""
                        if (tName.isNotBlank()) msg.tools.add(tName)
                    }
                }
                add(msg)
            }
        }
    }

    suspend fun listAgents(): List<AgentItem> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/agents") ?: return@withContext emptyList()
        val arr = res.optJSONArray("agents") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rt = o.optJSONObject("runtime") ?: JSONObject()
                add(
                    AgentItem(
                        id = o.optString("id"),
                        name = o.optString("name", "Agent"),
                        role = o.optString("role", ""),
                        color = o.optString("color", "#6E56CF"),
                        status = rt.optString("status", "idle"),
                        lastTask = rt.optString("last_task", ""),
                        lastOutput = rt.optString("last_output", ""),
                        error = rt.optString("error").takeIf { it.isNotBlank() && it != "null" },
                        systemPrompt = o.optString("system_prompt", ""),
                        model = o.optString("model", ""),
                    ),
                )
            }
        }
    }

    suspend fun startAgent(agentId: String, task: String, model: String?): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject().put("task", task)
        if (!model.isNullOrBlank()) body.put("model", model)
        val res = requestJson("POST", "/api/agents/$agentId/start", body)
        res?.optBoolean("ok", false) == true
    }

    suspend fun stopAgent(agentId: String): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("POST", "/api/agents/$agentId/stop", JSONObject())
        res?.optBoolean("ok", false) == true
    }

    suspend fun listTradeplace(): Pair<List<TradeplaceEntry>, List<String>> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/tradeplace") ?: return@withContext Pair(emptyList(), emptyList())
        val ctxArr = res.optJSONArray("context") ?: JSONArray()
        val entries = buildList {
            for (i in 0 until ctxArr.length()) {
                val o = ctxArr.optJSONObject(i) ?: continue
                add(
                    TradeplaceEntry(
                        id = o.optString("id"),
                        key = o.optString("key"),
                        value = o.optString("value"),
                        author = o.optString("author", "User"),
                    ),
                )
            }
        }
        val filesArr = res.optJSONArray("files") ?: JSONArray()
        val files = buildList {
            for (i in 0 until filesArr.length()) {
                val o = filesArr.optJSONObject(i)
                val name = o?.optString("name") ?: filesArr.optString(i)
                if (name.isNotBlank()) add(name)
            }
        }
        Pair(entries, files)
    }

    suspend fun addTradeplaceContext(key: String, value: String): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson(
            "POST",
            "/api/tradeplace/context",
            JSONObject().put("key", key).put("value", value).put("author", "User"),
        )
        res != null && !res.has("error")
    }


    suspend fun createAgent(name: String, role: String, systemPrompt: String, model: String): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("name", name)
                .put("role", role)
                .put("system_prompt", systemPrompt)
                .put("model", model)
            val res = requestJson("POST", "/api/agents", body)
            res != null && !res.has("error")
        }

    suspend fun updateAgent(id: String, name: String, role: String, systemPrompt: String, model: String): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("name", name)
                .put("role", role)
                .put("system_prompt", systemPrompt)
                .put("model", model)
            val res = requestJson("PUT", "/api/agents/$id", body)
            res != null && !res.has("error")
        }

    suspend fun deleteAgent(id: String): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("DELETE", "/api/agents/$id")
        res?.optBoolean("ok", false) == true
    }

    suspend fun listCustomModels(): List<CustomModelItem> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/custom-models") ?: return@withContext emptyList()
        val arr = res.optJSONArray("models") ?: res.optJSONArray("items") ?: JSONArray()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                add(CustomModelItem(id, o.optString("endpoint"), o.optString("model")))
            }
        }
    }

    suspend fun addCustomModel(endpoint: String, apiKey: String, model: String): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("endpoint", endpoint)
                .put("api_key", apiKey)
                .put("model", model)
            val res = requestJson("POST", "/api/custom-models", body)
            res != null && !res.has("error")
        }

    suspend fun deleteCustomModel(id: String): Boolean = withContext(Dispatchers.IO) {
        val rawId = id.removePrefix("custom:")
        val res = requestJson("DELETE", "/api/custom-models/$rawId")
        res?.optBoolean("ok", false) == true
    }

    suspend fun listMcpServers(): List<McpItem> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/customization") ?: return@withContext emptyList()
        val arr = res.optJSONArray("mcp_servers") ?: JSONArray()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                add(McpItem(id, o.optString("name", "MCP"), o.optString("url"), o.optBoolean("enabled", true)))
            }
        }
    }

    suspend fun addMcpServer(name: String, url: String, apiKey: String): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("name", name)
                .put("url", url)
                .put("api_key", apiKey)
                .put("enabled", true)
            val res = requestJson("POST", "/api/customization/mcp", body)
            res != null && !res.has("error")
        }

    suspend fun toggleMcpServer(id: String, enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("PATCH", "/api/customization/mcp/$id", JSONObject().put("enabled", enabled))
        res != null && !res.has("error")
    }

    suspend fun deleteMcpServer(id: String): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("DELETE", "/api/customization/mcp/$id")
        res?.optBoolean("ok", false) == true
    }

    suspend fun listSystemPrompts(): List<PromptItem> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/customization") ?: return@withContext emptyList()
        val arr = res.optJSONArray("system_prompts") ?: JSONArray()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                add(PromptItem(id, o.optString("name", "Prompt"), o.optString("content"), o.optBoolean("active", true)))
            }
        }
    }

    suspend fun addSystemPrompt(name: String, content: String): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("name", name)
            .put("content", content)
            .put("active", true)
        val res = requestJson("POST", "/api/customization/prompts", body)
        res != null && !res.has("error")
    }

    suspend fun toggleSystemPrompt(id: String, active: Boolean): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("PATCH", "/api/customization/prompts/$id", JSONObject().put("active", active))
        res != null && !res.has("error")
    }

    suspend fun deleteSystemPrompt(id: String): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("DELETE", "/api/customization/prompts/$id")
        res?.optBoolean("ok", false) == true
    }

    suspend fun abortSession(sessionId: String) = withContext(Dispatchers.IO) {
        requestJson("POST", "/api/sessions/$sessionId/abort", JSONObject())
    }

    suspend fun getSkillsAndAutoSkill(): Pair<List<SkillItem>, Boolean> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/customization") ?: return@withContext Pair(emptyList(), false)
        val autoSkill = res.optBoolean("auto_skill", false)
        val arr = res.optJSONArray("skills") ?: JSONArray()
        val list = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    SkillItem(
                        id = o.optString("id"),
                        name = o.optString("name", o.optString("id")),
                        description = o.optString("description").ifBlank { o.optString("trigger") },
                        path = o.optString("path"),
                        enabled = o.optBoolean("enabled", true),
                    ),
                )
            }
        }
        Pair(list, autoSkill)
    }

    suspend fun setAutoSkill(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("POST", "/api/customization/auto-skill", JSONObject().put("enabled", enabled))
        res?.optBoolean("ok", false) == true
    }

    suspend fun uploadSkillFile(filename: String, markdown: String): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("filename", filename)
            .put("markdown", markdown)
        val res = requestJson("POST", "/api/customization/skills", body)
        res != null && !res.has("error")
    }

    suspend fun toggleSkill(id: String, enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("PATCH", "/api/customization/skills/$id", JSONObject().put("enabled", enabled))
        res != null && !res.has("error")
    }

    suspend fun deleteSkill(id: String): Boolean = withContext(Dispatchers.IO) {
        val res = requestJson("DELETE", "/api/customization/skills/$id")
        res?.optBoolean("ok", false) == true
    }

    fun streamChat(
        text: String,
        sessionId: String?,
        model: String?,
        reasoning: String,
        onSession: (String) -> Unit,
        onDelta: (String) -> Unit,
        onReasoning: (String) -> Unit,
        onTool: (String) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        var conn: HttpURLConnection? = null
        try {
            val payload = JSONObject()
                .put("text", text)
                .put("reasoning_effort", reasoning)
            if (!sessionId.isNullOrBlank()) payload.put("session_id", sessionId)
            if (!model.isNullOrBlank()) payload.put("model", model)

            conn = (URL("$BASE/api/chat/stream").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 900_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
            }

            if (conn.responseCode !in 200..299) {
                onError("HTTP ${conn.responseCode}")
                return
            }

            var gotDone = false
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var eventName = ""
                val dataBuf = StringBuilder()
                while (!isCancelled()) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("event:") -> eventName = line.substring(6).trim()
                        line.startsWith("data:") -> {
                            if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                            dataBuf.append(line.substring(5).trim())
                        }
                        line.isEmpty() -> {
                            if (dataBuf.isNotEmpty()) {
                                val obj = try { JSONObject(dataBuf.toString()) } catch (_: Throwable) { null }
                                if (obj != null) {
                                    when (eventName) {
                                        "session" -> obj.optString("session_id").takeIf { it.isNotBlank() }?.let(onSession)
                                        "delta" -> obj.optString("text").takeIf { it.isNotEmpty() }?.let(onDelta)
                                        "reasoning" -> obj.optString("text").takeIf { it.isNotEmpty() }?.let(onReasoning)
                                        "tool" -> {
                                            val tn = obj.optString("name").ifBlank { obj.optString("tool") }
                                            if (tn.isNotBlank()) onTool(tn)
                                        }
                                        "error" -> {
                                            onError(obj.optString("error", "Ошибка модели"))
                                            return
                                        }
                                        "done" -> {
                                            gotDone = true
                                            val sid = obj.optString("session_id").takeIf { it.isNotBlank() }
                                            val finalText = obj.optString("text")
                                            if (finalText.isNotEmpty()) onDelta(finalText)
                                            onDone(sid)
                                            return
                                        }
                                    }
                                }
                                dataBuf.setLength(0)
                                eventName = ""
                            }
                        }
                    }
                }
            }
            if (!isCancelled() && !gotDone) {
                onError("Поток ответа оборвался до завершения")
            } else {
                onDone(null)
            }
        } catch (e: Throwable) {
            if (!isCancelled()) {
                onError(e.message ?: "Ошибка соединения")
            }
        } finally {
            conn?.disconnect()
        }
    }
}
