# Real Gradle runtime on Android — Phase 2 execution boundary

Status: repository inspection complete; runtime host decision is a blocking prerequisite. No Gradle distribution is executed by this phase.

## Verified current state

- `:ide-core` is a Kotlin/JVM module consumed by both `:ide-desktop` and `:ide-android`; its bytecode is packaged into the Android app and runs under ART there.
- `GradleDistributionResolver` only discovers and validates a Wrapper URL, an explicit version, or a local Gradle installation. It does not download, launch, or evaluate Gradle.
- `IdeServices.buildRunner` currently constructs `InProcessBuildRunner`, which delegates to the existing CodeAssist `BuildService`.
- `BuildBackend` already obtains a runner through the host's `buildRunnerFor` seam. The separate-process design in `build-process-isolation.md` is an ART daemon design; it isolates heap/crashes but does not provide a desktop JVM.
- The current project model's Gradle compatibility importer reads build files and derives a model. It is not Gradle execution.

These facts mean that adding Gradle Tooling API dependencies to `:ide-core` is not a valid Android implementation by itself. A dependency compiling in a JVM module does not prove that the Gradle runtime can execute under ART.

## Required execution contract

The Gradle integration must sit behind a host boundary. The shared IDE core may:
1. resolve the selected distribution;
2. construct a build request from a project root, requested tasks, environment, and cancellation token;
3. consume structured progress, log, diagnostic, and terminal-result events.

Only a host that explicitly supplies a compatible JVM execution environment may:
- provision/cache a Gradle distribution;
- start the Gradle daemon or Tooling API client;
- evaluate settings and build scripts;
- execute requested Gradle tasks.

No Gradle build script, downloaded plugin, or Gradle distribution class may be loaded into the IDE's ART process.

## Android host probe added

`KotlinAnalysisArtParityTest.recordsAndroidGradleJvmHostCapabilities` now runs in the existing API 26 nightly/manual emulator job. It records the ART runtime identity, Java runtime properties, JDK module/tool markers, and executable `java` launcher candidates. Any discovered launcher is actually invoked with `-version` under a 10-second timeout. This is intentionally a host-capability probe, not a Gradle success claim. Read the `GradleJvmHostProbe` log lines in the `android-parity-reports` artifact. The probe must run on a connected emulator/device before drawing a device-level conclusion; the ordinary JVM CI job cannot answer this question.

## Host options that must be proven before implementation

### A. Android-bundled JVM host

This preserves on-device/offline-capable builds, but is not assumed feasible. A spike must demonstrate all of the following on a real supported Android device and ABI:
- a maintained JVM runtime compatible with the target Android versions and app packaging policy;
- launching and supervising its JVM process from the app sandbox (including Android executable-file restrictions);
- the required JDK modules and native libraries for the selected Gradle versions;
- Gradle Wrapper download/cache, daemon lifecycle, cancellation, stdout/stderr and exit-code reporting;
- a minimal real Android project build using a real Android Gradle Plugin, not a mock task or a resolver-only test.

### B. Remote JVM build host

A remote service can provide a conventional JVM and run Gradle/AGP without loading them into ART. Before choosing it, define authenticated TLS transport, project upload/synchronization, secrets handling, cancellation, artifact return, isolation between users, and offline behavior. This is a product/architecture choice, not a transparent implementation detail.

### C. Desktop JVM only

The desktop launcher already runs on a JVM and can host a real Gradle Tooling API integration independently. This can validate the Gradle execution contract and project/task mapping, but it does not satisfy real Gradle builds on Android.

## Recommended sequence

1. Keep the existing native CodeAssist build path as the default and regression baseline.
2. Add a narrow host-neutral Gradle execution API only after selecting the host contract; do not make `:ide-core` depend on Android-only process APIs or assume ART is a JVM.
3. Prove the smallest real Gradle invocation on the selected host, first with a plain JVM project, then with an Android Gradle Plugin project.
4. Add cancellation, progress, diagnostics, output/artifact handling, Wrapper caching and failure recovery.
5. Connect the proven adapter to the Gradle-compatible project flow and expose an explicit build-system choice. Never silently route a project to an executor that cannot run its build scripts.
6. Keep the existing native build path available and run its regression suites unchanged.

## Acceptance gates

- **Resolver gate:** existing `GradleDistributionResolverTest` passes.
- **Host gate:** a real supported host launches a JVM and reports its version and required modules.
- **Gradle gate:** a real Gradle distribution executes a real task; logs, exit status and cancellation are verified.
- **Android plugin gate:** a minimal Android application is assembled with a real AGP and produces a valid APK.
- **IDE integration gate:** the same project can be built through the IDE adapter without regressing native builds.

Until the host gate is demonstrated, the correct status is “distribution resolution implemented; Gradle execution not yet implemented.” A successful CI run of resolver tests must not be reported as a successful Gradle build.
