package io.kartographer.daemon.project

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ProjectFingerprintTest {

    private fun write(file: File, text: String = "x"): File {
        file.parentFile.mkdirs()
        file.writeText(text)
        return file
    }

    @Test
    fun `the same inputs produce the same fingerprint and a changed input changes it`(@TempDir dir: File) {
        val pipeline = write(File(dir, "karto.kts"))
        val pluginJar = write(File(dir, "plugins/plugin.jar"))
        val input = write(File(dir, "data/input.txt"))

        val first = ProjectFingerprint.of(pipeline, dir, listOf(pluginJar), listOf("data/input.txt"))
        val second = ProjectFingerprint.of(pipeline, dir, listOf(pluginJar), listOf("data/input.txt"))
        assertEquals(first, second)

        input.writeText("changed")
        input.setLastModified(input.lastModified() + 5_000)
        assertNotEquals(first, ProjectFingerprint.of(pipeline, dir, listOf(pluginJar), listOf("data/input.txt")))
    }

    @Test
    fun `local plugin sources are included but build output and VCS directories are not`(@TempDir dir: File) {
        val pipeline = write(File(dir, "karto.kts"))
        val source = write(File(dir, "karto/src/main/kotlin/Plugin.kt"))
        write(File(dir, "karto/build/libs/plugin.jar"))
        write(File(dir, "karto/.gradle/state.bin"))
        write(File(dir, "karto/.git/config"))

        val withSource = ProjectFingerprint.of(pipeline, dir, emptyList())

        source.writeText("changed")
        source.setLastModified(source.lastModified() + 5_000)
        assertNotEquals(withSource, ProjectFingerprint.of(pipeline, dir, emptyList()))

        // Ignored directories must not perturb the signature.
        val baseline = ProjectFingerprint.of(pipeline, dir, emptyList())
        write(File(dir, "karto/build/other.bin"), "noise")
        write(File(dir, "karto/.gradle/other.bin"), "noise")
        write(File(dir, "karto/.git/other"), "noise")
        assertEquals(baseline, ProjectFingerprint.of(pipeline, dir, emptyList()))
    }

    @Test
    fun `absolute and relative pipeline inputs resolve against the project directory`(@TempDir dir: File) {
        val pipeline = write(File(dir, "karto.kts"))
        val relative = write(File(dir, "pipelines/common.kts"))
        val absolute = write(File(dir, "elsewhere/shared.kts"))

        assertEquals(
            ProjectFingerprint.of(pipeline, dir, emptyList(), listOf("pipelines/common.kts")),
            ProjectFingerprint.of(pipeline, dir, emptyList(), listOf(relative.absolutePath))
        )
        assertEquals(
            ProjectFingerprint.of(pipeline, dir, emptyList(), listOf(absolute.absolutePath)),
            ProjectFingerprint.of(pipeline, dir, emptyList(), listOf(absolute.absolutePath))
        )
    }

    @Test
    fun `missing pipeline and plugin files still produce a stable signature`(@TempDir dir: File) {
        val missingPipeline = File(dir, "absent.kts")
        val missingJar = File(dir, "absent.jar")

        val first = ProjectFingerprint.of(missingPipeline, dir, listOf(missingJar))
        val second = ProjectFingerprint.of(missingPipeline, dir, listOf(missingJar))
        assertEquals(first, second)
    }
}
