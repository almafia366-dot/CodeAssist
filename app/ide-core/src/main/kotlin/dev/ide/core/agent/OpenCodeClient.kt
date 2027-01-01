package dev.ide.core.agent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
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

/** Host-provided IPC port for AndiCode. The Android host supplies a Messenger implementation;
 * desktop and tests may leave it absent and use the compatible HTTP client below. */
interface AndiCodeBridge {
    data class Session(val id: String, val directory: String)
    data class ModelChoice(val id: String, val name: String)
    data class Reply(val text: String, val rawJson: String)

    suspend fun health(): Boolean
    suspend fun models(): List<ModelChoice>
    suspend fun createSession(directory: String, title: String?): Session
    suspend fun abort(session: Session)
    suspend fun respondPermission(sessionId: String, permissionId: String, response: String, remember: Boolean): Boolean
    suspend fun answerQuestion(questionId: String, directory: String, answers: List<List<String>>): Boolean
    suspend fun rejectQuestion(questionId: String, directory: String): Boolean
    suspend fun prompt(session: Session, text: String, providerId: String?, modelId: String?, agent: String?, onEvent: (JsonObject) -> Unit = {}): Reply
}

/**
 * HTTP client for an already-running OpenCode server (for example AndiCode's local server).
 *
 * OpenCode owns its sessions, model selection, tools and permission flow. This client deliberately
 * stays outside AgentLoop and the OpenAI-compatible provider registry.
 */
internal class OpenCodeClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val password: String = "",
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 600_000,
    private val bridge: AndiCodeBridge? = null,
) {
    data class Session(val id: String, val directory: String)
    data class Reply(val text: String, val raw: JsonObject)
    data class ModelChoice(val id: String, val name: String)

    init {
        if (bridge == null) {
            require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
                "OpenCode server URL must use HTTP or HTTPS."
            }
        }
        require(connectTimeoutMs > 0 && readTimeoutMs > 0) { "Timeouts must be positive." }
    }

    suspend fun models(): List<ModelChoice> {
        bridge?.let { return it.models().map { model -> ModelChoice(model.id, model.name) } }
        return withContext(Dispatchers.IO) {
        val response = request("GET", "/provider")
        (response["all"]?.jsonArray ?: response["providers"]?.jsonArray).orEmpty().flatMap { providerValue ->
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
    }

    /** Version is informational only: no release number is required or pinned by this client. */
    data class ServerInfo(val healthy: Boolean, val version: String? = null)

    suspend fun serverInfo(): ServerInfo {
        bridge?.let { return ServerInfo(healthy = it.health()) }
        return withContext(Dispatchers.IO) {
        val response = request("GET", "/global/health")
        ServerInfo(
            healthy = response["healthy"]?.jsonPrimitive?.content == "true",
            version = response["version"]?.jsonPrimitive?.content,
        )
        }
    }

    suspend fun health(): Boolean = serverInfo().healthy

    /**
     * Create a session in the active CodeAssist project. OpenCode's server API scopes the request
     * with the `directory` query parameter; omitting it would silently bind work to the server's
     * process directory instead of the project currently open in the IDE.
     */
    suspend fun createSession(directory: Path, title: String? = null): Session {
        val absoluteDirectory = directory.toAbsolutePath().normalize().toString()
        bridge?.let {
            val session = it.createSession(absoluteDirectory, title)
            return Session(session.id, session.directory)
        }
        return withContext(Dispatchers.IO) {
        val body = buildJsonObject { title?.let { put("title", it) } }
        val response = request("POST", sessionCreatePath(absoluteDirectory), body)
        val id = response["id"]?.jsonPrimitive?.content
            ?: throw IOException("OpenCode did not return a session id.")
        Session(id, absoluteDirectory)
        }
    }

    suspend fun abort(session: Session) {
        bridge?.let { it.abort(AndiCodeBridge.Session(session.id, session.directory)); return }
        withContext(Dispatchers.IO) {
            request("POST", sessionPath(session, "abort"))
        }
    }

    suspend fun respondPermission(sessionId: String, permissionId: String, response: String, remember: Boolean): Boolean =
        bridge?.respondPermission(sessionId, permissionId, response, remember)
            ?: throw IOException("Permission decisions require the authenticated AndiCode bridge.")

    suspend fun answerQuestion(questionId: String, directory: String, answers: List<List<String>>): Boolean =
        bridge?.answerQuestion(questionId, directory, answers)
            ?: throw IOException("Question answers require the authenticated AndiCode bridge.")

    suspend fun rejectQuestion(questionId: String, directory: String): Boolean =
        bridge?.rejectQuestion(questionId, directory)
            ?: throw IOException("Question rejection requires the authenticated AndiCode bridge.")

    /**
     * Submit a text turn and wait for the complete assistant response. Streaming is a separate
     * milestone; this synchronous endpoint keeps the initial bridge small and deterministic.
     */
    suspend fun prompt(
        session: Session,
        text: String,
        providerId: String? = null,
        modelId: String? = null,
        agent: String? = null,
        onEvent: (JsonObject) -> Unit = {},
    ): Reply {
        require(text.isNotBlank()) { "Message cannot be empty." }
        bridge?.let {
            val bridgeSession = AndiCodeBridge.Session(session.id, session.directory)
            val reply = it.prompt(bridgeSession, text, providerId, modelId, agent, onEvent)
            return Reply(
                reply.text,
                runCatching { Json.parseToJsonElement(reply.rawJson).jsonObject }.getOrDefault(JsonObject(emptyMap())),
            )
        }
        return withContext(Dispatchers.IO) {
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
        // The server API routes project-scoped requests by the directory query parameter.
        // Keep every operation on this session bound to the workspace used at creation time.
        val latest = request("POST", sessionPath(session, "message"), body)
        val parts = latest["parts"]?.jsonArray.orEmpty()
        val answer = parts.mapNotNull { part ->
            val obj = part.jsonObject
            if (obj["type"]?.jsonPrimitive?.content == "text") {
                obj["text"]?.jsonPrimitive?.content
            } else null
        }.joinToString("")
        Reply(answer, latest)
        }
    }

    private fun request(method: String, path: String, body: JsonObject? = null): JsonObject {
        val endpoint = baseUrl.trimEnd('/') + path
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            if (password.isNotBlank()) {
                val credentials = "opencode:$password".toByteArray(StandardCharsets.UTF_8)
                setRequestProperty("Authorization", "Basic ${Base64.getEncoder().encodeToString(credentials)}")
            }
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
            if (status !in 200..299) {
                throw IOException("OpenCode HTTP $status: ${payload.take(500)}")
            }
            if (payload.isBlank()) return JsonObject(emptyMap())
            return Json.parseToJsonElement(payload).jsonObject
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:4098"

        internal fun sessionCreatePath(directory: String): String {
            require(directory.isNotBlank()) { "Project directory cannot be blank." }
            return "/session?directory=" + encodeQueryValue(directory)
        }

        private fun sessionPath(session: Session, operation: String): String {
            require(session.directory.isNotBlank()) { "Session project directory cannot be blank." }
            return "/session/${encodePathSegment(session.id)}/$operation?directory=" +
                encodeQueryValue(session.directory)
        }

        private fun encodeQueryValue(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
    }
}
