package io.sentry.integration.uploadSourceBundle

import io.sentry.SentryCliProvider
import io.sentry.integration.installMavenWrapper
import org.apache.maven.it.VerificationException
import org.apache.maven.it.Verifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URL
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties
import java.util.zip.GZIPInputStream
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UploadSourceBundleTestIT {
    @TempDir()
    lateinit var file: File

    fun getPOM(
        baseDir: File,
        skipPlugin: Boolean = false,
        skipSourceBundle: Boolean = false,
        ignoreSourceBundleUploadFailure: Boolean = false,
        reproducibleBundleId: Boolean = false,
        sentryCliPath: String? = null,
        extraSourceRoots: List<String> = listOf(),
        extraSourceContextDirs: List<String> = emptyList(),
        sentryUrl: String? = null,
        authToken: String = "&lt;token&gt;",
        skipTelemetry: Boolean = true,
    ): String {
        val pomContent =
            basePom(
                skipPlugin,
                skipSourceBundle,
                ignoreSourceBundleUploadFailure,
                reproducibleBundleId,
                sentryCliPath,
                extraSourceRoots,
                extraSourceContextDirs,
                sentryUrl,
                authToken,
                skipTelemetry,
            )

        Files.write(Path("${baseDir.absolutePath}/pom.xml"), pomContent.toByteArray(), StandardOpenOption.CREATE)

        return baseDir.absolutePath
    }

    @Test
    fun `does not fail build when upload fails and ignoreSourceBundleUploadFailure is true`() {
        val baseDir = setupProject()
        val path = getPOM(baseDir, ignoreSourceBundleUploadFailure = true, sentryUrl = "http://unknown")
        val verifier = Verifier(path)
        verifier.isAutoclean = false

        verifier.executeGoal("install")
        verifier.verifyTextInLog("Source bundle upload failed, ignored by configuration")
        verifier.resetStreams()
    }

    @Test
    fun `fails build when upload fails and ignoreSourceBundleUploadFailure is false`() {
        val baseDir = setupProject()
        val path = getPOM(baseDir, sentryUrl = "http://unknown")
        val verifier = Verifier(path)
        verifier.isAutoclean = false

        assertFailsWith<VerificationException> {
            verifier.executeGoal("install")
        }

        verifier.verifyTextInLog("Failed to get chunk upload options: Network error")
        verifier.verifyTextInLog("Unable to reach Sentry at http://unknown")
    }

    @Test
    @Throws(VerificationException::class, IOException::class)
    fun `uploads source bundle`() {
        val baseDir = setupProject()
        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        verifier.verifyTextInLog("Collected sources from 1 source directories")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    @Throws(VerificationException::class, IOException::class)
    fun `uploads source bundle when project path contains whitespaces`() {
        val baseDir = setupProject(baseDir = "base with spaces")
        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        verifier.verifyTextInLog("Collected sources from 1 source directories")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    @Throws(VerificationException::class, IOException::class)
    fun `uploads source bundle when project path and cli path contain whitespaces`() {
        val cliPath = sentryCliPath()
        val baseDir = setupProject(baseDir = "base with spaces")
        val cliPathWithSpaces = Files.copy(Path(cliPath), Path(baseDir.absolutePath, "sentry"))
        cliPathWithSpaces.toFile().setExecutable(true)

        val path = getPOM(baseDir, sentryCliPath = cliPathWithSpaces.absolutePathString())

        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        verifier.verifyTextInLog("Collected sources from 1 source directories")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Project path contains ';', the Java classpath separator on Windows, which breaks mvnw.cmd before the plugin runs",
    )
    fun `passes arguments to sentry-cli without shell interpretation`() {
        // The project path ends up in the --output and source directory arguments. The auth token is
        // passed via the environment, so it cannot be used to exercise argument passing.
        val baseDir = setupProject(baseDir = "base;touch injected-command-ran;#")
        val marker = File(baseDir, "injected-command-ran")
        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        assertFalse(marker.exists(), "Shell metacharacters in arguments must not be interpreted")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Uses a POSIX shell wrapper around sentry-cli")
    fun `passes auth token to sentry-cli via environment without exposing it in argv or build output`() {
        val authToken = "test-auth-token-not-in-argv"
        val cliPath = sentryCliPath()
        val baseDir = setupProject()
        val argsFile = File(file, "cli-args.txt")
        val envFile = File(file, "cli-env.txt")
        val wrapper = File(file, "sentry-cli-wrapper")
        wrapper.writeText(
            """
            |#!/bin/sh
            |printf '%s\n' "${'$'}@" >> '${argsFile.absolutePath}'
            |printf '%s\n' "${'$'}SENTRY_AUTH_TOKEN" >> '${envFile.absolutePath}'
            |exec '$cliPath' "${'$'}@"
            """.trimMargin(),
        )
        wrapper.setExecutable(true)

        val path = getPOM(baseDir, sentryCliPath = wrapper.absolutePath, authToken = authToken)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))
        assertFalse(argsFile.readText().contains(authToken), "Auth token must not be passed as a CLI argument")
        val envTokens = envFile.readLines()
        assertEquals(2, envTokens.size, "Expected one bundle and one upload invocation")
        assertTrue(envTokens.all { it == authToken }, "Auth token must be passed via SENTRY_AUTH_TOKEN")
        val filesContainingToken =
            File(baseDir, "target")
                .walk()
                .filter { it.isFile && it.readBytes().toString(Charsets.ISO_8859_1).contains(authToken) }
                .toList()
        assertTrue(filesContainingToken.isEmpty(), "Auth token must not be written to build output: $filesContainingToken")

        verifier.resetStreams()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Uses a POSIX shell script as the Sentry CLI")
    fun `telemetry runs the configured CLI instead of resolving one`() {
        val baseDir = setupProject()
        val argsFile = File(file, "cli-args.txt")
        val cli = File(file, "sentry")
        cli.writeText(
            """
            |#!/bin/sh
            |printf '%s\n' "${'$'}*" >> '${argsFile.absolutePath}'
            |printf '%s\n' '{"config": {"url": "http://127.0.0.1:8000", "org": null}}'
            """.trimMargin(),
        )
        cli.setExecutable(true)

        val path = getPOM(baseDir, skipSourceBundle = true, skipTelemetry = false, sentryCliPath = cli.absolutePath)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("validate")

        verifier.verifyTextInLog("Sentry telemetry has been disabled because this build is running against a self hosted instance.")
        assertEquals(listOf("info --config-status-json"), argsFile.readLines())

        verifier.resetStreams()
    }

    @Test
    fun `does not fail build when base directory is empty`() {
        val cliPath = sentryCliPath()
        val baseDir = setupEmptyProject()

        val path = getPOM(baseDir, sentryCliPath = cliPath)

        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyTextInLog("Collected sources from 0 source directories")
    }

    @Test
    fun `uploads source bundle with multiple source roots`() {
        val roots = listOf("src/main/java", "src/main/kotlin", "src/main/groovy")
        val baseDir = setupProject(subdirectories = roots)
        val path = getPOM(baseDir, extraSourceRoots = roots)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        verifier.verifyTextInLog("Collected sources from 3 source directories")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    fun `uploads source bundle with single source root and extra source dirs`() {
        val roots = listOf("src/main/java")
        val extraDirs = listOf("src/main/extra1", "src/main/extra2")
        val baseDir = setupProject(subdirectories = roots + extraDirs)
        val path = getPOM(baseDir, extraSourceContextDirs = extraDirs)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        verifier.verifyTextInLog("Collected sources from 3 source directories")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    fun `uploads source bundle with multiple source roots and extra source dirs`() {
        val roots = listOf("src/main/java", "src/main/kotlin")
        val extraDirs = listOf("src/main/extra1", "src/main/extra2")
        val baseDir = setupProject(subdirectories = roots + extraDirs)
        val path = getPOM(baseDir, extraSourceRoots = roots, extraSourceContextDirs = extraDirs)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")

        verifier.verifyErrorFreeLog()
        verifier.verifyTextInLog("Collected sources from 4 source directories")
        val output = verifier.loadLines(verifier.logFileName, Charset.defaultCharset().name()).joinToString("\n")
        assertTrue(bundleUploadedSuccessfully(baseDir, output))

        verifier.resetStreams()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Creating symbolic links requires elevated privileges on Windows")
    fun `does not follow symbolic links inside source directories`() {
        val baseDir = setupProject()
        val outsideDir = File(file, "outside")
        val outsideSubDir = File(outsideDir, "dir")
        assertTrue(outsideSubDir.mkdirs())
        val outsideFile = File(outsideDir, "secret.properties")
        outsideFile.writeText("SECRET")
        File(outsideSubDir, "Hidden.txt").writeText("SECRET")

        val sourceDir = File(baseDir, "src/main/java")
        Files.createSymbolicLink(File(sourceDir, "leaked.properties").toPath(), outsideFile.toPath())
        Files.createSymbolicLink(File(sourceDir, "linked-dir").toPath(), outsideSubDir.toPath())

        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")
        verifier.verifyErrorFreeLog()

        val collectedSources = File(baseDir, "target/sentry/collected-sources")
        assertTrue(File(collectedSources, "Main0.java").isFile, "Regular source files must still be collected")
        assertFalse(File(collectedSources, "leaked.properties").exists(), "Symlinked files must not be collected")
        assertFalse(File(collectedSources, "linked-dir").exists(), "Symlinked directories must not be collected")

        verifier.resetStreams()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Creating symbolic links requires elevated privileges on Windows")
    fun `does not follow a source directory that is a symbolic link`() {
        val baseDir = setupEmptyProject()
        val outsideDir = File(file, "outside")
        assertTrue(outsideDir.mkdirs())
        File(outsideDir, "secret.properties").writeText("SECRET")
        assertTrue(File(baseDir, "src/main").mkdirs())
        Files.createSymbolicLink(File(baseDir, "src/main/java").toPath(), outsideDir.toPath())

        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")
        verifier.verifyErrorFreeLog()

        assertFalse(
            File(baseDir, "target/sentry/collected-sources/secret.properties").exists(),
            "Files behind a symlinked source directory must not be collected",
        )

        verifier.resetStreams()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Creating symbolic links requires elevated privileges on Windows")
    fun `does not follow a symbolic link above a source directory`() {
        val baseDir = setupEmptyProject()
        val outsideDir = File(file, "outside")
        assertTrue(File(outsideDir, "main/java").mkdirs())
        File(outsideDir, "main/java/secret.properties").writeText("SECRET")
        Files.createSymbolicLink(File(baseDir, "src").toPath(), outsideDir.toPath())

        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")
        verifier.verifyErrorFreeLog()

        assertFalse(
            File(baseDir, "target/sentry/collected-sources/secret.properties").exists(),
            "Files behind a symlinked parent of a source directory must not be collected",
        )

        verifier.resetStreams()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `does not follow junctions`() {
        val baseDir = setupProject()
        val outsideDir = File(file, "outside")
        assertTrue(File(outsideDir, "nested").mkdirs())
        File(outsideDir, "nested/secret.properties").writeText("SECRET")
        assertTrue(File(outsideDir, "parent/java").mkdirs())
        File(outsideDir, "parent/java/parent-secret.properties").writeText("SECRET")
        createJunction(File(baseDir, "src/main/java/junction-dir"), File(outsideDir, "nested"))
        createJunction(File(baseDir, "linked-parent"), File(outsideDir, "parent"))

        val path = getPOM(baseDir, extraSourceContextDirs = listOf("linked-parent/java"))
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")
        verifier.verifyErrorFreeLog()

        val collectedSources = File(baseDir, "target/sentry/collected-sources")
        assertTrue(File(collectedSources, "Main0.java").isFile, "Regular source files must still be collected")
        assertFalse(File(collectedSources, "junction-dir").exists(), "Junctions inside a source directory must not be followed")
        assertFalse(
            File(collectedSources, "parent-secret.properties").exists(),
            "Junctions above a source directory must not be followed",
        )

        verifier.resetStreams()
    }

    private fun createJunction(
        link: File,
        target: File,
    ) {
        val process =
            ProcessBuilder("cmd", "/c", "mklink", "/J", link.absolutePath, target.absolutePath)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "mklink /J failed: $output")
    }

    /** The CLI that the plugin resolves for this host, fetched once from Maven Central. */
    private fun sentryCliPath(): String {
        val properties = Properties()
        SentryCliProvider::class.java.getResourceAsStream("/sentry-cli.properties")!!.use { properties.load(it) }
        val version = properties.getProperty("version")
        val classifier = SentryCliProvider.getClassifier()!!
        val suffix = if (classifier.startsWith("windows")) ".exe" else ""
        val cli = File("target/it-sentry-cli/sentry-$version-$classifier$suffix")
        if (!cli.isFile) {
            cli.parentFile.mkdirs()
            val url = URL("https://repo1.maven.org/maven2/io/sentry/sentry-cli/$version/sentry-cli-$version-$classifier.gz")
            val download = File(cli.path + ".tmp")
            GZIPInputStream(url.openStream()).use { Files.copy(it, download.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            download.setExecutable(true)
            Files.move(download.toPath(), cli.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        return cli.absolutePath
    }

    private fun setupEmptyProject(): File = setupProject(subdirectories = emptyList())

    private fun setupCopyConflictProject(baseDir: String): File {
        val projectDir = setupProject(baseDir)
        val conflictingDirectory = File(projectDir, "src/main/java/conflict")
        assertTrue(conflictingDirectory.mkdirs())
        assertTrue(File(conflictingDirectory, "Child.java").createNewFile())

        val additionalSourceDir = File(projectDir, "src/main/extra")
        assertTrue(additionalSourceDir.mkdirs())
        File(additionalSourceDir, "conflict").writeText("conflicting file")

        return projectDir
    }

    private fun setupProject(
        baseDir: String = "base",
        subdirectories: List<String> = listOf("src/main/java"),
    ): File {
        val baseDir = File(file, baseDir)
        baseDir.mkdirs()

        val createdDirs: MutableList<Boolean> = mutableListOf()
        val createdFiles: MutableList<Boolean> = mutableListOf()
        var i = 0; // need to create different files otherwise they will override each other in bundle as they have the same relative path
        for (subdirectory in subdirectories) {
            val dir = File(baseDir.resolve(subdirectory).absolutePath)
            createdDirs.add(dir.mkdirs())
            val file = File(dir, "Main${i++}.java")
            createdFiles.add(file.createNewFile())
        }

        assertTrue(createdDirs.all { it }, "Error creating dirs")
        assertTrue(createdFiles.all { it }, "Error creating files")

        installMavenWrapper(baseDir, "3.8.6")

        return baseDir
    }

    private fun bundleUploadedSuccessfully(
        baseDir: File,
        cliOutput: String,
    ): Boolean {
        val bundleId = getBundleIdFromProperties(baseDir.absolutePath)
        val uploadedId = getUploadedBundleIdFromLog(cliOutput)
        assertEquals(bundleId, uploadedId, "Bundle ID from properties file should match the one from the log")
        return bundleId.equals(uploadedId)
    }

    private fun getUploadedBundleIdFromLog(output: String): String? {
        val uploadedIdRegex = """(\w+-\w+-\w+-\w+-\w+)\.zip\s+\[ok]""".toRegex()
        return uploadedIdRegex.find(output)?.groupValues?.get(1)
    }

    private fun getBundleIdFromProperties(baseDir: String): String {
        val myProps = Properties()
        FileInputStream("$baseDir/target/sentry/properties/sentry-debug-meta.properties").use { myProps.load(it) }
        return myProps.getProperty("io.sentry.bundle-ids")
    }

    private fun getPropertiesFileContent(baseDir: String): String =
        File("$baseDir/target/sentry/properties/sentry-debug-meta.properties").readText()

    @Test
    fun `incremental build removes deleted source and changes deterministic bundle ID`() {
        val projectDir = setupProject(baseDir = "incremental-deletion-test")
        getPOM(projectDir, reproducibleBundleId = true)

        val sourceFile = File(projectDir, "src/main/java/Main0.java")
        val collectedSourceFile = File(projectDir, "target/sentry/collected-sources/Main0.java")

        val verifier1 = Verifier(projectDir.absolutePath)
        verifier1.isAutoclean = false
        verifier1.executeGoal("install")
        verifier1.verifyErrorFreeLog()
        val bundleId1 = getBundleIdFromProperties(projectDir.absolutePath)
        assertTrue(collectedSourceFile.exists())
        verifier1.resetStreams()

        assertTrue(sourceFile.delete())

        val verifier2 = Verifier(projectDir.absolutePath)
        verifier2.isAutoclean = false
        verifier2.executeGoal("install")
        verifier2.verifyErrorFreeLog()
        val bundleId2 = getBundleIdFromProperties(projectDir.absolutePath)

        assertFalse(collectedSourceFile.exists(), "Deleted source should not remain in collected-sources")
        assertNotEquals(bundleId1, bundleId2, "Bundle ID should change when a source is deleted")
        verifier2.resetStreams()
    }

    @Test
    fun `source copy failure fails deterministic build`() {
        val projectDir = setupCopyConflictProject("deterministic-copy-failure-test")
        val path =
            getPOM(
                projectDir,
                reproducibleBundleId = true,
                extraSourceContextDirs = listOf("src/main/extra"),
            )
        val verifier = Verifier(path)
        verifier.isAutoclean = false

        assertFailsWith<VerificationException> {
            verifier.executeGoal("install")
        }
        verifier.verifyTextInLog("Failed to collect sources for deterministic bundle ID")
        verifier.resetStreams()
    }

    @Test
    fun `source copy failure remains non-fatal for non-deterministic build`() {
        val projectDir = setupCopyConflictProject("non-deterministic-copy-failure-test")
        val path =
            getPOM(
                projectDir,
                reproducibleBundleId = false,
                extraSourceContextDirs = listOf("src/main/extra"),
            )
        val verifier = Verifier(path)
        verifier.isAutoclean = false

        verifier.executeGoal("install")
        verifier.verifyTextInLog("Failed to copy file")
        verifier.resetStreams()
    }

    @Test
    fun `bundle ID changes when source content changes`() {
        val projectDir = File(file, "content-change-test")
        projectDir.mkdirs()

        val sourceDir = File(projectDir, "src/main/java")
        sourceDir.mkdirs()

        installMavenWrapper(projectDir, "3.8.6")
        getPOM(projectDir, reproducibleBundleId = true)

        // First build with initial content
        File(sourceDir, "Main.java").writeText("public class Main { int version = 1; }")

        val verifier1 = Verifier(projectDir.absolutePath)
        verifier1.isAutoclean = false
        verifier1.executeGoal("install")
        verifier1.verifyErrorFreeLog()

        val bundleId1 = getBundleIdFromProperties(projectDir.absolutePath)
        verifier1.resetStreams()

        // Clean and rebuild with different content
        File(projectDir, "target").deleteRecursively()
        File(sourceDir, "Main.java").writeText("public class Main { int version = 2; }")

        val verifier2 = Verifier(projectDir.absolutePath)
        verifier2.isAutoclean = false
        verifier2.executeGoal("install")
        verifier2.verifyErrorFreeLog()

        val bundleId2 = getBundleIdFromProperties(projectDir.absolutePath)
        verifier2.resetStreams()

        // Verify bundle ID changed
        assertTrue(
            bundleId1 != bundleId2,
            "Bundle ID should change when source content changes",
        )
    }

    @Test
    fun `bundle ID differs for ambiguous path and content splits`() {
        val extraDir = "src/main/extra"

        val firstProjectDir = File(file, "ambiguous-path-content-test-1")
        firstProjectDir.mkdirs()
        File(firstProjectDir, "src/main/java").mkdirs()
        File(firstProjectDir, extraDir).mkdirs()
        File(firstProjectDir, "$extraDir/ab").writeText("cd")
        installMavenWrapper(firstProjectDir, "3.8.6")
        getPOM(
            firstProjectDir,
            reproducibleBundleId = true,
            extraSourceContextDirs = listOf(extraDir),
        )

        val verifier1 = Verifier(firstProjectDir.absolutePath)
        verifier1.isAutoclean = false
        verifier1.executeGoal("install")
        verifier1.verifyErrorFreeLog()
        val bundleId1 = getBundleIdFromProperties(firstProjectDir.absolutePath)
        verifier1.resetStreams()

        val secondProjectDir = File(file, "ambiguous-path-content-test-2")
        secondProjectDir.mkdirs()
        File(secondProjectDir, "src/main/java").mkdirs()
        File(secondProjectDir, extraDir).mkdirs()
        File(secondProjectDir, "$extraDir/a").writeText("bcd")
        installMavenWrapper(secondProjectDir, "3.8.6")
        getPOM(
            secondProjectDir,
            reproducibleBundleId = true,
            extraSourceContextDirs = listOf(extraDir),
        )

        val verifier2 = Verifier(secondProjectDir.absolutePath)
        verifier2.isAutoclean = false
        verifier2.executeGoal("install")
        verifier2.verifyErrorFreeLog()
        val bundleId2 = getBundleIdFromProperties(secondProjectDir.absolutePath)
        verifier2.resetStreams()

        assertNotEquals(
            bundleId1,
            bundleId2,
            "Bundle IDs should differ for source trees with ambiguous path/content concatenation",
        )
    }

    @Test
    fun `properties file does not contain timestamp`() {
        val baseDir = setupProject()
        val path = getPOM(baseDir)
        val verifier = Verifier(path)
        verifier.isAutoclean = false
        verifier.executeGoal("install")
        verifier.verifyErrorFreeLog()

        val propertiesContent = getPropertiesFileContent(baseDir.absolutePath)

        // Properties.store() adds a timestamp like "#Wed Jan 08 10:30:00 CET 2025"
        // Verify this pattern is not present
        val timestampPattern = Regex("#\\w{3} \\w{3} \\d{2} \\d{2}:\\d{2}:\\d{2}")
        assertTrue(
            !timestampPattern.containsMatchIn(propertiesContent),
            "Properties file should not contain a timestamp comment. Content: $propertiesContent",
        )
        assertTrue(
            propertiesContent.contains("\n"),
            "Properties file should contain LF line endings. Content: $propertiesContent",
        )
        assertTrue(
            !propertiesContent.contains("\r\n"),
            "Properties file should not contain CRLF line endings. Content: $propertiesContent",
        )

        verifier.resetStreams()
    }

    @Test
    fun `build is reproducible with reproducibleBundleId enabled`() {
        val projectDir = File(file, "reproducible-artifact-compare-test")
        projectDir.mkdirs()

        val sourceDir = File(projectDir, "src/main/java/com/example")
        sourceDir.mkdirs()

        // Create source files
        File(sourceDir, "Main.java").writeText(
            """
            package com.example;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("Reproducible build test");
                }
            }
            """.trimIndent(),
        )

        installMavenWrapper(projectDir, "3.9.11")

        // Create POM with outputTimestamp for reproducible builds
        val pomContent =
            basePom(reproducibleBundleId = true)
                .replace(
                    "<properties>",
                    """<properties>
                <project.build.outputTimestamp>2025-01-01T00:00:00Z</project.build.outputTimestamp>""",
                )
        Files.write(Path("${projectDir.absolutePath}/pom.xml"), pomContent.toByteArray(), StandardOpenOption.CREATE)

        // First build: clean install
        val verifier1 = Verifier(projectDir.absolutePath)
        verifier1.isAutoclean = false
        verifier1.executeGoal("clean")
        verifier1.executeGoal("install")
        verifier1.verifyErrorFreeLog()
        verifier1.resetStreams()

        // Second build: clean verify artifact:compare
        val verifier2 = Verifier(projectDir.absolutePath)
        verifier2.isAutoclean = false
        verifier2.executeGoal("clean")
        verifier2.executeGoal("verify")
        verifier2.addCliOption("-Dartifact.buildCompare.saveAll=true")
        verifier2.executeGoal("artifact:compare")
        verifier2.verifyErrorFreeLog()

        verifier2.resetStreams()
    }

    @Test
    fun `build is not reproducible with reproducibleBundleId disabled`() {
        val projectDir = File(file, "non-reproducible-artifact-compare-test")
        projectDir.mkdirs()

        val sourceDir = File(projectDir, "src/main/java/com/example")
        sourceDir.mkdirs()

        File(sourceDir, "Main.java").writeText(
            """
            package com.example;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("Non-reproducible bundle ID test");
                }
            }
            """.trimIndent(),
        )

        installMavenWrapper(projectDir, "3.9.11")

        // Create POM with reproducibleBundleId=false but still with outputTimestamp
        // This means the JAR will be reproducible, but the bundle ID will change
        val pomContent =
            basePom(reproducibleBundleId = false)
                .replace(
                    "<properties>",
                    """<properties>
                <project.build.outputTimestamp>2025-01-01T00:00:00Z</project.build.outputTimestamp>""",
                )
        Files.write(Path("${projectDir.absolutePath}/pom.xml"), pomContent.toByteArray(), StandardOpenOption.CREATE)

        // First build
        val verifier1 = Verifier(projectDir.absolutePath)
        verifier1.isAutoclean = false
        verifier1.executeGoals(listOf("clean", "install"))
        verifier1.verifyErrorFreeLog()
        verifier1.resetStreams()

        // Second build - should fail artifact:compare because bundle ID changes
        val verifier2 = Verifier(projectDir.absolutePath)
        verifier2.isAutoclean = false
        verifier2.executeGoal("clean")

        assertFailsWith<VerificationException> {
            verifier2.executeGoals(listOf("verify", "artifact:compare"))
        }

        verifier2.verifyTextInLog("[ERROR] [Reproducible Builds] rebuild comparison result: 1 files match, 1 differ")

        verifier2.resetStreams()
    }
}
