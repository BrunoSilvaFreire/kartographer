package io.kartographer.core.plugins

import io.kartographer.core.gradle.GradleDaemonPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path

class CompileLocalPluginDaemonPolicyTest {

    @BeforeEach
    fun requiresPosixWrapper() {
        // The fixture writes a /bin/sh `gradlew`; Windows builds invoke gradlew.bat instead, and
        // this test exercises argument ordering only.
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
    }

    @Test
    fun `A16 plugin builds pass the daemon policy flags before the build arguments`(@TempDir tempDir: Path) {
        val argumentsFile = tempDir.resolve("arguments")
        val fakeGradlew = fakeGradlew(tempDir, argumentsFile)

        assertTrue(PluginLoader.compileLocalPlugin(tempDir.toFile(), fakeGradlew))
        val defaultArgs = argumentsFile.toFile().readLines()
        assertEquals("-Dorg.gradle.daemon.idletimeout=600000", defaultArgs[0])
        assertEquals("-p", defaultArgs[1])
        assertEquals(tempDir.toFile().absolutePath, defaultArgs[2])
        assertEquals("--init-script", defaultArgs[3])
        assertEquals("jar", defaultArgs.last())

        assertTrue(PluginLoader.compileLocalPlugin(tempDir.toFile(), fakeGradlew, GradleDaemonPolicy.Throwaway))
        val throwawayArgs = argumentsFile.toFile().readLines()
        assertEquals("--no-daemon", throwawayArgs[0])
        assertEquals("-p", throwawayArgs[1])
    }

    @Test
    fun `A16b an invalid policy fails the plugin build without starting Gradle`(@TempDir tempDir: Path) {
        val argumentsFile = tempDir.resolve("arguments")
        val fakeGradlew = fakeGradlew(tempDir, argumentsFile)
        val stderr = ByteArrayOutputStream()
        val previousErr = System.err
        System.setErr(PrintStream(stderr))
        try {
            assertFalse(
                PluginLoader.compileLocalPlugin(
                    tempDir.toFile(),
                    fakeGradlew
                ) { GradleDaemonPolicy.parse("soon") }
            )
        } finally {
            System.setErr(previousErr)
        }

        assertFalse(argumentsFile.toFile().exists())
        assertTrue(
            stderr.toString().contains(
                "KARTOGRAPHER_GRADLE_DAEMON must be 'throwaway' or a positive number of minutes, got 'soon'"
            )
        )
    }

    private fun fakeGradlew(tempDir: Path, argumentsFile: Path): File {
        val script = tempDir.resolve("fake-gradlew")
        script.toFile().writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${argumentsFile}'\n")
        check(script.toFile().setExecutable(true))
        return script.toFile()
    }
}
