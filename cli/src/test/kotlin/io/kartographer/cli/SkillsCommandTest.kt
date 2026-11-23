/**
 * Tests for `karto skills`.
 *
 * Skill content is read through a [ClassLoader], so most tests build a tiny resource tree (or a
 * jar) in a temp directory. One test deliberately uses the real packaged resources to prove the
 * build-time copy in `cli/build.gradle.kts` produced something usable.
 */
package io.kartographer.cli

import com.github.ajalt.clikt.core.ProgramResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class SkillsCommandTest {

    @TempDir
    lateinit var tempDir: Path

    private var resourceCounter = 0

    private val twoSkills = mapOf(
        "alpha" to "---\nname: alpha\ndescription: First skill\n---\n\n# Alpha\n",
        "beta" to "---\nname: beta\ndescription: Second skill\n---\n\n# Beta\n",
    )

    private fun indexJson(skills: Map<String, String>): String {
        val entries = skills.keys.joinToString(",") { name ->
            """{"name":"$name","description":"Description of $name"}"""
        }
        return """{"schemaVersion":1,"skills":[$entries]}"""
    }

    /** A resource tree that looks exactly like the packaged `skills/` directory. */
    private fun loaderWith(skills: Map<String, String>): ClassLoader {
        val root = tempDir.resolve("resources-${resourceCounter++}")
        Files.createDirectories(root.resolve("skills"))
        Files.writeString(root.resolve("skills/index.json"), indexJson(skills))
        for ((name, body) in skills) {
            val file = root.resolve("skills/$name/SKILL.md")
            Files.createDirectories(file.parent)
            Files.writeString(file, body)
        }
        return URLClassLoader(arrayOf(root.toUri().toURL()), null)
    }

    /** Same tree, but inside a jar — what an installed release actually ships. */
    private fun jarLoader(skills: Map<String, String>): URLClassLoader {
        val jar = tempDir.resolve("skills-${resourceCounter++}.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            fun entry(name: String, content: String) {
                out.putNextEntry(JarEntry(name))
                out.write(content.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
            entry("skills/index.json", indexJson(skills))
            for ((name, body) in skills) entry("skills/$name/SKILL.md", body)
        }
        return URLClassLoader(arrayOf(jar.toUri().toURL()), null)
    }

    private fun installerFor(loader: ClassLoader): SkillInstaller {
        val bundled = BundledSkills(loader)
        return SkillInstaller(bundled.list()) { bundled.read(it) }
    }

    // ---------------------------------------------------------------------------------------
    // Index parsing and packaged resources
    // ---------------------------------------------------------------------------------------

    @Test
    fun `parseSkillsIndex keeps names and drops nameless entries`() {
        val skills = parseSkillsIndex(
            """{"skills":[
                {"name":"one","description":"first"},
                {"name":"two"},
                {"name":""},
                {"description":"orphan"}
            ]}"""
        )

        assertEquals(
            listOf(BundledSkill("one", "first"), BundledSkill("two", null)),
            skills,
        )
    }

    @Test
    fun `parseSkillsIndex tolerates a document without a skills array`() {
        assertTrue(parseSkillsIndex("""{"schemaVersion":1}""").isEmpty())
    }

    @Test
    fun `the packaged resources contain every docs skill`() {
        val bundled = BundledSkills(SkillsCommand::class.java.classLoader)
        val skills = bundled.list()

        assertTrue(skills.size >= 6, "expected the six docs/skills guides, found ${skills.map { it.name }}")
        assertTrue(skills.any { it.name == "kartographer-repo-guide" })
        for (skill in skills) {
            assertFalse(skill.description.isNullOrBlank(), "no description for ${skill.name}")
            val content = bundled.read(skill)
            assertTrue(content.startsWith("---"), "${skill.name} lost its front matter")
            assertTrue(content.contains("# "), "${skill.name} has no heading")
        }
    }

    // ---------------------------------------------------------------------------------------
    // Installer semantics
    // ---------------------------------------------------------------------------------------

    @Test
    fun `install writes each skill into its own directory`() {
        val target = tempDir.resolve("target")

        val actions = installerFor(loaderWith(twoSkills)).install(target)

        assertEquals(listOf(SkillOutcome.INSTALLED, SkillOutcome.INSTALLED), actions.map { it.outcome })
        assertEquals(
            twoSkills["alpha"],
            Files.readString(target.resolve("alpha/SKILL.md")),
        )
        assertEquals(
            target.resolve("beta/SKILL.md"),
            actions[1].path,
        )
    }

    @Test
    fun `a second install changes nothing`() {
        val target = tempDir.resolve("target")
        val installer = installerFor(loaderWith(twoSkills))
        installer.install(target)

        val actions = installer.install(target)

        assertEquals(listOf(SkillOutcome.UNCHANGED, SkillOutcome.UNCHANGED), actions.map { it.outcome })
        assertEquals(twoSkills["alpha"], Files.readString(target.resolve("alpha/SKILL.md")))
    }

    @Test
    fun `a differing file is a conflict and is not overwritten`() {
        val target = tempDir.resolve("target")
        val existing = target.resolve("alpha/SKILL.md")
        Files.createDirectories(existing.parent)
        Files.writeString(existing, "my local edits\n")

        val actions = installerFor(loaderWith(twoSkills)).install(target)

        assertEquals(SkillOutcome.CONFLICT, actions[0].outcome)
        assertEquals(SkillOutcome.INSTALLED, actions[1].outcome)
        assertEquals("my local edits\n", Files.readString(existing))
    }

    @Test
    fun `force replaces a differing file`() {
        val target = tempDir.resolve("target")
        val existing = target.resolve("alpha/SKILL.md")
        Files.createDirectories(existing.parent)
        Files.writeString(existing, "old\n")

        val actions = installerFor(loaderWith(twoSkills)).install(target, force = true)

        assertEquals(SkillOutcome.UPDATED, actions[0].outcome)
        assertEquals(twoSkills["alpha"], Files.readString(existing))
    }

    @Test
    fun `dry run reports would-install and writes nothing`() {
        val target = tempDir.resolve("target")

        val actions = installerFor(loaderWith(twoSkills)).install(target, dryRun = true)

        assertEquals(
            listOf(SkillOutcome.WOULD_INSTALL, SkillOutcome.WOULD_INSTALL),
            actions.map { it.outcome },
        )
        assertFalse(Files.exists(target))
    }

    @Test
    fun `force dry run reports would-update without writing`() {
        val target = tempDir.resolve("target")
        val existing = target.resolve("alpha/SKILL.md")
        Files.createDirectories(existing.parent)
        Files.writeString(existing, "old\n")
        Files.createDirectories(target.resolve("beta"))
        Files.writeString(target.resolve("beta/SKILL.md"), twoSkills["beta"]!!)

        val actions = installerFor(loaderWith(twoSkills)).install(target, force = true, dryRun = true)

        assertEquals(SkillOutcome.WOULD_UPDATE, actions[0].outcome)
        assertEquals(SkillOutcome.UNCHANGED, actions[1].outcome)
        assertEquals("old\n", Files.readString(existing))
    }

    @Test
    fun `a target that is a file is rejected`() {
        val target = tempDir.resolve("not-a-dir")
        Files.writeString(target, "x")

        val error = assertThrows(IllegalArgumentException::class.java) {
            installerFor(loaderWith(twoSkills)).install(target)
        }
        assertTrue(error.message!!.contains("not a directory"))
    }

    @Test
    fun `install works from a jar, not just a checkout`() {
        val target = tempDir.resolve("target")

        // Close the loader: on Windows an open jar handle makes JUnit's @TempDir cleanup fail.
        jarLoader(twoSkills).use { loader ->
            val actions = installerFor(loader).install(target)

            assertEquals(2, actions.size)
            assertEquals(twoSkills["beta"], Files.readString(target.resolve("beta/SKILL.md")))
        }
    }

    // ---------------------------------------------------------------------------------------
    // Command surface
    // ---------------------------------------------------------------------------------------

    private data class CliResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runSkills(
        loader: ClassLoader,
        vararg args: String,
        home: Path = tempDir.resolve("home"),
    ): CliResult {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(err, true))
        val code = try {
            SkillsCommand(loader = loader, homeDir = home).parse(args.toList())
            0
        } catch (e: ProgramResult) {
            e.statusCode
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
        return CliResult(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    @Test
    fun `skills --list prints each bundled skill`() {
        val result = runSkills(loaderWith(twoSkills), "--list")

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("Bundled Kartographer agent skills (2)"))
        assertTrue(result.stdout.contains("alpha"))
        assertTrue(result.stdout.contains("Description of beta"))
    }

    @Test
    fun `skills without an action lists and points at install`() {
        val result = runSkills(loaderWith(twoSkills))

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("alpha"))
        assertTrue(result.stdout.contains("karto skills install"))
    }

    @Test
    fun `install uses the default OpenCode skills directory under home`() {
        val home = tempDir.resolve("home")
        val result = runSkills(loaderWith(twoSkills), "install", home = home)

        val target = home.resolve(".config/opencode/skills")
        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("Installed 2 bundled skills into $target"), result.stdout)
        assertTrue(result.stdout.contains("Next step: restart your agent session"))
        assertEquals(twoSkills["alpha"], Files.readString(target.resolve("alpha/SKILL.md")))
    }

    @Test
    fun `install accepts a custom target`() {
        val target = tempDir.resolve("custom/skills")

        val result = runSkills(loaderWith(twoSkills), "install", "--target", target.toString())

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains(target.toAbsolutePath().normalize().toString()))
        assertTrue(Files.exists(target.resolve("alpha/SKILL.md")))
    }

    @Test
    fun `install --dry-run prints the plan and writes nothing`() {
        val target = tempDir.resolve("dry")

        val result = runSkills(loaderWith(twoSkills), "install", "--target", target.toString(), "--dry-run")

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("Would install 2 bundled skills"))
        assertTrue(result.stdout.contains("nothing was written"))
        assertFalse(Files.exists(target))
    }

    @Test
    fun `a conflict exits non-zero until --force is passed`() {
        val target = tempDir.resolve("target")
        val existing = target.resolve("alpha/SKILL.md")
        Files.createDirectories(existing.parent)
        Files.writeString(existing, "hand written\n")

        val conflict = runSkills(loaderWith(twoSkills), "install", "--target", target.toString())
        assertEquals(1, conflict.exitCode)
        assertTrue(conflict.stdout.contains("conflict"))
        assertTrue(conflict.stderr.contains("--force"))
        assertEquals("hand written\n", Files.readString(existing))

        val forced = runSkills(loaderWith(twoSkills), "install", "--target", target.toString(), "--force")
        assertEquals(0, forced.exitCode)
        assertEquals(twoSkills["alpha"], Files.readString(existing))
    }

    @Test
    fun `a broken install is reported instead of throwing`() {
        val notADirectory = tempDir.resolve("file")
        Files.writeString(notADirectory, "x")

        val result = runSkills(loaderWith(twoSkills), "install", "--target", notADirectory.toString())

        assertEquals(1, result.exitCode)
        assertTrue(result.stderr.contains("not a directory"))
    }

    @Test
    fun `a missing index is reported instead of silently doing nothing`() {
        val result = runSkills(URLClassLoader(arrayOf(), null), "install")

        assertEquals(1, result.exitCode)
        assertTrue(result.stderr.contains("no bundled skills found"), result.stderr)
    }

    @Test
    fun `an unknown action is rejected`() {
        val result = runSkills(loaderWith(twoSkills), "publish")

        assertEquals(1, result.exitCode)
        assertTrue(result.stderr.contains("unknown action"))
    }

    @Test
    fun `a missing skill body is reported`() {
        val root = tempDir.resolve("broken")
        Files.createDirectories(root.resolve("skills"))
        Files.writeString(
            root.resolve("skills/index.json"),
            """{"skills":[{"name":"ghost","description":"listed but absent"}]}""",
        )
        val loader = URLClassLoader(arrayOf(root.toUri().toURL()), null)

        val result = runSkills(loader, "install", "--target", tempDir.resolve("t").toString())

        assertEquals(1, result.exitCode)
        assertTrue(result.stderr.contains("missing from the CLI resources"), result.stderr)
    }

    @Test
    fun `a directory where SKILL md belongs is a conflict, not a crash`() {
        val target = tempDir.resolve("target")
        Files.createDirectories(target.resolve("alpha/SKILL.md"))

        val actions = installerFor(loaderWith(twoSkills)).install(target)

        assertEquals(SkillOutcome.CONFLICT, actions[0].outcome)
    }

    @Test
    fun `a skill without a description is listed by name only`() {
        val root = tempDir.resolve("nodesc")
        Files.createDirectories(root.resolve("skills/plain"))
        Files.writeString(root.resolve("skills/index.json"), """{"skills":[{"name":"plain"}]}""")
        Files.writeString(root.resolve("skills/plain/SKILL.md"), "# Plain\n")
        val loader = URLClassLoader(arrayOf(root.toUri().toURL()), null)

        val result = runSkills(loader, "--list")

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("  plain"))
        assertFalse(result.stdout.contains("Description of"))
    }
}
