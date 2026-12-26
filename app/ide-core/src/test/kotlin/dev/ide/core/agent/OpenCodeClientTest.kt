package dev.ide.core.agent

import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class OpenCodeClientTest {


    @Test
    fun requestsUseOpenCodeBasicAuthenticationAndModelsAreReadFromServer() = runBlocking {
        val authorization = AtomicReference<String?>(null)
        val response = """{"all":[{"id":"anthropic","name":"Anthropic","models":{"claude-sonnet":{"name":"Claude Sonnet"}}}]}"""
        withServer(response, authorization) { baseUrl, requestLine ->
            val models = OpenCodeClient(baseUrl, password = "local-secret").models()
            assertEquals("GET /provider HTTP/1.1", requestLine())
            assertEquals("Basic b3BlbmNvZGU6bG9jYWwtc2VjcmV0", authorization.get())
            assertEquals(listOf(OpenCodeClient.ModelChoice("anthropic/claude-sonnet", "Anthropic · Claude Sonnet")), models)
        }
    }

    @Test
    fun promptSendsTheExplicitOpenCodeProviderAndModelSelection() = runBlocking {
        val requestBody = AtomicReference<String?>(null)
        val project = java.nio.file.Paths.get("/tmp/CodeAssist Demo")
        val session = OpenCodeClient.Session("ses_test_123", project.toAbsolutePath().normalize().toString())

        withServer(
            """{"parts":[{"type":"text","text":"OpenCode reply"}]}""",
            capturedBody = requestBody,
        ) { baseUrl, requestLine ->
            val reply = OpenCodeClient(baseUrl, password = "local-secret").prompt(
                session,
                "Use the selected model",
                providerId = "anthropic",
                modelId = "claude-sonnet",
            )
            assertEquals("OpenCode reply", reply.text)
            assertEquals(
                "POST /session/ses_test_123/message?directory=%2Ftmp%2FCodeAssist+Demo HTTP/1.1",
                requestLine(),
            )
            assertTrue(requestBody.get().orEmpty().contains("\"providerID\":\"anthropic\""))
            assertTrue(requestBody.get().orEmpty().contains("\"modelID\":\"claude-sonnet\""))
        }
    }

    @Test
    fun createSessionScopesRequestToEncodedProjectDirectory() {
        val directory = "/storage/projects/My App #1/源码"
        val path = OpenCodeClient.sessionCreatePath(directory)

        assertTrue(path.startsWith("/session?directory="))
        assertTrue(path.contains("My+App+%231"))
        assertTrue(path.contains("%E6%BA%90%E7%A0%81"))
        assertFalse(path.contains("#1"))
    }

    @Test
    fun healthReadsOpenCodeHealthResponse() = runBlocking {
        withServer("""{"healthy":true,"version":"server-version-is-informational"}""") { baseUrl, requestLine ->
            assertTrue(OpenCodeClient(baseUrl).health())
            assertEquals("GET /global/health HTTP/1.1", requestLine())
        }
    }

    @Test
    fun createSessionPostsDirectoryAndReadsSessionId() = runBlocking {
        withServer("""{"id":"ses_test_123"}""") { baseUrl, requestLine ->
            val project = java.nio.file.Paths.get("/tmp/CodeAssist Demo")
            val session = OpenCodeClient(baseUrl).createSession(project, "CodeAssist task")
            assertEquals("ses_test_123", session.id)
            assertEquals(project.toAbsolutePath().normalize().toString(), session.directory)
            assertTrue(requestLine().startsWith("POST /session?directory=%2Ftmp%2FCodeAssist+Demo HTTP/1.1"))
        }
    }

    @Test
    fun promptAndAbortRemainScopedToTheSessionProject() = runBlocking {
        val project = java.nio.file.Paths.get("/tmp/CodeAssist Demo")
        val session = OpenCodeClient.Session("ses_test_123", project.toAbsolutePath().normalize().toString())

        withServer("""{"parts":[{"type":"text","text":"OpenCode reply"}]}""") { baseUrl, requestLine ->
            val reply = OpenCodeClient(baseUrl).prompt(session, "Inspect this project")
            assertEquals("OpenCode reply", reply.text)
            assertEquals(
                "POST /session/ses_test_123/message?directory=%2Ftmp%2FCodeAssist+Demo HTTP/1.1",
                requestLine(),
            )
        }

        withServer("{}") { baseUrl, requestLine ->
            OpenCodeClient(baseUrl).abort(session)
            assertEquals(
                "POST /session/ses_test_123/abort?directory=%2Ftmp%2FCodeAssist+Demo HTTP/1.1",
                requestLine(),
            )
        }
    }

    private suspend fun withServer(
        responseBody: String,
        capturedAuthorization: AtomicReference<String?>? = null,
        capturedBody: AtomicReference<String?>? = null,
        block: suspend (String, () -> String) -> Unit,
    ) {
        val server = ServerSocket(0)
        val capturedRequestLine = AtomicReference("")
        val worker = thread(start = true, isDaemon = true) {
            server.use { listener ->
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    capturedRequestLine.set(input.readLine().orEmpty())
                    var contentLength = 0
                    var line = input.readLine()
                    while (!line.isNullOrEmpty()) {
                        if (line.startsWith("Authorization:", ignoreCase = true)) capturedAuthorization?.set(line.substringAfter(':').trim())
                        if (line.startsWith("Content-Length:", ignoreCase = true)) contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        line = input.readLine()
                    }
                    if (contentLength > 0) {
                        val body = CharArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val count = input.read(body, read, contentLength - read)
                            if (count < 0) break
                            read += count
                        }
                        capturedBody?.set(String(body, 0, read))
                    }
                    val bytes = responseBody.toByteArray(StandardCharsets.UTF_8)
                    val output = socket.getOutputStream()
                    output.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8),
                    )
                    output.write(bytes)
                    output.flush()
                }
            }
        }
        try {
            block("http://127.0.0.1:${server.localPort}") { capturedRequestLine.get() }
        } finally {
            worker.join(5_000)
            server.close()
        }
    }
}
