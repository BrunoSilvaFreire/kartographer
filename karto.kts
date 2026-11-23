import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.NoInputs
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.tasks.gradle.GradleTask
import java.nio.file.Files

project {
    rootDirectory = "."
}

// Rebuild the local CLI and daemon that ./bootstrap.sh links into ~/.local/bin.
// The shell script still owns the symlinks and the daemon restart; this task is the Gradle
// half, so a bootstrapped karto can refresh its own binaries before running the suites.
task<GradleTask>("bootstrap") {
    useWrapper = true
    tasks.addAll(listOf(":cli:installDist", ":daemon:installDist"))
}

// Unit tests only. The Gherkin suite is a separate task and a separate workflow.
task<GradleTask>("test") {
    useWrapper = true
    extraArgs.addAll(listOf("-x", ":integration-tests:test"))
    tasks.add("test")
}

// The Gherkin suite end to end: pipeline loading, scheduling, task modules, daemon/CLI wire
// and renderers. Linux-only in CI because the scenarios drive POSIX shells and signals.
//
// Do not put `--tests` in extraArgs: Gradle options precede task names, and a task option
// after them is parsed as a global option. Filtering is unnecessary here anyway — the module
// contains only the Cucumber runner.
task<GradleTask>("gherkin") {
    useWrapper = true
    tasks.add(":integration-tests:test")
}

// What "green" means before a release: unit tests, the Gherkin suite, one merged report and
// the per-module 80% line-coverage gate. `./gradlew coverage` is exactly this task.
task<GradleTask>("coverage") {
    useWrapper = true
    tasks.add("coverage")
}

// Unit tests plus the Gherkin suite, without the coverage gate. Useful when a change is
// expected to move coverage and the threshold would only be re-measured in CI.
task<GradleTask>("verify") {
    useWrapper = true
    tasks.add("test")
    dependsOn("gherkin")
}

/**
 * Smoke-test the bundled CLI this checkout built, not the Gradle test JVM.
 *
 * `:dist:stageBundle` produces the same `bin/` + `lib/` tree the archives and container ship,
 * without touching the installDist the running daemon is using. This catches packaging and
 * resource problems the unit tests cannot see (for example, a skill resource that never made
 * it into the jar).
 */
class LocalCliSmoke(name: String) : Task<NoInputs, NoOutputs>(name) {
    override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
    override fun buildOutputs() = NoOutputs()

    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<NoOutputs> {
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val binary = context.projectDir.resolve(
            if (windows) "dist/build/bundle/bin/kartographer.bat" else "dist/build/bundle/bin/kartographer"
        )
        if (!Files.exists(binary)) {
            return failure(
                IllegalStateException(
                    "No local bundle at $binary. Run 'karto run stage-bundle' first."
                )
            )
        }

        val checks = listOf(
            listOf("--help"),
            listOf("doctor"),
            listOf("skills", "--list"),
        )
        for (args in checks) {
            val result = context.executeBash {
                command(binary.toString())
                args(args)
            }
            if (result is ExecutionResult.Failure) {
                return failure(
                    IllegalStateException(
                        "Local CLI smoke check '${args.joinToString(" ")}' failed; " +
                            "run it by hand to see the output."
                    )
                )
            }
        }
        return success()
    }
}

// Stage the distributable bundle and then validate it, so the smoke test cannot pass against
// a stale binary.
task<GradleTask>("stage-bundle") {
    useWrapper = true
    tasks.add(":dist:stageBundle")
}

task<LocalCliSmoke>("local-smoke") {
    dependsOn("stage-bundle")
}
