package io.kartographer.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

class LogsCommandTest : DaemonCommandTest() {

    private fun project(vararg runs: Pair<String, String>): Path {
        val project = createTempDirectory("karto-logs")
        val root = project.resolve(".kartographer/logs/runs")
        root.createDirectories()
        for ((name, content) in runs) {
            root.resolve(name).writeText(content)
        }
        return project
    }

    private val runOne = """
        2026-01-01T00:00:00.000Z run=run-one task=build inv=build#1 stream=out compiling
        2026-01-01T00:00:01.000Z run=run-one task=test inv=test#1 stream=out passed
        2026-01-01T00:00:02.000Z run=run-one task=test inv=test#1 stream=err warning
    """.trimIndent()

    @Test
    fun `logs --list reports a project with no stored runs`() {
        val project = project()
        run("-d", project.toString(), "logs", "--list")
        assertTrue(stdout().contains("No stored run logs in"))
    }

    @Test
    fun `logs --list names each stored run and its size`() {
        val project = project(
            "20260101T000000Z-run-one.log" to runOne,
            "20260102T000000Z-run-two.log" to "x"
        )

        run("-d", project.toString(), "logs", "--list")

        val text = stdout()
        assertTrue(text.contains("20260101T000000Z-run-one.log"))
        assertTrue(text.contains("20260102T000000Z-run-two.log"))
        assertTrue(text.contains("bytes"))
    }

    @Test
    fun `logs prints the latest run by default`() {
        val project = project("20260101T000000Z-run-one.log" to runOne)

        run("-d", project.toString(), "logs")

        val text = stdout()
        assertTrue(text.contains("compiling"))
        assertTrue(text.contains("warning"))
    }

    @Test
    fun `logs filters by task and run reference`() {
        val project = project("20260101T000000Z-run-one.log" to runOne)

        run("-d", project.toString(), "logs", "--task", "build")
        val filtered = stdout()
        assertTrue(filtered.contains("compiling"))
        assertFalse(filtered.contains("passed"))

        out.reset()
        run("-d", project.toString(), "logs", "run-one")
        assertTrue(stdout().contains("passed"))
    }

    @Test
    fun `logs explains when no stored run matches`() {
        val project = project()

        assertEquals(1, exitCodeOf("-d", project.toString(), "logs"))
        assertTrue(stderr().contains("No stored run log matches 'the latest run'"))

        err.reset()
        assertEquals(1, exitCodeOf("-d", project.toString(), "logs", "missing"))
        assertTrue(stderr().contains("No stored run log matches 'missing'"))
    }

    @Test
    fun `logs reads gzip-compressed runs`() {
        val project = createTempDirectory("karto-logs-gz")
        val root = project.resolve(".kartographer/logs/runs")
        root.createDirectories()
        val gz = root.resolve("20260101T000000Z-run-gz.log.gz")
        java.util.zip.GZIPOutputStream(Files.newOutputStream(gz)).use { stream ->
            stream.write(runOne.toByteArray())
        }

        run("-d", project.toString(), "logs", "run-gz")

        assertTrue(stdout().contains("compiling"))
    }
}
