/**
 * Tests for `karto doctor`.
 *
 * Every probe goes through [DoctorEnvironment], so these tests drive temp/fake paths and version
 * strings: no real subprocess is started and no real tool is required on the build machine.
 */
package io.kartographer.cli

import com.github.ajalt.clikt.core.ProgramResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.nio.file.Paths

class DoctorTest {

    @TempDir
    lateinit var tempDir: Path

    private val root: Path = Paths.get("/fake")

    private class FakeDoctorEnvironment(
        override val env: Map<String, String> = emptyMap(),
        override val osName: String = "Linux",
        override val javaFeatureVersion: Int = 21,
        override val javaVersion: String = "21.0.2",
        override val javaHome: Path = Paths.get("/fake/jdk-21"),
        private val files: Set<Path> = emptySet(),
        private val directories: Set<Path> = emptySet(),
        private val executables: Set<Path> = files,
        private val texts: Map<Path, String> = emptyMap(),
        private val outputs: Map<Path, String> = emptyMap(),
    ) : DoctorEnvironment {
        val commands = mutableListOf<List<String>>()

        override fun exists(path: Path): Boolean = path in files || path in directories
        override fun isDirectory(path: Path): Boolean = path in directories
        override fun isExecutable(path: Path): Boolean = path in executables
        override fun readText(path: Path): String? = texts[path]

        override fun run(command: List<String>): String? {
            commands += command
            return outputs[Paths.get(command.first())]
        }
    }

    /** A machine where everything the doctor looks at is present and new enough. */
    private fun healthyEnvironment(gradleProject: Boolean = true): FakeDoctorEnvironment {
        val bin = root.resolve("bin")
        val tools = listOf("gradle", "mvn", "git", "docker", "nerdctl", "bash")
            .map { bin.resolve(it) }
        val jdk = root.resolve("jdk-21")
        val javaBin = jdk.resolve("bin/java")
        val gradlew = tempDir.resolve("gradlew")
        val gradleFiles = if (gradleProject) {
            setOf(tempDir.resolve("settings.gradle.kts"), gradlew)
        } else {
            emptySet()
        }
        return FakeDoctorEnvironment(
            env = mapOf(
                "PATH" to bin.toString(),
                "JAVA_HOME" to jdk.toString(),
            ),
            javaHome = jdk,
            files = (tools + listOf(javaBin)).toSet() + gradleFiles,
            directories = setOf(bin, jdk),
            executables = (tools + listOf(javaBin)).toSet() + if (gradleProject) setOf(gradlew) else emptySet(),
            texts = mapOf(
                tempDir.resolve("gradle/wrapper/gradle-wrapper.properties") to
                    "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.7-bin.zip\n",
            ),
            outputs = mapOf(
                javaBin to "openjdk version \"21.0.2\" 2024-01-16\nOpenJDK 64-Bit Server VM\n",
                bin.resolve("git") to "git version 2.43.0\n",
                bin.resolve("docker") to "Docker version 25.0.3, build 4debf41\n",
                bin.resolve("nerdctl") to "nerdctl version 1.7.5\n",
            ),
        )
    }

    private fun doctor(environment: DoctorEnvironment) = Doctor(tempDir, environment)

    private fun check(report: DoctorReport, id: String): DoctorCheck =
        report.checks.first { it.id == id }

    @Test
    fun `a healthy machine passes every probe`() {
        val environment = healthyEnvironment()
        val report = doctor(environment).inspect()

        assertTrue(report.ok, report.toTable())
        assertEquals(0, report.failures)
        assertEquals(
            listOf("java", "JAVA_HOME", "gradlew", "gradle", "mvn", "git", "docker", "nerdctl", "shell"),
            report.checks.map { it.id },
        )
        assertEquals(DoctorStatus.OK, check(report, "java").status)
        assertEquals(DoctorStatus.OK, check(report, "gradlew").status)
        assertEquals("8.7", check(report, "gradlew").version)
        assertEquals(DoctorStatus.OK, check(report, "shell").status)
        assertEquals("2.43.0", check(report, "git").version)
        assertEquals("25.0.3, build 4debf41", check(report, "docker").version)
        assertEquals("1.7.5", check(report, "nerdctl").version)
    }

    @Test
    fun `the table is scannable and always points at the issue tracker`() {
        val table = doctor(healthyEnvironment()).inspect().toTable()

        assertTrue(table.contains("TOOL"))
        assertTrue(table.contains("STATUS"))
        assertTrue(table.contains("VERSION / PATH"))
        assertTrue(table.contains("HINT"))
        assertTrue(table.contains("All required dependencies are present."))
        assertTrue(table.endsWith(ISSUE_TRACKER_URL))
        assertEquals(ISSUE_TRACKER_URL, "https://github.com/BrunoSilvaFreire/kartographer/issues")
    }

    @Test
    fun `Java older than 21 fails with install guidance`() {
        val environment = FakeDoctorEnvironment(
            env = mapOf("JAVA_HOME" to root.resolve("jdk-17").toString()),
            javaFeatureVersion = 17,
            javaVersion = "17.0.9",
        )

        val report = doctor(environment).inspect()

        assertFalse(report.ok)
        val java = check(report, "java")
        assertEquals(DoctorStatus.FAIL, java.status)
        assertTrue(java.hint!!.contains("21"))
    }

    @Test
    fun `an unset JAVA_HOME only warns`() {
        val environment = FakeDoctorEnvironment(
            files = setOf(root.resolve("bin/bash")),
            directories = setOf(root.resolve("bin")),
            env = mapOf("PATH" to root.resolve("bin").toString()),
        )

        val report = doctor(environment).inspect()

        assertTrue(report.ok)
        assertEquals(DoctorStatus.WARN, check(report, "JAVA_HOME").status)
        assertTrue(check(report, "JAVA_HOME").hint!!.contains("Not set"))
    }

    @Test
    fun `a JAVA_HOME directory that does not exist fails`() {
        val missing = root.resolve("nope").toString()
        val environment = FakeDoctorEnvironment(env = mapOf("JAVA_HOME" to missing))

        val javaHome = check(doctor(environment).inspect(), "JAVA_HOME")

        assertEquals(DoctorStatus.FAIL, javaHome.status)
        assertEquals(missing, javaHome.path)
        assertTrue(javaHome.hint!!.contains("does not exist"))
    }

    @Test
    fun `a JAVA_HOME without bin java fails`() {
        val jdk = root.resolve("jdk")
        val environment = FakeDoctorEnvironment(
            env = mapOf("JAVA_HOME" to jdk.toString()),
            directories = setOf(jdk),
        )

        val javaHome = check(doctor(environment).inspect(), "JAVA_HOME")

        assertEquals(DoctorStatus.FAIL, javaHome.status)
        assertTrue(javaHome.hint!!.contains("bin/java"))
    }

    @Test
    fun `a JAVA_HOME pointing at an old JDK fails`() {
        val jdk = root.resolve("jdk-17")
        val javaBin = jdk.resolve("bin/java")
        val environment = FakeDoctorEnvironment(
            env = mapOf("JAVA_HOME" to jdk.toString()),
            files = setOf(javaBin),
            directories = setOf(jdk),
            executables = setOf(javaBin),
            outputs = mapOf(javaBin to "openjdk version \"17.0.2\" 2024-01-16\n"),
        )

        val javaHome = check(doctor(environment).inspect(), "JAVA_HOME")

        assertEquals(DoctorStatus.FAIL, javaHome.status)
        assertEquals("17.0.2", javaHome.version)
        assertTrue(javaHome.hint!!.contains("17"))
    }

    @Test
    fun `an unreadable JAVA_HOME java version warns instead of guessing`() {
        val jdk = root.resolve("jdk")
        val javaBin = jdk.resolve("bin/java")
        val environment = FakeDoctorEnvironment(
            env = mapOf("JAVA_HOME" to jdk.toString()),
            files = setOf(javaBin),
            directories = setOf(jdk),
            executables = setOf(javaBin),
        )

        val javaHome = check(doctor(environment).inspect(), "JAVA_HOME")

        assertEquals(DoctorStatus.WARN, javaHome.status)
        assertTrue(javaHome.hint!!.contains("Could not read"))
    }

    @Test
    fun `a non-Gradle directory skips the wrapper probe`() {
        val environment = healthyEnvironment(gradleProject = false)

        val wrapper = check(doctor(environment).inspect(), "gradlew")

        assertEquals(DoctorStatus.SKIP, wrapper.status)
        assertTrue(wrapper.hint!!.contains("No Gradle build"))
    }

    @Test
    fun `a Gradle project without a wrapper fails and suggests gradle wrapper`() {
        val base = healthyEnvironment()
        val environment = FakeDoctorEnvironment(
            env = base.env,
            javaHome = base.javaHome,
            files = setOf(tempDir.resolve("build.gradle.kts")),
            directories = setOf(root.resolve("bin")),
        )

        val report = doctor(environment).inspect()
        val wrapper = check(report, "gradlew")

        assertFalse(report.ok)
        assertEquals(DoctorStatus.FAIL, wrapper.status)
        assertTrue(wrapper.hint!!.contains("gradle wrapper"), wrapper.hint)
        assertTrue(wrapper.hint.contains("useWrapper = false"), wrapper.hint)
    }

    @Test
    fun `a wrapper that is present but not executable asks for chmod`() {
        val gradlew = tempDir.resolve("gradlew")
        val environment = FakeDoctorEnvironment(
            env = emptyMap(),
            files = setOf(tempDir.resolve("settings.gradle.kts"), gradlew),
            executables = emptySet(),
        )

        val wrapper = check(doctor(environment).inspect(), "gradlew")

        assertEquals(DoctorStatus.FAIL, wrapper.status)
        assertTrue(wrapper.hint!!.contains("chmod +x"), wrapper.hint)
    }

    @Test
    fun `an executable wrapper without wrapper properties has no version but still passes`() {
        val gradlew = tempDir.resolve("gradlew")
        val environment = FakeDoctorEnvironment(
            files = setOf(tempDir.resolve("settings.gradle.kts"), gradlew),
            executables = setOf(gradlew),
        )

        val wrapper = check(doctor(environment).inspect(), "gradlew")

        assertEquals(DoctorStatus.OK, wrapper.status)
        assertEquals(null, wrapper.version)
    }

    @Test
    fun `missing optional tools warn and leave the exit status green`() {
        val bash = root.resolve("bin/bash")
        val environment = FakeDoctorEnvironment(
            env = mapOf("PATH" to root.resolve("bin").toString(), "JAVA_HOME" to ""),
            files = setOf(bash),
            directories = setOf(root.resolve("bin")),
        )

        val report = doctor(environment).inspect()

        assertTrue(report.ok)
        for (id in listOf("gradle", "mvn", "git", "docker", "nerdctl")) {
            assertEquals(DoctorStatus.WARN, check(report, id).status, id)
        }
        assertTrue(check(report, "mvn").hint!!.contains("tracked separately"))
        assertTrue(check(report, "gradle").hint!!.contains("useWrapper"))
    }

    @Test
    fun `a machine without bash or sh fails the shell probe`() {
        val environment = FakeDoctorEnvironment(env = mapOf("PATH" to root.resolve("bin").toString()))

        val report = doctor(environment).inspect()

        assertFalse(report.ok)
        assertEquals(DoctorStatus.FAIL, check(report, "shell").status)
        assertTrue(check(report, "shell").hint!!.contains("POSIX shell"))
    }

    @Test
    fun `sh is accepted when bash is absent`() {
        val sh = root.resolve("bin/sh")
        val environment = FakeDoctorEnvironment(
            env = mapOf("PATH" to root.resolve("bin").toString()),
            files = setOf(sh),
            directories = setOf(root.resolve("bin")),
        )

        assertEquals(DoctorStatus.OK, check(doctor(environment).inspect(), "shell").status)
    }

    @Test
    fun `Windows probes look for executables with an extension`() {
        val tools = root.resolve("tools")
        val git = tools.resolve("git.exe")
        val environment = FakeDoctorEnvironment(
            env = mapOf(
                "Path" to tools.toString(),
                "JAVA_HOME" to root.resolve("jdk-21").toString(),
            ),
            osName = "Windows 11",
            files = setOf(git),
            directories = setOf(tools, root.resolve("jdk-21")),
            executables = emptySet(),
            outputs = mapOf(git to "git version 2.43.0.windows.1\n"),
        )

        val report = doctor(environment).inspect()

        // windows=true accepts existing files without the POSIX executable bit.
        assertEquals(DoctorStatus.OK, check(report, "git").status)
        assertEquals("2.43.0.windows.1", check(report, "git").version)
    }

    @Test
    fun `json output is machine readable and carries every field`() {
        val environment = healthyEnvironment()
        val report = doctor(environment).inspect()

        val rootJson = Json.parseToJsonElement(report.toJson()).jsonObject
        assertEquals(true, rootJson["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(ISSUE_TRACKER_URL, rootJson["issueTracker"]!!.jsonPrimitive.content)
        val checks = rootJson["checks"]!!.jsonArray
        assertEquals(report.checks.size, checks.size)
        val java = checks.first { it.jsonObject["id"]!!.jsonPrimitive.content == "java" }
        assertEquals("ok", java.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("21.0.2", java.jsonObject["version"]!!.jsonPrimitive.content)
        assertEquals(true, java.jsonObject["required"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `json escapes quotes and newlines in hints`() {
        val report = DoctorReport(
            listOf(
                DoctorCheck(
                    id = "x",
                    label = "x",
                    required = false,
                    status = DoctorStatus.WARN,
                    hint = "say \"hi\"\nand run",
                ),
            ),
        )

        val hint = Json.parseToJsonElement(report.toJson())
            .jsonObject["checks"]!!.jsonArray[0].jsonObject["hint"]!!.jsonPrimitive.content

        assertEquals("say \"hi\"\nand run", hint)
    }

    @Test
    fun `escapeJson handles backslashes, carriage returns and control characters`() {
        assertEquals("a\\\\b", escapeJson("a\\b"))
        assertEquals("a\\rb", escapeJson("a\rb"))
        assertEquals("a\\tb", escapeJson("a\tb"))
        assertEquals("a\\bb", escapeJson("a\bb"))
        assertEquals("a\\u0001b", escapeJson("a\u0001b"))
    }

    @Test
    fun `java version parsing covers modern and legacy strings`() {
        assertEquals(21 to "21.0.2", parseJavaVersion("openjdk version \"21.0.2\" 2024-01-16"))
        assertEquals(8 to "1.8.0_402", parseJavaVersion("java version \"1.8.0_402\""))
        assertEquals(null, parseJavaVersion("no version here"))
        assertEquals(null, javaFeatureOf("dev"))
    }

    @Test
    fun `wrapper properties without a distribution url do not invent a version`() {
        val gradlew = tempDir.resolve("gradlew")
        val environment = FakeDoctorEnvironment(
            files = setOf(tempDir.resolve("settings.gradle.kts"), gradlew),
            executables = setOf(gradlew),
            texts = mapOf(
                tempDir.resolve("gradle/wrapper/gradle-wrapper.properties") to
                    "distributionBase=GRADLE_USER_HOME\n",
            ),
        )

        val wrapper = check(doctor(environment).inspect(), "gradlew")

        assertEquals(DoctorStatus.OK, wrapper.status)
        assertEquals(null, wrapper.version)
    }

    @Test
    fun `an invalid PATH entry is skipped instead of aborting the lookup`() {
        val bash = root.resolve("bin/bash")
        val environment = FakeDoctorEnvironment(
            env = mapOf(
                "PATH" to "\u0000bad" + java.io.File.pathSeparator + root.resolve("bin"),
            ),
            files = setOf(bash),
            directories = setOf(root.resolve("bin")),
        )

        assertEquals(DoctorStatus.OK, check(doctor(environment).inspect(), "shell").status)
    }

    // ---------------------------------------------------------------------------------------
    // Command-level behaviour: output routing and exit codes.
    // ---------------------------------------------------------------------------------------

    private data class CliResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runDoctor(environment: DoctorEnvironment, vararg args: String): CliResult {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(err, true))
        val code = try {
            DoctorCommand { Doctor(tempDir, environment) }.parse(args.toList())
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
    fun `doctor exits zero on a healthy machine`() {
        val result = runDoctor(healthyEnvironment())

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("Kartographer doctor"))
    }

    @Test
    fun `doctor exits one when a required dependency fails`() {
        val environment = FakeDoctorEnvironment(javaFeatureVersion = 11, javaVersion = "11.0.2")
        val result = runDoctor(environment)

        assertEquals(1, result.exitCode)
        assertTrue(result.stdout.contains("fix the 'fail' rows above"))
    }

    @Test
    fun `doctor --json prints only json`() {
        val result = runDoctor(healthyEnvironment(), "--json")

        assertEquals(0, result.exitCode)
        val parsed = Json.parseToJsonElement(result.stdout).jsonObject
        assertNotNull(parsed["checks"])
        assertFalse(result.stdout.contains("Kartographer doctor"))
    }
}
