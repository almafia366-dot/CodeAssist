package dev.ide.gradleworker

fun main() {
    val token = System.getenv("GRADLE_WORKER_TOKEN")
        ?: error("Set GRADLE_WORKER_TOKEN to a random secret of at least 32 characters.")
    val host = System.getenv("GRADLE_WORKER_HOST") ?: "127.0.0.1"
    val port = System.getenv("GRADLE_WORKER_PORT")?.toIntOrNull() ?: 8787
    val executable = System.getenv("GRADLE_EXECUTABLE") ?: "gradle"
    val server = GradleWorkerServer(host = host, port = port, token = token, gradleExecutable = executable)
    Runtime.getRuntime().addShutdownHook(Thread { server.close() })
    server.start()
    println("Gradle worker listening on ${server.address}.")
    Thread.currentThread().join()
}
