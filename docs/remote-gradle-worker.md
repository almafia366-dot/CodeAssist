# Remote Gradle worker — first implementation slice

Status: standalone JVM worker protocol and host process implemented. Android IDE routing and production deployment remain gated.

## Boundary

The Android app remains an ART client. A separate conventional JVM host runs Gradle and AGP. The standalone `:gradle-worker` module exposes:

- `GET /v1/health` — authenticated JVM/runtime health.
- `POST /v1/build?gradleVersion=9.5.1&tasks=assembleDebug` — upload a ZIP project workspace and receive a ZIP result containing `build.log`, `result.properties`, and files produced under `build/outputs`.

Requests use `Authorization: Bearer <token>`. The worker validates the configured Gradle version before running the requested task list. Uploads and returned bundles are size-limited; archive paths are normalized and Zip Slip entries are rejected; each request gets a fresh temporary workspace and Gradle user home; process execution has a hard timeout; the worker does not inherit arbitrary environment variables. Only `PATH`, `JAVA_HOME`, and explicitly configured Android SDK/NDK path variables are forwarded, so an Android worker must provision its SDK and set `ANDROID_HOME` or `ANDROID_SDK_ROOT`.

## Running locally

Build with `./gradlew :gradle-worker:installDist`, then set `GRADLE_WORKER_TOKEN` to a random secret of at least 32 characters. `GRADLE_EXECUTABLE` selects the host Gradle executable (defaults to `gradle`); `GRADLE_WORKER_HOST` and `GRADLE_WORKER_PORT` default to `127.0.0.1` and `8787`. Run the generated launcher under `build-system/gradle-worker/build/install/gradle-worker/bin`.

## Security status — do not expose this first slice publicly

A Gradle build script and its plugins are arbitrary code. This first worker is a protocol/host proof, **not a multi-tenant production service**. It binds to loopback by default and refuses a non-loopback bind unless `GRADLE_WORKER_ALLOW_REMOTE=true` is explicitly set. That flag is not a security control: do not set it on an internet-facing host.

Before public deployment, place every build in a disposable container/VM with CPU, memory, disk, process, and wall-clock limits; deny metadata/private-network access; use TLS at ingress; store per-user credentials outside build environments; enforce quotas and project ownership; and delete the sandbox after artifact delivery. Never pass signing keys, repository passwords, or other secrets into a build process until scoped secret injection is reviewed.

## Remaining integration gates

1. Android client transport: upload/synchronize project snapshots, poll/cancel, download artifacts, and report progress.
2. Build-system selection: explicit Gradle build choice; preserve CodeAssist native builds as default.
3. Containerized worker: one disposable sandbox per request and non-root execution.
4. Real integration: run a real Gradle distribution against a real Android Gradle Plugin project and verify a valid APK.
5. Lifecycle: async job IDs, progress stream, cancellation, resumable artifact downloads, and quotas.

The current endpoint is synchronous and intentionally narrow. It does not silently replace the existing `BuildRunner` or the CodeAssist native build engine.
