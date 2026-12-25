package dev.ide.core.agent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * HTTP bridge to an already-running OpenCode server.
 *
 * Uses the current /api HTTP surface. The API root is deliberately configurable and no
 * OpenCode release is pinned. An empty directory means "use the server's configured location".
 */
internal class OpenCodeClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 600_000,
) {
    data class Session(val id: String, val directory: String = "")
    data class Reply(val text: String, val raw: JsonObject)
    data class ModelChoice(val id: String, val name: String)
    data class ServerInfo(val healthy: Boolean, val version: String? = null)

    init {
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
            "OpenCode server URL must use HTTP or HTTPS."
        }
        require(connectTimeoutMs > 0 && readTimeoutMs > 0) { "Timeouts must be positive." }
    }

    suspend fun serverInfo(): ServerInfo = withContext(Dispatchers.IO) {
        val response = request("GET", "/api/info")
        ServerInfo(
            healthy = response["healthy"]?.jsonPrimitive?.content == "true" ||
                response["ready"]?.jsonPrimitive?.content == "true" ||
                response.containsKey("version") || response.containsKey("server"),
            version = response["version"]?.jsonPrimitive?.content,
        )
    }

    suspend fun health(): Boolean = serverInfo().healthy

    suspend fun models(): List<ModelChoice> = withContext(Dispatchers.IO) {
        val response = try {
            request("GET", "/api/model")
        } catch (error: IOException) {
            // Older OpenCode servers exposed the provider/model map at /provider.
            // Keep that compatibility path, but use the current typed model endpoint first.
            if (!error.message.orEmpty().contains("HTTP 404")) throw error
            request("GET", "/provider")
        }

        val modelData = response["data"]?.jsonArray
        if (modelData != null) {
            modelData.mapNotNull { modelValue ->
                val model = modelValue.jsonObject
                val providerId = model["providerID"]?.jsonPrimitive?.content
                    ?: return@mapNotNull null
                val modelId = model["id"]?.jsonPrimitive?.content
                    ?: return@mapNotNull null
                if (model["enabled"]?.jsonPrimitive?.content == "false") return@mapNotNull null
                val modelName = model["name"]?.jsonPrimitive?.content ?: modelId
                ModelChoice("$providerId/$modelId", "$providerId · $modelName")
            }.sortedBy { it.name.lowercase() }
        } else {
            val providers = response["all"]?.jsonArray ?: response["providers"]?.jsonArray
            providers.orEmpty().flatMap { providerValue ->
                val provider = providerValue.jsonObject
                val providerId = provider["id"]?.jsonPrimitive?.content ?: return@flatMap emptyList()
                val providerName = provider["name"]?.jsonPrimitive?.content ?: providerId
                val modelMap = provider["models"]?.jsonObject ?: return@flatMap emptyList()
                modelMap.entries.mapNotNull { (modelId, modelValue) ->
                    val model = modelValue.jsonObject
                    if (model["disabled"]?.jsonPrimitive?.content == "true") return@mapNotNull null
                    val modelName = model["name"]?.jsonPrimitive?.content ?: modelId
                    ModelChoice("$providerId/$modelId", "$providerName · $modelName")
                }
            }.sortedBy { it.name.lowercase() }
        }
    }

    suspend fun createSession(directory: Path? = null, title: String? = null): Session = withContext(Dispatchers.IO) {
        val absoluteDirectory = directory?.toAbsolutePath()?.normalize()?.toString().orEmpty()
        val body = buildJsonObject { title?.let { put("title", it) } }
        val response = request("POST", sessionCreatePath(absoluteDirectory), body)
        val id = response["id"]?.jsonPrimitive?.content
            ?: throw IOException("OpenCode did not return a session id.")
        Session(id, absoluteDirectory)
    }

    suspend fun abort(session: Session) = withContext(Dispatchers.IO) {
        request("POST", sessionPath(session, "interrupt"))
    }

    /**
     * Submit a message and wait for execution to finish. The current API separates queueing
     * (/prompt) from completion (/experimental/.../wait); reading messages afterwards avoids
     * treating the queue acknowledgement as the assistant's answer.
     */
    suspend fun prompt(
        session: Session,
        text: String,
        providerId: String? = null,
        modelId: String? = null,
        agent: String? = null,
    ): Reply = withContext(Dispatchers.IO) {
        require(text.isNotBlank()) { "Message cannot be empty." }
        if (!providerId.isNullOrBlank() && !modelId.isNullOrBlank()) {
            request("POST", sessionPath(session, "model"), buildJsonObject {
                put("model", buildJsonObject {
                    put("id", modelId)
                    put("providerID", providerId)
                })
            })
        }
        if (!agent.isNullOrBlank()) {
            request("POST", sessionPath(session, "agent"), buildJsonObject { put("agent", agent) })
        }
        val body = buildJsonObject { put("text", text) }
        request("POST", sessionPath(session, "prompt"), body)
        request("POST", "/api/experimental/session/" + encodePathSegment(session.id) + "/wait")
        val latestElement = requestElement(
            "GET",
            sessionPath(session, "message") + "?limit=20&order=desc",
        )
        val messages = when (latestElement) {
            is JsonArray -> latestElement
            is JsonObject -> latestElement["data"]?.jsonArray
                ?: latestElement["items"]?.jsonArray
                ?: latestElement["messages"]?.jsonArray
                ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        val assistant = messages.asSequence()
            .map { it.jsonObject }
            .firstOrNull {
                it["type"]?.jsonPrimitive?.content == "assistant" ||
                    it["info"]?.jsonObject?.get("role")?.jsonPrimitive?.content == "assistant"
            }
        val answer = (assistant?.get("content")?.jsonArray ?: assistant?.get("parts")?.jsonArray).orEmpty()
            .mapNotNull { part ->
                val obj = part.jsonObject
                if (obj["type"]?.jsonPrimitive?.content == "text") obj["text"]?.jsonPrimitive?.content else null
            }.joinToString("")
        val raw = latestElement as? JsonObject ?: JsonObject(mapOf("messages" to messages))
        Reply(answer, raw)
    }

    private fun request(method: String, path: String, body: JsonObject? = null): JsonObject =
        requestElement(method, path, body).jsonObject

    private fun requestElement(method: String, path: String, body: JsonObject? = null): JsonElement {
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
                connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw IOException("OpenCode HTTP $status: ${payload.take(500)}")
            if (payload.isBlank()) return JsonObject(emptyMap())
            return Json.parseToJsonElement(payload)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:4097"
        const val LEGACY_DEFAULT_BASE_URL = "http://127.0.0.1:4098"

        internal fun sessionCreatePath(directory: String): String =
            "/api/session" + if (directory.isBlank()) "" else "?location%5Bdirectory%5D=" + encodeQueryValue(directory)

        internal fun sessionPath(session: Session, operation: String): String {
            val suffix = if (operation.isBlank()) "" else "/$operation"
            return "/api/session/${encodePathSegment(session.id)}$suffix"
        }

        private fun encodeQueryValue(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
    }
}
