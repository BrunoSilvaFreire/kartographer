/**
 * `karto doctor` — check the machine a user is about to run Kartographer on.
 *
 * The command is deliberately in-process: it never starts the daemon, never loads a pipeline and
 * never touches the network. Each probe is a file lookup or a short, timeout-bounded version
 * query, so `karto doctor` is safe to run when nothing else works.
 *
 * The checks answer one question: "will the next thing I try fail for a boring reason?" Java 21,
 * the project's Gradle wrapper and a POSIX shell are required; everything else is a warning that
 * names the feature it unlocks.
 */
package io.kartographer.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

internal const val ISSUE_TRACKER_URL = "https://github.com/BrunoSilvaFreire/kartographer/issues"
internal const val MINIMUM_JAVA_FEATURE_VERSION = 21

/** How a single dependency check came out. Only [FAIL] changes the process exit code. */
internal enum class DoctorStatus(val label: String) {
    OK("ok"),
    WARN("warn"),
    FAIL("fail"),
    SKIP("skip"),
}

/**
 * One row of the doctor report.
 *
 * [required] is informational (it explains why a row matters); the exit code is driven by
 * [status] so that a *set but broken* `JAVA_HOME` can fail without pretending the variable is
 * mandatory.
 */
internal data class DoctorCheck(
    val id: String,
    val label: String,
    val required: Boolean,
    val status: DoctorStatus,
    val version: String? = null,
    val path: String? = null,
    val hint: String? = null,
)

internal class DoctorReport(val checks: List<DoctorCheck>) {
    val failures: Int = checks.count { it.status == DoctorStatus.FAIL }
    val warnings: Int = checks.count { it.status == DoctorStatus.WARN }

    /** True when nothing failed. Warnings are allowed: optional tools are allowed to be absent. */
    val ok: Boolean get() = failures == 0

    fun toTable(): String = buildString {
        val detail = { check: DoctorCheck ->
            listOfNotNull(check.version, check.path).filter { it.isNotBlank() }
                .joinToString("  ")
                .ifBlank { "-" }
        }
        val header = listOf("TOOL", "STATUS", "VERSION / PATH", "HINT")
        val rows = checks.map { listOf(it.label, it.status.label, detail(it), it.hint ?: "-") }
        val widths = header.indices.map { column ->
            (rows.map { it[column].length } + header[column].length).max()
        }

        appendLine(
            "Kartographer doctor — ${checks.size} checks, " +
                "${failures} failing, $warnings warnings"
        )
        appendLine()
        appendLine(header.mapIndexed { i, cell -> cell.padEnd(widths[i]) }.joinToString("  ").trimEnd())
        appendLine(widths.map { "-".repeat(it) }.joinToString("  "))
        for (row in rows) {
            appendLine(row.mapIndexed { i, cell -> cell.padEnd(widths[i]) }.joinToString("  ").trimEnd())
        }
        appendLine()
        if (ok) {
            appendLine("All required dependencies are present.")
        } else {
            appendLine("Some required dependencies are missing or too old; fix the 'fail' rows above.")
        }
        append("Something unexpected? Report it at $ISSUE_TRACKER_URL")
    }

    fun toJson(): String = buildString {
        appendLine("{")
        appendLine("  \"schemaVersion\": 1,")
        appendLine("  \"ok\": ${ok},")
        appendLine("  \"failures\": $failures,")
        appendLine("  \"warnings\": $warnings,")
        appendLine("  \"checks\": [")
        checks.forEachIndexed { index, check ->
            val comma = if (index == checks.lastIndex) "" else ","
            appendLine("    {")
            appendLine("      \"id\": \"${escapeJson(check.id)}\",")
            appendLine("      \"label\": \"${escapeJson(check.label)}\",")
            appendLine("      \"required\": ${check.required},")
            appendLine("      \"status\": \"${check.status.label}\",")
            appendLine("      \"version\": ${check.version?.let { "\"${escapeJson(it)}\"" } ?: "null"},")
            appendLine("      \"path\": ${check.path?.let { "\"${escapeJson(it)}\"" } ?: "null"},")
            appendLine("      \"hint\": ${check.hint?.let { "\"${escapeJson(it)}\"" } ?: "null"}")
            appendLine("    }$comma")
        }
        appendLine("  ],")
        appendLine("  \"issueTracker\": \"$ISSUE_TRACKER_URL\"")
        append("}")
    }
}

/**
 * The operating system as the probes see it.
 *
 * Everything the doctor touches goes through this seam so tests can drive it with temp
 * directories and fake binaries instead of real subprocesses.
 */
internal interface DoctorEnvironment {
    val env: Map<String, String>
    val osName: String
    val javaFeatureVersion: Int
    val javaVersion: String
    val javaHome: Path

    fun exists(path: Path): Boolean
    fun isDirectory(path: Path): Boolean
    fun isExecutable(path: Path): Boolean
    fun readText(path: Path): String?

    /** Runs a short version query and returns its combined output, or null when it fails/hangs. */
    fun run(command: List<String>): String?
}

internal class SystemDoctorEnvironment(
    override val env: Map<String, String> = System.getenv(),
    override val osName: String = System.getProperty("os.name"),
    override val javaFeatureVersion: Int = Runtime.version().feature(),
    override val javaVersion: String = Runtime.version().toString(),
    override val javaHome: Path = Paths.get(System.getProperty("java.home")),
    private val commandTimeoutMillis: Long = 3_000,
) : DoctorEnvironment {
    override fun exists(path: Path): Boolean = Files.exists(path)
    override fun isDirectory(path: Path): Boolean = Files.isDirectory(path)
    override fun isExecutable(path: Path): Boolean = Files.isExecutable(path)
    override fun readText(path: Path): String? = runCatching { Files.readString(path) }.getOrNull()

    override fun run(command: List<String>): String? = runBounded(command, commandTimeoutMillis)
}

/**
 * Runs [command] and returns its merged stdout/stderr.
 *
 * Version queries print a handful of bytes, so draining after the process exits cannot fill a
 * pipe. A hung binary is killed at [timeoutMillis] instead of hanging `karto doctor`.
 */
internal fun runBounded(command: List<String>, timeoutMillis: Long): String? = try {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
        null
    } else {
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.exitValue() == 0) output else null
    }
} catch (_: Exception) {
    null
}

internal fun firstLine(text: String): String =
    text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()

/** `openjdk version "21.0.2" 2024-01-16` and `java version "1.8.0_402"` both parse. */
internal fun parseJavaVersion(output: String): Pair<Int, String>? {
    val quoted = Regex("""version\s+"([^"]+)"""").find(output)?.groupValues?.get(1) ?: return null
    return javaFeatureOf(quoted)?.let { it to quoted }
}

internal fun javaFeatureOf(version: String): Int? {
    val parts = version.split('.', '-', '_', '+')
    val first = parts.firstOrNull()?.toIntOrNull() ?: return null
    return if (first == 1) parts.getOrNull(1)?.toIntOrNull() else first
}

internal fun escapeJson(value: String): String = buildString {
    for (c in value) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\b' -> append("\\b")
            else -> if (c.code < 0x20) append(String.format("\\u%04x", c.code)) else append(c)
        }
    }
}

/**
 * Runs every probe in a fixed order and renders the result.
 *
 * The order mirrors the order a new user hits these tools: Java, then the build, then the rest of
 * the toolchain.
 */
internal class Doctor(
    private val projectDir: Path,
    private val system: DoctorEnvironment = SystemDoctorEnvironment(),
) {
    private val windows: Boolean get() = system.osName.lowercase().contains("win")

    fun inspect(): DoctorReport {
        val checks = mutableListOf<DoctorCheck>()
        checks += javaRuntimeCheck()
        checks += javaHomeCheck()
        checks += gradleWrapperCheck()
        checks += optionalTool(
            id = "gradle",
            missingHint = "Only needed for GradleTask(useWrapper = false); ./gradlew is used otherwise.",
        )
        checks += optionalTool(
            id = "mvn",
            missingHint = "Optional: Maven task support is tracked separately and is not in this build.",
        )
        checks += optionalTool(
            id = "git",
            versionPrefix = "git version ",
            missingHint = "Needed for version control and some tasks; install Git.",
        )
        checks += optionalTool(
            id = "docker",
            versionPrefix = "Docker version ",
            missingHint = "Only container tasks need it; install Docker or use nerdctl.",
        )
        checks += optionalTool(
            id = "nerdctl",
            versionPrefix = "nerdctl version ",
            missingHint = "Only container tasks need it; Docker is an alternative.",
        )
        checks += shellCheck()
        return DoctorReport(checks)
    }

    private fun javaRuntimeCheck(): DoctorCheck {
        val required = system.javaFeatureVersion >= MINIMUM_JAVA_FEATURE_VERSION
        return DoctorCheck(
            id = "java",
            label = "java",
            required = true,
            status = if (required) DoctorStatus.OK else DoctorStatus.FAIL,
            version = system.javaVersion,
            path = system.javaHome.toString(),
            hint = if (required) {
                null
            } else {
                "Kartographer needs Java $MINIMUM_JAVA_FEATURE_VERSION or newer. Install a JDK 21 " +
                    "(e.g. 'sudo apt install openjdk-21-jdk'), then set JAVA_HOME to it."
            },
        )
    }

    private fun javaHomeCheck(): DoctorCheck {
        val raw = system.env["JAVA_HOME"]?.trim().orEmpty()
        if (raw.isEmpty()) {
            return DoctorCheck(
                id = "JAVA_HOME",
                label = "JAVA_HOME",
                required = false,
                status = DoctorStatus.WARN,
                hint = "Not set. Some Gradle builds expect it; point it at your JDK " +
                    "$MINIMUM_JAVA_FEATURE_VERSION+ home.",
            )
        }

        val home = runCatching { Paths.get(raw) }.getOrNull()
        if (home == null || !system.exists(home) || !system.isDirectory(home)) {
            return DoctorCheck(
                id = "JAVA_HOME",
                label = "JAVA_HOME",
                required = false,
                status = DoctorStatus.FAIL,
                path = raw,
                hint = "That directory does not exist. Point JAVA_HOME at a JDK " +
                    "$MINIMUM_JAVA_FEATURE_VERSION+ home, or unset it.",
            )
        }

        val javaBinary = home.resolve("bin").resolve(if (windows) "java.exe" else "java")
        if (!system.exists(javaBinary)) {
            return DoctorCheck(
                id = "JAVA_HOME",
                label = "JAVA_HOME",
                required = false,
                status = DoctorStatus.FAIL,
                path = raw,
                hint = "No 'bin/java' inside it. Point JAVA_HOME at a JDK home, not the bin directory.",
            )
        }

        val version = system.run(listOf(javaBinary.toString(), "-version"))
        val parsed = version?.let(::parseJavaVersion)
        if (parsed == null) {
            return DoctorCheck(
                id = "JAVA_HOME",
                label = "JAVA_HOME",
                required = false,
                status = DoctorStatus.WARN,
                path = raw,
                hint = "Could not read the Java version at $javaBinary.",
            )
        }

        val (feature, text) = parsed
        return if (feature >= MINIMUM_JAVA_FEATURE_VERSION) {
            DoctorCheck("JAVA_HOME", "JAVA_HOME", false, DoctorStatus.OK, text, raw, null)
        } else {
            DoctorCheck(
                id = "JAVA_HOME",
                label = "JAVA_HOME",
                required = false,
                status = DoctorStatus.FAIL,
                version = text,
                path = raw,
                hint = "JAVA_HOME points at Java $feature, but builds need " +
                    "$MINIMUM_JAVA_FEATURE_VERSION+. Point it at a JDK " +
                    "$MINIMUM_JAVA_FEATURE_VERSION+.",
            )
        }
    }

    private fun gradleWrapperCheck(): DoctorCheck {
        val wrapper = projectDir.resolve(if (windows) "gradlew.bat" else "gradlew")
        val settings = listOf("settings.gradle.kts", "settings.gradle")
            .map { projectDir.resolve(it) }
        val build = listOf("build.gradle.kts", "build.gradle").map { projectDir.resolve(it) }
        val isGradleProject = settings.any(system::exists) || build.any(system::exists)

        if (!isGradleProject) {
            return DoctorCheck(
                id = "gradlew",
                label = "gradlew",
                required = false,
                status = DoctorStatus.SKIP,
                path = wrapper.toString(),
                hint = "No Gradle build here; nothing for ./gradlew to run.",
            )
        }

        if (!system.exists(wrapper)) {
            return DoctorCheck(
                id = "gradlew",
                label = "gradlew",
                required = true,
                status = DoctorStatus.FAIL,
                path = wrapper.toString(),
                hint = "Missing. Run 'gradle wrapper' in $projectDir, or set " +
                    "useWrapper = false on the GradleTask to use 'gradle' from PATH.",
            )
        }

        if (!windows && !system.isExecutable(wrapper)) {
            return DoctorCheck(
                id = "gradlew",
                label = "gradlew",
                required = true,
                status = DoctorStatus.FAIL,
                path = wrapper.toString(),
                hint = "Not executable. Run 'chmod +x ./gradlew', or set useWrapper = false.",
            )
        }

        return DoctorCheck(
            id = "gradlew",
            label = "gradlew",
            required = true,
            status = DoctorStatus.OK,
            version = gradleWrapperVersion(),
            path = wrapper.toString(),
        )
    }

    /** Reads the wrapper's declared distribution — cheap, offline, and usually the version. */
    private fun gradleWrapperVersion(): String? {
        val properties = projectDir.resolve("gradle/wrapper/gradle-wrapper.properties")
        val text = system.readText(properties) ?: return null
        val url = text.lineSequence().firstOrNull { it.trimStart().startsWith("distributionUrl") }
            ?: return null
        return Regex("""gradle-([0-9][0-9A-Za-z.\-]*)-(?:bin|all)\.zip""")
            .find(url)?.groupValues?.get(1)
    }

    private fun optionalTool(
        id: String,
        versionPrefix: String? = null,
        missingHint: String,
    ): DoctorCheck {
        val path = findOnPath(id)
            ?: return DoctorCheck(
                id = id,
                label = id,
                required = false,
                status = DoctorStatus.WARN,
                hint = missingHint,
            )

        val version = versionPrefix?.let { prefix ->
            system.run(listOf(path.toString(), "--version"))
                ?.let { firstLine(it).removePrefix(prefix).trim() }
                ?.takeIf { it.isNotEmpty() }
        }

        return DoctorCheck(id, id, false, DoctorStatus.OK, version, path.toString())
    }

    private fun shellCheck(): DoctorCheck {
        val shell = findOnPath("bash") ?: findOnPath("sh")
        return if (shell == null) {
            DoctorCheck(
                id = "shell",
                label = "bash/sh",
                required = true,
                status = DoctorStatus.FAIL,
                hint = "Task commands run through a POSIX shell. Install bash or sh " +
                    "(on Windows, Git Bash provides bash).",
            )
        } else {
            DoctorCheck("shell", "bash/sh", true, DoctorStatus.OK, path = shell.toString())
        }
    }

    private fun findOnPath(name: String): Path? {
        val pathVar = system.env["PATH"] ?: system.env["Path"] ?: return null
        val directories = pathVar.split(if (windows) ';' else File.pathSeparatorChar)
        val extensions = if (windows) listOf("", ".exe", ".cmd", ".bat", ".com") else listOf("")
        for (raw in directories) {
            if (raw.isBlank()) continue
            val directory = runCatching { Paths.get(raw) }.getOrNull() ?: continue
            for (extension in extensions) {
                val candidate = directory.resolve(name + extension)
                if (system.exists(candidate) && (windows || system.isExecutable(candidate))) {
                    return candidate
                }
            }
        }
        return null
    }
}

/**
 * `karto doctor [--json]`.
 *
 * [doctorFactory] exists so tests can supply a fully faked environment; production always uses
 * the real machine.
 */
internal class DoctorCommand(
    private val doctorFactory: () -> Doctor = { Doctor(Paths.get("").toAbsolutePath()) },
) : CliktCommand(
    name = "doctor",
    help = "Check Java, Gradle, Git and shell dependencies without starting the daemon",
) {
    private val json by option("--json", help = "Emit machine-readable JSON instead of a table").flag()

    override fun run() {
        val report = doctorFactory().inspect()
        echo(if (json) report.toJson() else report.toTable())
        if (!report.ok) throw ProgramResult(1)
    }
}
