package dev.ide.gradleworker

import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GradleWorkerServerTest {
    @Test
    fun rejectsRequestsWithoutBearerToken() {
        val port = freePort()
        val server = GradleWorkerServer(port = port, token = TOKEN, gradleExecutable = "unused")
        server.start()
        try {
            val connection = URL("http://127.0.0.1:$port/v1/health").openConnection() as HttpURLConnection
            assertEquals(401, connection.responseCode)
        } finally {
            server.close()
        }
    }

    @Test
    fun executesGradleAndReturnsBuildLogAndOutputs() {
        val directory = Files.createTempDirectory("gradle-worker-test")
        val fakeGradle = directory.resolve("fake-gradle")
        Files.writeString(fakeGradle, """#!/bin/sh
if [ "$1" = "--version" ]; then
  echo "Gradle 9.2.1"
  exit 0
fi
mkdir -p app/build/outputs/apk/debug
echo "BUILD SUCCESSFUL"
echo "apk-content" > app/build/outputs/apk/debug/app.apk
exit 0
""")
        fakeGradle.toFile().setExecutable(true)
        val port = freePort()
        val server = GradleWorkerServer(port = port, token = TOKEN, gradleExecutable = fakeGradle.toString())
        server.start()
        try {
            val connection = URL("http://127.0.0.1:$port/v1/build?gradleVersion=9.2.1&tasks=assembleDebug").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $TOKEN")
            connection.setRequestProperty("Content-Type", "application/zip")
            connection.outputStream.use { it.write(projectArchive()) }
            assertEquals(200, connection.responseCode)
            assertEquals("0", connection.getHeaderField("X-Gradle-Exit-Code"))
            val names = ZipInputStream(connection.inputStream).use { zip ->
                buildList {
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        add(entry.name)
                    }
                }
            }
            assertTrue("build.log" in names)
            assertTrue("result.properties" in names)
            assertTrue("outputs/app/apk/debug/app.apk" in names)
        } finally {
            server.close()
            Files.walk(directory).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { path -> Files.deleteIfExists(path) }
            }
        }
    }

    @Test
    fun rejectsZipSlipArchives() {
        val port = freePort()
        val server = GradleWorkerServer(port = port, token = TOKEN, gradleExecutable = "unused")
        server.start()
        try {
            val connection = URL("http://127.0.0.1:$port/v1/build?gradleVersion=9.2.1&tasks=help").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $TOKEN")
            connection.outputStream.use { it.write(zip("../escape.txt" to "nope")) }
            assertEquals(400, connection.responseCode)
        } finally {
            server.close()
        }
    }

    private fun projectArchive(): ByteArray = zip(
        "settings.gradle.kts" to "rootProject.name = \"worker-smoke\"",
        "build.gradle.kts" to "tasks.register(\"assembleDebug\") { doLast { println(\"smoke\") } }",
    )

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            entries.forEach { (name, value) ->
                out.putNextEntry(ZipEntry(name))
                out.write(value.toByteArray(StandardCharsets.UTF_8))
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    companion object {
        private const val TOKEN = "test-token-that-is-long-enough-for-worker-tests"
    }
}
