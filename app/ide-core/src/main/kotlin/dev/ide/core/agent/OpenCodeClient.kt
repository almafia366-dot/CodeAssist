package dev.ide.core.agent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Small client for an already-running OpenCode server (for example AndiCode's local server).
 *
 * This is deliberately separate from AgentLoop and its provider registry: OpenCode owns its
 * session, model selection, tools and permission flow. It must not be represented as an
 * OpenAI-compatible LLM provider.
 */
internal class OpenCodeClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 600_000,
) {
    data class Session(val id: String)
    data class Reply(val text: String, val raw: JsonObject)
    data class ModelChoice(val id: String, val name: String)

    suspend fun models(): List<ModelChoice> = withContext(Dispatchers.IO) {
        val response = request("GET", "/provider")
        response["providers"]?.jsonArray.orEmpty().flatMap { providerValue ->
            val provider = providerValue.jsonObject
            val providerId = provider["id"]?.jsonPrimitive?.content ?: return@flatMap emptyList()
            val providerName = provider["name"]?.jsonPrimitive?.content ?: providerId
            val modelMap = provider["models"]?.jsonObject ?: return@flatMap emptyList()
            modelMap.entries.map { (modelId, modelValue) ->
                val modelName = modelValue.jsonObject["name"]?.jsonPrimitive?.content ?: modelId
                ModelChoice("$providerId/$modelId", "$providerName · $modelName")
            }
        }.sortedBy { it.name.lowercase() }
    }

    suspend fun health(): Boolean = withContext(Dispatchers.IO) {
        request("GET", "/global/health").let {
            it["healthy"]?.jsonPrimitive?.content == "true" || it.containsKey("version")
        }
    }

    suspend fun abort(session: Session) = withContext(Dispatchers.IO) {
        request("POST", "/session/${session.id}/abort")
    }

    suspend fun createSession(title: String? = null): Session = withContext(Dispatchers.IO) {
        val body = buildJsonObject { title?.let { put("title", it) } }
        val response = request("POST", "/session", body)
        val id = response["id"]?.jsonPrimitive?.content
            ?: throw IOException("OpenCode did not return a session id.")
        Session(id)
    }

    /**
     * Submit a text turn to OpenCode and wait for the server-side agent to finish.
     * Model and agent are optional because OpenCode's configured defaults should remain authoritative.
     */
    suspend fun prompt(
        session: Session,
        text: String,
        providerId: String? = null,
        modelId: String? = null,
        agent: String? = null,
    ): Reply = withContext(Dispatchers.IO) {
        require(text.isNotBlank()) { "Message cannot be empty." }
        val body = buildJsonObject {
            put("parts", JsonArray(listOf(buildJsonObject {
                put("type", "text")
                put("text", text)
            })))
            if (!providerId.isNullOrBlank() && !modelId.isNullOrBlank()) {
                put("model", buildJsonObject {
                    put("providerID", providerId)
                    put("modelID", modelId)
                })
            }
            if (!agent.isNullOrBlank()) put("agent", agent)
        }
        val latest = request("POST", "/session/${session.id}/prompt", body)
        val parts = latest["parts"]?.jsonArray.orEmpty()
        val answer = parts.mapNotNull { part ->
            val obj = part.jsonObject
            if (obj["type"]?.jsonPrimitive?.content == "text") {
                obj["text"]?.jsonPrimitive?.content
            } else null
        }.joinToString("")
        Reply(answer, latest)
    }

    private fun request(
        method: String,
        path: String,
        body: JsonObject? = null,
    ): JsonObject = requestElement(method, path, body).jsonObject

    private fun requestElement(
        method: String,
        path: String,
        body: JsonObject? = null,
    ) = run {
        val endpoint = baseUrl.trimEnd('/') + path
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw IOException("OpenCode HTTP $status: ${payload.take(500)}")
            }
            if (payload.isBlank()) Json.parseToJsonElement("{}")
            else Json.parseToJsonElement(payload)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:4098"
    }
}
