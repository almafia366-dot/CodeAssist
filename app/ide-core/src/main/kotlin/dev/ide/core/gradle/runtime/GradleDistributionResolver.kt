package dev.ide.core.gradle.runtime

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * Selects which Gradle distribution a project should use.
 *
 * Wrapper is the default because it preserves the project's declared toolchain. A pinned version is an
 * explicit user override; a local installation is useful for offline or managed environments.
 */
sealed interface GradleDistributionSelection {
    data object Wrapper : GradleDistributionSelection
    data class Version(val value: String) : GradleDistributionSelection
    data class LocalInstallation(val directory: Path) : GradleDistributionSelection
}

enum class GradleDistributionSource {
    WRAPPER,
    PINNED_VERSION,
    LOCAL_INSTALLATION,
}

/** A validated description of a Gradle distribution. This class does not download or execute it. */
data class GradleDistribution(
    val source: GradleDistributionSource,
    val version: String?,
    val distributionUri: URI?,
    val installationDirectory: Path?,
)

class GradleDistributionException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

/**
 * Resolves a project's Gradle distribution without evaluating its build scripts.
 *
 * This is deliberately separate from Gradle execution: on Android, Gradle and the Tooling API must run in a
 * real JVM process, not inside the IDE's ART process. The resolver is safe to use from the shared IDE core
 * and is the first step in the real-Gradle integration.
 */
object GradleDistributionResolver {
    private const val WRAPPER_PROPERTIES = "gradle/wrapper/gradle-wrapper.properties"
    private const val OFFICIAL_DISTRIBUTIONS = "https://services.gradle.org/distributions/"

    private val versionPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._+\\-]*$")
    private val distributionNamePattern = Regex("(?:^|/)gradle-(.+)-(?:bin|all)\\.zip$")

    fun resolve(
        projectRoot: Path,
        selection: GradleDistributionSelection = GradleDistributionSelection.Wrapper,
    ): GradleDistribution = when (selection) {
        GradleDistributionSelection.Wrapper -> fromWrapper(projectRoot)
        is GradleDistributionSelection.Version -> fromVersion(selection.value)
        is GradleDistributionSelection.LocalInstallation -> fromLocalInstallation(selection.directory)
    }

    fun fromWrapper(projectRoot: Path): GradleDistribution {
        val propertiesFile = projectRoot.resolve(WRAPPER_PROPERTIES)
        if (!Files.isRegularFile(propertiesFile)) {
            throw GradleDistributionException(
                "Gradle Wrapper configuration was not found: $WRAPPER_PROPERTIES"
            )
        }

        val properties = Properties()
        try {
            Files.newInputStream(propertiesFile).use { properties.load(it) }
        } catch (error: Exception) {
            throw GradleDistributionException("Could not read Gradle Wrapper configuration.", error)
        }

        val rawUrl = properties.getProperty("distributionUrl")?.trim().orEmpty()
        if (rawUrl.isEmpty()) {
            throw GradleDistributionException("Gradle Wrapper has no distributionUrl.")
        }

        val uri = try {
            URI(rawUrl).normalize()
        } catch (error: Exception) {
            throw GradleDistributionException("Gradle Wrapper distributionUrl is not a valid URI.", error)
        }

        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) {
            throw GradleDistributionException(
                "Gradle Wrapper distributionUrl must be an HTTP(S) URL without embedded credentials."
            )
        }

        val match = distributionNamePattern.find(uri.path.orEmpty())
            ?: throw GradleDistributionException(
                "Could not determine the Gradle version from the Wrapper distribution filename."
            )
        val version = match.groupValues[1]
        validateVersion(version)

        return GradleDistribution(
            source = GradleDistributionSource.WRAPPER,
            version = version,
            distributionUri = uri,
            installationDirectory = null,
        )
    }

    fun fromVersion(version: String): GradleDistribution {
        validateVersion(version)
        return GradleDistribution(
            source = GradleDistributionSource.PINNED_VERSION,
            version = version,
            distributionUri = URI("${OFFICIAL_DISTRIBUTIONS}gradle-$version-bin.zip"),
            installationDirectory = null,
        )
    }

    fun fromLocalInstallation(directory: Path): GradleDistribution {
        val installation = directory.toAbsolutePath().normalize()
        if (!Files.isDirectory(installation)) {
            throw GradleDistributionException("Gradle installation directory does not exist: $installation")
        }

        val unixLauncher = installation.resolve("bin/gradle")
        val windowsLauncher = installation.resolve("bin/gradle.bat")
        if (!Files.isRegularFile(unixLauncher) && !Files.isRegularFile(windowsLauncher)) {
            throw GradleDistributionException(
                "Gradle installation does not contain bin/gradle or bin/gradle.bat: $installation"
            )
        }

        // A launcher-shaped file alone is not a Gradle installation. Require the distribution's
        // launcher JAR as well, so incomplete directories fail during discovery rather than at execution.
        val libraryDirectory = installation.resolve("lib")
        val hasGradleLauncher = Files.isDirectory(libraryDirectory) &&
            Files.newDirectoryStream(libraryDirectory, "gradle-launcher-*.jar").use { entries ->
                entries.iterator().hasNext()
            }
        if (!hasGradleLauncher) {
            throw GradleDistributionException(
                "Gradle installation is incomplete: lib/gradle-launcher-*.jar was not found in $installation"
            )
        }

        return GradleDistribution(
            source = GradleDistributionSource.LOCAL_INSTALLATION,
            version = null,
            distributionUri = null,
            installationDirectory = installation,
        )
    }

    private fun validateVersion(version: String) {
        if (!versionPattern.matches(version)) {
            throw GradleDistributionException("Invalid Gradle version: $version")
        }
    }
}
