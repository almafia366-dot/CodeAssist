package dev.ide.core.gradle.runtime

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class GradleDistributionResolverTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun readsTheVersionAndUrlFromTheProjectWrapper() {
        val properties = tempDir.resolve("gradle/wrapper/gradle-wrapper.properties")
        Files.createDirectories(properties.parent)
        Files.writeString(
            properties,
            """
            distributionBase=GRADLE_USER_HOME
            distributionPath=wrapper/dists
            distributionUrl=https\://services.gradle.org/distributions/gradle-8.10.2-bin.zip
            zipStoreBase=GRADLE_USER_HOME
            zipStorePath=wrapper/dists
            """.trimIndent()
        )

        val result = GradleDistributionResolver.resolve(tempDir)

        assertEquals(GradleDistributionSource.WRAPPER, result.source)
        assertEquals("8.10.2", result.version)
        assertEquals(
            "https://services.gradle.org/distributions/gradle-8.10.2-bin.zip",
            result.distributionUri.toString()
        )
        assertNull(result.installationDirectory)
    }

    @Test
    fun acceptsAWrapperHostedOnACustomHttpsMirror() {
        val properties = tempDir.resolve("gradle/wrapper/gradle-wrapper.properties")
        Files.createDirectories(properties.parent)
        Files.writeString(
            properties,
            "distributionUrl=https\\://mirror.example.org/gradle/gradle-9.0-rc-2-all.zip"
        )

        val result = GradleDistributionResolver.fromWrapper(tempDir)

        assertEquals("9.0-rc-2", result.version)
        assertEquals("mirror.example.org", result.distributionUri?.host)
    }

    @Test
    fun rejectsWrapperUrlsWithEmbeddedCredentials() {
        val properties = tempDir.resolve("gradle/wrapper/gradle-wrapper.properties")
        Files.createDirectories(properties.parent)
        Files.writeString(
            properties,
            "distributionUrl=https\\://user:secret@example.org/gradle-8.8-bin.zip"
        )

        assertFailsWith<GradleDistributionException> {
            GradleDistributionResolver.fromWrapper(tempDir)
        }
    }

    @Test
    fun resolvesAnExplicitVersionToTheOfficialDistribution() {
        val result = GradleDistributionResolver.fromVersion("9.1.0")

        assertEquals(GradleDistributionSource.PINNED_VERSION, result.source)
        assertEquals("9.1.0", result.version)
        assertEquals(
            "https://services.gradle.org/distributions/gradle-9.1.0-bin.zip",
            result.distributionUri.toString()
        )
    }

    @Test
    fun rejectsUnsafeVersionStrings() {
        assertFailsWith<GradleDistributionException> {
            GradleDistributionResolver.fromVersion("../latest")
        }
    }

    @Test
    fun validatesALocalGradleInstallation() {
        val installation = tempDir.resolve("gradle-8.8")
        val launcher = installation.resolve("bin/gradle")
        Files.createDirectories(launcher.parent)
        Files.writeString(launcher, "#!/bin/sh\n")
        val gradleLibrary = installation.resolve("lib")
        Files.createDirectories(gradleLibrary)
        Files.writeString(gradleLibrary.resolve("gradle-launcher-8.8.jar"), "fixture")

        val result = GradleDistributionResolver.fromLocalInstallation(installation)

        assertEquals(GradleDistributionSource.LOCAL_INSTALLATION, result.source)
        assertEquals(installation.toAbsolutePath().normalize(), result.installationDirectory)
        assertNull(result.distributionUri)
    }

    @Test
    fun rejectsLocalDirectoriesWithoutAGradleLauncher() {
        val empty = Files.createDirectories(tempDir.resolve("empty-gradle"))

        assertFailsWith<GradleDistributionException> {
            GradleDistributionResolver.fromLocalInstallation(empty)
        }
    }

    @Test
    fun rejectsLauncherOnlyDirectoriesThatAreNotCompleteGradleDistributions() {
        val installation = tempDir.resolve("incomplete-gradle")
        val launcher = installation.resolve("bin/gradle")
        Files.createDirectories(launcher.parent)
        Files.writeString(launcher, "#!/bin/sh\\n")

        assertFailsWith<GradleDistributionException> {
            GradleDistributionResolver.fromLocalInstallation(installation)
        }
    }
}
