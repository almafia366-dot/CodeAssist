package dev.ide.gradleworker

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Authenticated HTTP boundary around a conventional host Gradle installation.
 * Build scripts are arbitrary executable code, so this service binds to loopback by default.
 */
class GradleWorkerServer(
    host: String = "127.0.0.1",
    port: Int = 8787,
    private val token: String,
    private val gradleExecutable: String = "gradle",
    private val maxUploadBytes: Long = 50L * 1024 * 1024,
    private val maxResponseBytes: Long = 100L * 1024 * 1024,
    private val buildTimeoutSeconds: Long = 15 * 60,
) : AutoCloseable {
    private val executor: ExecutorService = Executors.newFixedThreadPool(2)
    private val server = HttpServer.create(InetSocketAddress(host, port), 0).apply {
        executor = this@GradleWorkerServer.executor
        createContext("/") { exchange -> handle(exchange) }
    }

    val address: InetSocketAddress get() = server.address

    init {
        require(token.length >= 32) { "GRADLE_WORKER_TOKEN must contain at least 32 characters." }
        require(maxUploadBytes > 0 && maxResponseBytes > 0 && buildTimeoutSeconds > 0)
        require(address.address.isLoopbackAddress || System.getenv("GRADLE_WORKER_ALLOW_REMOTE") == "true") {
            "Non-loopback binding is disabled. Public deployment requires an isolated sandbox."
        }
    }

    fun start() = server.start()

    override fun close() {
        server.stop(1)
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            if (!authorized(exchange)) {
                respond(exchange, 401, "Unauthorized")
                return
            }
            when {
                exchange.requestURI.path == "/v1/health" && exchange.requestMethod == "GET" -> {
                    val body = """{"status":"ok","javaVersion":"${jsonEscape(System.getProperty("java.version"))}","runtime":"${jsonEscape(System.getProperty("java.vm.name"))}"}"""
                    respond(exchange, 200, body, "application/json; charset=utf-8")
                }
                exchange.requestURI.path == "/v1/build" && exchange.requestMethod == "POST" -> runBuild(exchange)
                else -> respond(exchange, 404, "Not found")
            }
        } catch (error: Throwable) {
            runCatching { respond(exchange, 400, error.message ?: "Worker failure") }
        } finally {
            exchange.close()
        }
    }

    private fun authorized(exchange: HttpExchange): Boolean {
        val supplied = exchange.requestHeaders.getFirst("Authorization") ?: return false
        return MessageDigest.isEqual(
            supplied.toByteArray(StandardCharsets.UTF_8),
            "Bearer $token".toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun runBuild(exchange: HttpExchange) {
        val query = parseQuery(exchange.requestURI.rawQuery.orEmpty())
        val requestedVersion = query["gradleVersion"]
            ?: throw IllegalArgumentException("Missing gradleVersion query parameter.")
        require(requestedVersion.matches(Regex("[0-9][A-Za-z0-9.+-]{0,31}"))) { "Invalid Gradle version." }
        val tasks = (query["tasks"] ?: "help").split(',').map(String::trim).filter(String::isNotEmpty)
        require(tasks.isNotEmpty() && tasks.size <= 32) { "Provide between 1 and 32 Gradle tasks." }
        require(tasks.all { it.matches(Regex("[A-Za-z0-9:_-]{1,160}")) }) { "Invalid Gradle task name." }

        val archive = readBounded(exchange, maxUploadBytes)
        require(archive.isNotEmpty()) { "Project archive is empty." }
        val workspace = Files.createTempDirectory("codeassist-gradle-worker-")
        try {
            val projectRoot = extractProject(archive, workspace)
            val versionLog = workspace.resolve("version.log")
            val (versionExit, versionOutput) = runProcess(
                listOf(gradleExecutable, "--version"), projectRoot, versionLog, 60
            )
            require(versionExit == 0) { "Could not query the configured Gradle executable: $versionOutput" }
            require(Regex("Gradle\\s+$requestedVersion(?:\\s|$)").containsMatchIn(versionOutput)) {
                "Worker Gradle version does not match requested version $requestedVersion."
            }

            val logFile = workspace.resolve("build.log")
            val command = listOf(gradleExecutable, "--no-daemon", "--console=plain", "--stacktrace") + tasks
            val (exitCode, _) = runProcess(command, projectRoot, logFile, buildTimeoutSeconds)
            val bundle = createResultBundle(projectRoot, logFile, requestedVersion, tasks, exitCode)
            require(bundle.size.toLong() <= maxResponseBytes) { "Build result exceeds the configured response limit." }
            exchange.responseHeaders.set("Content-Type", "application/zip")
            exchange.responseHeaders.set("Content-Disposition", "attachment; filename=gradle-build-result.zip")
            exchange.responseHeaders.set("X-Gradle-Exit-Code", exitCode.toString())
            exchange.sendResponseHeaders(200, bundle.size.toLong())
            exchange.responseBody.use { it.write(bundle) }
        } finally {
            deleteTree(workspace)
        }
    }

    private fun runProcess(command: List<String>, directory: Path, logFile: Path, timeoutSeconds: Long): Pair<Int, String> {
        val builder = ProcessBuilder(command).directory(directory.toFile())
            .redirectErrorStream(true).redirectOutput(logFile.toFile())
        val environment = builder.environment()
        val path = environment["PATH"]
        val inherited = listOf(
            "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"
        ).mapNotNull { name -> environment[name]?.let { name to it } }.toMap()
        environment.clear()
        if (path != null) environment["PATH"] = path
        environment.putAll(inherited)
        environment["HOME"] = directory.toString()
        environment["GRADLE_USER_HOME"] = directory.resolve(".gradle-home").toString()
        val process = builder.start()
        if (!process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
            process.toHandle().descendants().forEach { child -> child.destroyForcibly() }
            process.destroy()
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
            throw IOException("Gradle exceeded the ${timeoutSeconds}s worker timeout.")
        }
        return process.exitValue() to if (Files.exists(logFile)) String(Files.readAllBytes(logFile), StandardCharsets.UTF_8) else ""
    }

    private fun extractProject(archive: ByteArray, destination: Path): Path {
        val root = destination.toAbsolutePath().normalize()
        var extractedBytes = 0L
        var entryCount = 0
        ZipInputStream(archive.inputStream()).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                entryCount++
                require(entryCount <= 100_000) { "Archive contains too many entries." }
                val target = root.resolve(item.name).normalize()
                require(target.startsWith(root) && target != root) { "Archive contains an unsafe path." }
                if (item.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.newOutputStream(target).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            total += count
                            extractedBytes += count
                            require(total <= maxUploadBytes && extractedBytes <= maxUploadBytes) {
                                "Expanded project archive exceeds the upload limit."
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        if (Files.isRegularFile(root.resolve("settings.gradle")) || Files.isRegularFile(root.resolve("settings.gradle.kts"))) {
            return root
        }
        val children = Files.list(root).use { stream ->
            stream.filter { path -> Files.isDirectory(path) }
                .filter { path ->
                    Files.isRegularFile(path.resolve("settings.gradle")) ||
                        Files.isRegularFile(path.resolve("settings.gradle.kts"))
                }.toList()
        }
        require(children.size == 1) { "Archive must contain one project root with settings.gradle or settings.gradle.kts." }
        return children.single()
    }

    private fun createResultBundle(
        projectRoot: Path,
        logFile: Path,
        version: String,
        tasks: List<String>,
        exitCode: Int,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            var bundledBytes = 0L
            fun addFile(file: Path, name: String) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return
                bundledBytes += Files.size(file)
                require(bundledBytes <= maxResponseBytes) { "Build outputs exceed the configured response limit." }
                zip.putNextEntry(ZipEntry(name))
                Files.newInputStream(file).use { it.copyTo(zip) }
                zip.closeEntry()
            }
            addFile(logFile, "build.log")
            val result = "gradleVersion=$version\nexitCode=$exitCode\ntasks=${tasks.joinToString(",")}\n"
            zip.putNextEntry(ZipEntry("result.properties"))
            zip.write(result.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
            findBuildOutputDirectories(projectRoot).forEach { outputs ->
                val moduleRoot = outputs.parent.parent
                val modulePrefix = projectRoot.relativize(moduleRoot).toString()
                    .replace('\\', '/')
                    .let { if (it.isEmpty()) "" else "$it/" }
                Files.walk(outputs).use { outputPaths ->
                    outputPaths.filter { path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) }
                        .forEach { file ->
                            val relative = outputs.relativize(file).toString().replace('\\', '/')
                            addFile(file, "outputs/$modulePrefix$relative")
                        }
                }
            }
        }
        return bytes.toByteArray()
    }

    private fun findBuildOutputDirectories(projectRoot: Path): List<Path> {
        val result = ArrayList<Path>()
        Files.walkFileTree(projectRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = dir.fileName?.toString()
                if (dir != projectRoot && (name == ".git" || name == ".gradle" || name == ".gradle-home")) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                if (dir != projectRoot && name == "build") {
                    val outputs = dir.resolve("outputs")
                    if (Files.isDirectory(outputs, LinkOption.NOFOLLOW_LINKS)) result.add(outputs)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }
        })
        return result
    }

    private fun readBounded(exchange: HttpExchange, limit: Long): ByteArray {
        val declared = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        require(declared == null || declared <= limit) { "Project archive exceeds the upload limit." }
        val output = ByteArrayOutputStream()
        exchange.requestBody.use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit) { "Project archive exceeds the upload limit." }
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private fun parseQuery(raw: String): Map<String, String> =
        raw.split('&').filter(String::isNotBlank).associate { part ->
            val pair = part.split('=', limit = 2)
            java.net.URLDecoder.decode(pair[0], StandardCharsets.UTF_8) to
                java.net.URLDecoder.decode(pair.getOrElse(1) { "" }, StandardCharsets.UTF_8)
        }

    private fun respond(exchange: HttpExchange, status: Int, message: String, contentType: String = "text/plain; charset=utf-8") {
        val body = message.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { item -> runCatching { Files.deleteIfExists(item) } }
        }
    }

    private fun jsonEscape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
}
