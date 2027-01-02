package dev.ide.android.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import dev.ide.core.agent.AndiCodeBridge
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Android host adapter for AndiCode's authenticated Messenger service.
 *
 * No TCP listener, shared filesystem protocol, or second agent runtime is created here. Every
 * request is delivered to AndiCode's own runtime process and scoped to the open CodeAssist project.
 */
internal class AndroidAndiCodeBridge(context: Context) : AndiCodeBridge {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun health(): Boolean {
        val value = request(OP_HEALTH)
        return value.asObject()["healthy"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
            ?: (value as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
            ?: false
    }

    override suspend fun models(): List<AndiCodeBridge.ModelChoice> {
        // The provider catalog may require a cold OpenCode start. AndiCode now fetches its
        // independent HTTP and CLI catalogs concurrently, but keep enough headroom for a cold
        // device and large provider configurations.
        val value = request(OP_MODELS, timeoutMs = MODELS_TIMEOUT_MS)
        val catalog = value as? JsonObject
        val providers = catalog?.get("all") as? JsonArray
            ?: catalog?.get("providers") as? JsonArray
            ?: value as? JsonArray
            ?: JsonArray(emptyList())
        return providers.mapNotNull { providerValue ->
            val provider = providerValue as? JsonObject ?: return@mapNotNull null
            val providerId = provider["id"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val providerName = provider["name"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: providerId
            val models = provider["models"] as? JsonObject ?: return@mapNotNull null
            models.mapNotNull { (modelId, modelValue) ->
                val model = modelValue as? JsonObject ?: return@mapNotNull null
                val modelName = model["name"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: modelId
                AndiCodeBridge.ModelChoice("$providerId/$modelId", "$providerName · $modelName")
            }
        }.flatten().distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }

    override suspend fun createSession(directory: String, title: String?): AndiCodeBridge.Session {
        val payload = buildJsonObject {
            put("directory", directory)
            title?.let { put("title", it) }
        }
        val value = request(OP_CREATE_SESSION, payload, timeoutMs = WORKSPACE_SYNC_TIMEOUT_MS)
        val obj = value.jsonObject
        val id = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: error("AndiCode did not return a session id.")
        return AndiCodeBridge.Session(id, directory)
    }

    override suspend fun abort(session: AndiCodeBridge.Session) {
        val payload = buildJsonObject { put("sessionId", session.id) }
        request(OP_ABORT, payload)
    }

    override suspend fun respondPermission(
        sessionId: String,
        permissionId: String,
        response: String,
        remember: Boolean,
    ): Boolean {
        require(response in setOf("once", "always", "reject")) { "Unknown permission response." }
        val payload = buildJsonObject {
            put("sessionId", sessionId)
            put("permissionId", permissionId)
            put("response", response)
            put("remember", remember)
        }
        return request(OP_PERMISSION, payload).asObject()["accepted"]
            ?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
    }

    override suspend fun answerQuestion(
        questionId: String,
        directory: String,
        answers: List<List<String>>,
    ): Boolean {
        val payload = buildJsonObject {
            put("questionId", questionId)
            put("directory", directory)
            put("answers", JsonArray(answers.map { row -> JsonArray(row.map(::JsonPrimitive)) }))
        }
        return request(OP_ANSWER_QUESTION, payload).asObject()["accepted"]
            ?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
    }

    override suspend fun rejectQuestion(questionId: String, directory: String): Boolean {
        val payload = buildJsonObject {
            put("questionId", questionId)
            put("directory", directory)
        }
        return request(OP_REJECT_QUESTION, payload).asObject()["accepted"]
            ?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
    }

    override suspend fun prompt(
        session: AndiCodeBridge.Session,
        text: String,
        providerId: String?,
        modelId: String?,
        agent: String?,
        onEvent: (JsonObject) -> Unit,
    ): AndiCodeBridge.Reply {
        require(text.isNotBlank()) { "Message cannot be empty." }
        val payload = buildJsonObject {
            put("sessionId", session.id)
            put("directory", session.directory)
            put("text", text)
            providerId?.let { put("providerId", it) }
            modelId?.let { put("modelId", it) }
            agent?.let { put("agent", it) }
        }
        val value = request(OP_PROMPT, payload, timeoutMs = PROMPT_TIMEOUT_MS, onEvent = onEvent)
        val parts = value.asObject()["parts"] as? JsonArray ?: JsonArray(emptyList())
        val answer = parts.mapNotNull { part ->
            val obj = part.asObject()
            if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                obj["text"]?.jsonPrimitive?.contentOrNull
            } else null
        }.joinToString("")
        return AndiCodeBridge.Reply(answer, value.toString())
    }

    private suspend fun request(
        operation: String,
        payload: JsonElement? = null,
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
        onEvent: ((JsonObject) -> Unit)? = null,
    ): JsonElement = withTimeout(timeoutMs) {
        suspendCancellableCoroutine { continuation ->
            val requestId = UUID.randomUUID().toString()
            var bound = false
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (binder == null) {
                        if (continuation.isActive) continuation.resumeWithException(
                            IllegalStateException("AndiCode bridge returned no Binder.")
                        )
                        unbind()
                        return
                    }
                    val remote = Messenger(binder)
                    val replyMessenger = Messenger(Handler(Looper.getMainLooper()) { incoming ->
                        if (incoming.what == MSG_EVENT) {
                            if (incoming.data.getString(KEY_REQUEST_ID) == requestId && onEvent != null) {
                                val rawEvent = incoming.data.getString(KEY_PAYLOAD).orEmpty()
                                runCatching { json.parseToJsonElement(rawEvent) as? JsonObject }
                                    .getOrNull()?.let { event -> runCatching { onEvent(normalizeEvent(event)) } }
                            }
                            return@Handler true
                        }
                        if (incoming.what != MSG_RESPONSE ||
                            incoming.data.getString(KEY_REQUEST_ID) != requestId
                        ) return@Handler true

                        if (!continuation.isActive) {
                            unbind()
                            return@Handler true
                        }
                        val ok = incoming.data.getBoolean(KEY_OK)
                        if (ok) {
                            val raw = incoming.data.getString(KEY_PAYLOAD).orEmpty()
                            runCatching { json.parseToJsonElement(raw) }
                                .onSuccess { continuation.resume(it) }
                                .onFailure { continuation.resumeWithException(it) }
                        } else {
                            continuation.resumeWithException(
                                IllegalStateException(
                                    incoming.data.getString(KEY_ERROR) ?: "AndiCode bridge request failed."
                                )
                            )
                        }
                        unbind()
                        true
                    })
                    val message = Message.obtain(null, MSG_REQUEST).apply {
                        replyTo = replyMessenger
                        data = Bundle().apply {
                            putString(KEY_REQUEST_ID, requestId)
                            putString(KEY_OPERATION, operation)
                            putString(KEY_PAYLOAD, payload?.toString().orEmpty())
                        }
                    }
                    try {
                        remote.send(message)
                    } catch (error: RemoteException) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                        unbind()
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (continuation.isActive) continuation.resumeWithException(
                        IllegalStateException("AndiCode disconnected during a bridge request.")
                    )
                    unbind()
                }

                private fun unbind() {
                    if (bound) {
                        bound = false
                        runCatching { appContext.unbindService(this) }
                    }
                }
            }

            val intent = Intent(ACTION_BIND).apply {
                component = ComponentName(ANDICODE_PACKAGE, BRIDGE_SERVICE)
                setPackage(ANDICODE_PACKAGE)
            }
            try {
                bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                if (!bound) {
                    continuation.resumeWithException(
                        IllegalStateException("AndiCode is not installed or its bridge service is unavailable.")
                    )
                }
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            }
            continuation.invokeOnCancellation {
                if (bound) {
                    bound = false
                    runCatching { appContext.unbindService(connection) }
                }
            }
        }
    }

    /** Translate the service's dotted event names into the stable shape consumed by AgentBackend. */
    private fun normalizeEvent(event: JsonObject): JsonObject {
        val type = event["type"]?.jsonPrimitive?.contentOrNull
        return when (type) {
            "message.part.delta" -> buildJsonObject {
                put("type", "message_part_delta")
                put("payload", event)
            }
            "message.part.updated" -> buildJsonObject {
                put("type", "message_part_updated")
                put("payload", event["part"] ?: event)
            }
            "message.updated" -> buildJsonObject {
                put("type", "message_updated")
                put("payload", event)
            }
            "session.idle" -> buildJsonObject {
                put("type", "session_status_changed")
                put("payload", buildJsonObject {
                    event["sessionId"]?.jsonPrimitive?.contentOrNull?.let { put("sessionId", it) }
                    put("status", "idle")
                })
            }
            "session.status" -> buildJsonObject {
                put("type", "session_status_changed")
                put("payload", buildJsonObject {
                    event["sessionId"]?.jsonPrimitive?.contentOrNull?.let { put("sessionId", it) }
                    event["status"]?.jsonPrimitive?.contentOrNull?.let { put("status", it) }
                    event["retry"]?.let { put("retry", it) }
                })
            }
            "session.error" ->
                if (event["isAbort"]?.toString()?.trim('"') == "true") {
                    buildJsonObject {
                        put("type", "session_status_changed")
                        put("payload", buildJsonObject { put("status", "idle") })
                    }
                } else {
                    buildJsonObject {
                        put("type", "session_error")
                        put("payload", event)
                    }
                }
            "permission.asked" -> buildJsonObject {
                put("type", "permission_asked")
                put("payload", event["request"] ?: event)
            }
            "question.asked" -> buildJsonObject {
                put("type", "question_asked")
                put("payload", event["request"] ?: event)
            }
            else -> event
        }
    }

    private fun JsonElement.asObject(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())

    private companion object {
        const val ANDICODE_PACKAGE = "com.yugahashimoto.andcode"
        const val BRIDGE_SERVICE = "com.yugahashimoto.andcode.runtime.bridge.CodeAssistBridgeService"
        const val ACTION_BIND = "com.yugahashimoto.andcode.action.BIND_CODEASSIST_BRIDGE"
        const val MSG_REQUEST = 1
        const val MSG_RESPONSE = 2
        const val MSG_EVENT = 3
        const val KEY_REQUEST_ID = "request_id"
        const val KEY_OPERATION = "operation"
        const val KEY_PAYLOAD = "payload"
        const val KEY_OK = "ok"
        const val KEY_ERROR = "error"
        const val OP_HEALTH = "health"
        const val OP_MODELS = "models"
        const val OP_CREATE_SESSION = "create_session"
        const val OP_ABORT = "abort"
        const val OP_PERMISSION = "permission"
        const val OP_ANSWER_QUESTION = "answer_question"
        const val OP_REJECT_QUESTION = "reject_question"
        const val OP_PROMPT = "prompt"
        const val REQUEST_TIMEOUT_MS = 30_000L
        const val MODELS_TIMEOUT_MS = 120_000L
        const val PROMPT_TIMEOUT_MS = 10 * 60 * 1000L
        const val WORKSPACE_SYNC_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
