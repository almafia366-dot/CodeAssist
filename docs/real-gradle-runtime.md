# Real Gradle runtime integration

## Goal

Run the Gradle distribution declared by a project's Wrapper (or an explicit user-selected distribution), rather
than treating Gradle build files as a static project description and building with CodeAssist's native task
engine. The existing native engine remains available for native CodeAssist projects.

## Findings from the source audit

- `:ide-core` currently imports Gradle projects through `GradleProjectImporter` and `GradleImport`. The latter
  is explicitly a tolerant, non-evaluating reader; it cannot execute plugins, settings logic, convention plugins,
  or custom tasks.
- `:build-api` documents that its BuildSystem SPI and TaskGraph mirror parts of Gradle's model but do not host
  Gradle.
- `:ide-core` already exposes a swappable `BuildRunner` seam. On Android, `:ide-android` already has a separate
  `:build` process for isolating native builds, but that process is still an Android/ART process.
- AndroidIDE's Gradle integration uses a foreground service, a separate Java process for its Tooling API server,
  a client/server protocol, and project initialization parameters that select Wrapper, a version, or a local
  installation. The important reusable design is the process boundary and lifecycle, not AndroidIDE's pinned
  Gradle version.

## Non-negotiable runtime boundary

Gradle and the Gradle Tooling API require a JVM. They must not be loaded into the Android app's ART process or
the existing ART-only build daemon. Android execution therefore needs a separately provisioned Java runtime and
a child JVM process hosting the Tooling API client/server. Desktop can host the Tooling API in a JVM process.
The UI and shared core should communicate with that runtime through a narrow, cancellable protocol.

## Phases

### Phase 1 — distribution discovery (this change)

- Parse `gradle/wrapper/gradle-wrapper.properties` and resolve its distribution URL/version.
- Support explicit pinned Gradle versions and validated local installations as selection models.
- Keep resolution side-effect-free: no download, no execution, no build-file evaluation.

### Phase 2 — runtime host

- Add a JVM-only Gradle Tooling API host module/process. Do not add Tooling API classes to `:ide-core` or the
  Android app's ART classpath.
- Android: provision/locate a compatible Java runtime, launch the host with a bounded heap, and supervise its
  lifecycle independently from the ART build daemon.
- Desktop: launch the same host using the desktop JVM.

### Phase 3 — project connection and synchronization

- Connect using the selected distribution (Wrapper by default).
- Stream initialization, model, task, progress, output, diagnostics, cancellation, and failure events.
- Import the evaluated Gradle model; retain the current static importer only as a fast/offline fallback.
- Do not run arbitrary Gradle tasks during project open without explicit user action.

### Phase 4 — build dispatch

- Route Gradle-owned projects to the real Gradle runtime for task listing, assemble, test, clean, and custom tasks.
- Keep CodeAssist-native projects on the existing native build engine.
- Preserve the current BuildRunner UI contract and process-isolation guarantees.

### Phase 5 — compatibility and verification

- Test Wrapper versions independently from the IDE's own build Gradle.
- Validate Gradle/JDK/AGP compatibility before execution and report actionable errors.
- Test cancellation, process death/restart, offline caches, custom plugin repositories, multi-module builds,
  Groovy/Kotlin DSL, version catalogs, and custom build logic.

## Current implementation boundary

Phase 1 adds a pure Kotlin resolver and tests. It does **not** claim that Gradle can already be executed or
synchronized. Runtime execution must wait for Phase 2 because the Android Java-runtime/Tooling API process is a
separate prerequisite, not a dependency that can safely be hidden inside the existing Android process.
