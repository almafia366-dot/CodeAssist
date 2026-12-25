package dev.ide.core.agent

import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class OpenCodeClientTest {
    @Test
    fun sessionPathsUseCurrentApiAndEncodeDirectory() {
        val directory = "/storage/projects/My App #1/源码"
        val path = OpenCodeClient.sessionCreatePath(directory)
        assertTrue(path.startsWith("/api/session?directory="))
        assertTrue(path.contains("My+App+%231"))
        assertTrue(path.contains("%E6%BA%90%E7%A0%81"))
        assertFalse(path.contains("#1"))

        val sessionPath = OpenCodeClient.sessionPath(OpenCodeClient.Session("ses id", directory), "message")
        assertTrue(sessionPath.startsWith("/api/session/ses%20id/message?directory="))
    }

    @Test
    fun emptyDirectoryUsesServerDefaultLocation() {
        assertEquals("/api/session", OpenCodeClient.sessionCreatePath(""))
        assertEquals("/api/session/ses_test/prompt", OpenCodeClient.sessionPath(OpenCodeClient.Session("ses_test"), "prompt"))
    }

    @Test
    fun healthReadsCurrentServerInfoEndpoint() = runBlocking {
        withServer(listOf("""{"healthy":true,"version":"informational"}""")) { baseUrl, requests ->
            assertTrue(OpenCodeClient(baseUrl).health())
            assertEquals("GET /api/info HTTP/1.1", requests.single())
        }
    }

    @Test
    fun createSessionUsesEncodedProjectDirectory() = runBlocking {
        withServer(listOf("""{"id":"ses_test_123"}""")) { baseUrl, requests ->
            val project = java.nio.file.Paths.get("/tmp/CodeAssist Demo")
            val session = OpenCodeClient(baseUrl).createSession(project, "CodeAssist task")
            assertEquals("ses_test_123", session.id)
            assertEquals(project.toAbsolutePath().normalize().toString(), session.directory)
            assertTrue(requests.single().startsWith("POST /api/session?directory=%2Ftmp%2FCodeAssist+Demo HTTP/1.1"))
        }
    }

    @Test
    fun promptQueuesWaitsAndReadsAssistantReply() = runBlocking {
        val session = OpenCodeClient.Session("ses_test_123")
        withServer(listOf(
            "{}",
            "",
            """{"items":[{"info":{"role":"assistant"},"parts":[{"type":"text","text":"OpenCode reply"}]}]}""",
        )) { baseUrl, requests ->
            val reply = OpenCodeClient(baseUrl).prompt(session, "Inspect this project", "openai", "gpt-test")
            assertEquals("OpenCode reply", reply.text)
            assertEquals("POST /api/session/ses_test_123/prompt HTTP/1.1", requests[0])
            assertEquals("POST /api/experimental/session/ses_test_123/wait HTTP/1.1", requests[1])
            assertEquals("GET /api/session/ses_test_123/message?limit=20&order=desc HTTP/1.1", requests[2])
        }
    }

    @Test
    fun abortUsesInterruptRoute() = runBlocking {
        val session = OpenCodeClient.Session("ses_test_123")
        withServer(listOf("")) { baseUrl, requests ->
            OpenCodeClient(baseUrl).abort(session)
            assertEquals("POST /api/session/ses_test_123/interrupt HTTP/1.1", requests.single())
        }
    }

    private suspend fun withServer(
        responseBodies: List<String>,
        block: suspend (String, List<String>) -> Unit,
    ) {
        val server = ServerSocket(0)
        val requests = CopyOnWriteArrayList<String>()
        val worker = thread(start = true, isDaemon = true) {
            server.use { listener ->
                repeat(responseBodies.size) { index ->
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                        requests += input.readLine().orEmpty()
                        var line = input.readLine()
                        while (!line.isNullOrEmpty()) line = input.readLine()
                        val bytes = responseBodies[index].toByteArray(StandardCharsets.UTF_8)
                        val output = socket.getOutputStream()
                        output.write(
                            ("HTTP/1.1 200 OK\\r\\n" +
                                "Content-Type: application/json\\r\\n" +
                                "Content-Length: ${bytes.size}\\r\\n" +
                                "Connection: close\\r\\n\\r\\n").toByteArray(StandardCharsets.UTF_8),
                        )
                        output.write(bytes)
                        output.flush()
                    }
                }
            }
        }
        try {
            block("http://127.0.0.1:${server.localPort}", requests)
        } finally {
            worker.join(5_000)
            server.close()
        }
    }
}
