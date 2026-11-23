/**
 * Gradle task types.
 *
 * `GradleTask` shells out to `./gradlew` (or `gradle` when `useWrapper = false`). The wrapper is
 * checked before anything is executed: a missing or non-executable `gradlew` otherwise surfaces
 * as a shell "No such file or directory" with no hint about what to do, which is the most common
 * first-run failure for a fresh checkout or a generated project.
 */
package io.kartographer.tasks.gradle

import io.kartographer.core.gradle.GradleDaemonPolicy
import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.InputSet
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.core.model.executeBash
import java.nio.file.Files
import java.nio.file.Path

data class GradleInputs(
    var tasks: List<String>,
    var buildFile: String?,
    var projectDir: String?,
    var useWrapper: Boolean,
    var extraArgs: List<String>
) : InputSet()

open class GradleTask(name: String) : Task<GradleInputs, NoOutputs>(name) {
    val tasks = mutableListOf<String>()
    var buildFile: String? = null
    var projectDir: String? = null
    var useWrapper: Boolean = true
    val extraArgs = mutableListOf<String>()
    var gradleDaemon: GradleDaemonPolicy? = null

    override suspend fun buildInputs(context: ExecutionContext) = GradleInputs(
        tasks.toList(), buildFile, projectDir, useWrapper, extraArgs.toList()
    )
    override fun buildOutputs() = NoOutputs()

    override suspend fun execute(context: ExecutionContext, inputSet: GradleInputs): ExecutionResult<NoOutputs> {
        if (inputSet.tasks.isEmpty()) {
            return failure(
                IllegalArgumentException("No gradle tasks specified for GradleTask '$name'")
            )
        }

        val gradleBin = if (inputSet.useWrapper) "./gradlew" else "gradle"

        // Configuration errors are reported before probing the filesystem: an invalid
        // KARTOGRAPHER_GRADLE_DAEMON should fail the same way whether or not a wrapper exists.
        val args = mutableListOf<String>()
        val policy = try {
            gradleDaemon ?: GradleDaemonPolicy.parse(context.environment[GradleDaemonPolicy.ENV])
        } catch (e: IllegalArgumentException) {
            return failure(e)
        }

        // A dry run only reports the command line, so it must not require the toolchain to exist.
        if (inputSet.useWrapper && !context.dryRun) {
            wrapperProblem(context.projectDir)?.let { return failure(it) }
        }

        args.addAll(policy.args())
        inputSet.buildFile?.let { args.add("-b"); args.add(it) }
        inputSet.projectDir?.let { args.add("-p"); args.add(it) }
        args.addAll(inputSet.extraArgs)
        args.addAll(inputSet.tasks)

        return context.executeBash {
            command(gradleBin)
            args(args)
        }
    }

    /**
     * The wrapper is relative to the process working directory, which is always
     * [ExecutionContext.projectDir] — `projectDir = "module"` only adds a `-p` flag and does not
     * move `./gradlew`.
     */
    private fun wrapperProblem(projectDir: Path): Throwable? {
        val wrapper = projectDir.resolve("gradlew")
        if (!Files.exists(wrapper)) {
            return IllegalStateException(
                "Gradle wrapper not found at '$wrapper'. Run 'gradle wrapper' in $projectDir, " +
                    "or set useWrapper = false on GradleTask '$name' to use the 'gradle' on PATH."
            )
        }
        if (!isWindows() && !Files.isExecutable(wrapper)) {
            return IllegalStateException(
                "Gradle wrapper '$wrapper' is not executable. Run 'chmod +x $wrapper', " +
                    "or set useWrapper = false on GradleTask '$name'."
            )
        }
        return null
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")
}
