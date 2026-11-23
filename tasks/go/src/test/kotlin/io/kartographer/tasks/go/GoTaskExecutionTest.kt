package io.kartographer.tasks.go

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/** Records each command, its environment and working directory; answers with a canned exit code. */
private class GoEnv(private val exit: (String) -> Int = { 0 }) : ExecutionEnvironment {
    val commands = mutableListOf<String>()
    val environments = mutableListOf<Map<String, String>>()
    val workingDirs = mutableListOf<String>()

    override suspend fun execute(
        command: String,
        workingDir: String,
        environment: Map<String, String>,
        requiresElevation: Boolean,
        onStdoutLine: ((String) -> Unit)?,
        onStderrLine: ((String) -> Unit)?
    ): Int {
        commands.add(command)
        environments.add(environment)
        workingDirs.add(workingDir)
        return exit(command)
    }
}

private fun goContext(env: ExecutionEnvironment) = ExecutionContext(
    projectDir = Paths.get("").toAbsolutePath(),
    worker = Worker(WorkerId("test-worker"), capabilities = setOf("go")),
    executionEnvironment = env
)

@Suppress("UNCHECKED_CAST")
private fun <O : io.kartographer.core.model.OutputSet> assertFailure(result: ExecutionResult<O>): ExecutionResult.Failure<O> {
    assertTrue(result is ExecutionResult.Failure<*>, "expected failure but was $result")
    return result as ExecutionResult.Failure<O>
}

class GoSpecTest {

    @Test
    fun `a bare spec is just the binary`() {
        assertEquals("go", GoSpec().buildCommandLine())
        assertEquals("gofmt", GoSpec().apply { goBin = "gofmt" }.buildCommandLine())
    }

    @Test
    fun `command and arguments are appended in order`() {
        val spec = GoSpec().apply {
            goBin = "/usr/local/go/bin/go"
            command = "vet"
            arg("./cmd/...", "./pkg/...")
        }
        assertEquals("/usr/local/go/bin/go vet ./cmd/... ./pkg/...", spec.buildCommandLine())
    }
}

class GoBuildExecutionTest {

    @Test
    fun `defaults build the current directory without an output`() = runBlocking {
        val env = GoEnv()

        val result = GoBuild("build").execute(goContext(env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(listOf("go build ."), env.commands)
    }

    @Test
    fun `tags flags arguments and output are composed in CLI order`() = runBlocking {
        val env = GoEnv()
        val task = GoBuild("build").apply {
            output = "bin/app"
            mainFile = "cmd/app"
            tags += listOf("release", "prod")
            ldflags += listOf("-s", "-w")
            args += "-trimpath"
        }

        val result = task.execute(goContext(env))

        assertTrue(result is ExecutionResult.Success<*>)
        val command = env.commands.single()
        assertTrue(command.startsWith("go build -tags release,prod -ldflags "), "unexpected command: $command")
        assertTrue(command.contains("-s -w"))
        assertTrue(command.endsWith(" -trimpath -o bin/app cmd/app"), "unexpected command: $command")
        assertEquals("bin/app", result.outputs.binary.get())
    }

    @Test
    fun `cross compilation and custom environment reach the process`() = runBlocking {
        val env = GoEnv()
        val task = GoBuild("build").apply {
            goos = "linux"
            goarch = "arm64"
            cgoEnabled = false
            environment["CUSTOM"] = "value"
            environment["GOOS"] = "ignored"
        }

        task.execute(goContext(env))

        val environment = env.environments.single()
        assertEquals("linux", environment["GOOS"])
        assertEquals("arm64", environment["GOARCH"])
        assertEquals("0", environment["CGO_ENABLED"])
        assertEquals("value", environment["CUSTOM"])
    }

    @Test
    fun `cgo enabled is rendered as 1`() = runBlocking {
        val env = GoEnv()
        GoBuild("build").apply { cgoEnabled = true }.execute(goContext(env))

        assertEquals("1", env.environments.single()["CGO_ENABLED"])
    }

    @Test
    fun `a failing build preserves the exit code`() = runBlocking {
        val env = GoEnv { 2 }
        val task = GoBuild("build").apply { output = "bin/app" }

        val failure = assertFailure(task.execute(goContext(env)))

        assertEquals(2, failure.exitCode)
        assertTrue(failure.error.message!!.contains("go build -o bin/app ."))
    }

    @Test
    fun `build inputs carry the configured values`() = runBlocking {
        val task = GoBuild("build").apply {
            goBin = "go1.22"
            output = "bin/app"
            mainFile = "main.go"
            tags += "dev"
            ldflags += "-s"
            args += "-race"
            environment["A"] = "B"
        }

        val inputs = task.buildInputs(goContext(GoEnv()))

        assertEquals("go1.22", inputs.goBin)
        assertEquals("bin/app", inputs.output)
        assertEquals("main.go", inputs.mainFile)
        assertEquals(listOf("dev"), inputs.tags)
        assertEquals(listOf("-s"), inputs.ldflags)
        assertEquals(listOf("-race"), inputs.args)
        assertEquals(mapOf("A" to "B"), inputs.environment)
    }
}

class GoRunExecutionTest {

    @Test
    fun `run defaults to the current package`() = runBlocking {
        val env = GoEnv()

        GoRun("run").execute(goContext(env))

        assertEquals(listOf("go run ."), env.commands)
    }

    @Test
    fun `run composes tags target and program arguments`() = runBlocking {
        val env = GoEnv()
        val task = GoRun("run").apply {
            target = "./cmd/server"
            tags += "dev"
            args += listOf("--port", "8080")
            environment["LOG_LEVEL"] = "debug"
        }

        task.execute(goContext(env))

        assertEquals(listOf("go run -tags dev ./cmd/server --port 8080"), env.commands)
        assertEquals("debug", env.environments.single()["LOG_LEVEL"])
    }
}

class GoFormatExecutionTest {

    @Test
    fun `gofmt writes the default target`() = runBlocking {
        val env = GoEnv()

        GoFormat("format").execute(goContext(env))

        assertEquals(listOf("gofmt -w ."), env.commands)
    }

    @Test
    fun `gofmt writes every configured target`() = runBlocking {
        val env = GoEnv()
        val task = GoFormat("format").apply {
            goBin = "/usr/bin/gofmt"
            targets.clear()
            targets += listOf("main.go", "internal")
        }

        task.execute(goContext(env))

        assertEquals(listOf("/usr/bin/gofmt -w main.go internal"), env.commands)
    }

    @Test
    fun `go fmt uses the go binary`() = runBlocking {
        val env = GoEnv()

        GoPackageFormat("format").execute(goContext(env))

        assertEquals(listOf("go fmt ./..."), env.commands)
    }

    @Test
    fun `go fmt accepts custom targets`() = runBlocking {
        val env = GoEnv()
        val task = GoPackageFormat("format").apply {
            goBin = "go1.22"
            targets.clear()
            targets += "./cmd/..."
        }

        task.execute(goContext(env))

        assertEquals(listOf("go1.22 fmt ./cmd/..."), env.commands)
    }
}

class GoCoverageExecutionTest {

    @Test
    fun `coverage runs the profile and then renders html`() = runBlocking {
        val env = GoEnv()

        GoCoverage("coverage").execute(goContext(env))

        assertEquals(
            listOf(
                "go test -v -coverprofile=coverage.out ./...",
                "go tool cover -html=coverage.out -o coverage.html"
            ),
            env.commands
        )
    }

    @Test
    fun `custom packages and files are honoured`() = runBlocking {
        val env = GoEnv()
        val task = GoCoverage("coverage").apply {
            goBin = "go1.22"
            packages.clear()
            packages += listOf("./cmd/...", "./pkg/...")
            profile = "build/cover.out"
            html = "build/cover.html"
        }

        task.execute(goContext(env))

        assertEquals("go1.22 test -v -coverprofile=build/cover.out ./cmd/... ./pkg/...", env.commands[0])
        assertEquals("go1.22 tool cover -html=build/cover.out -o build/cover.html", env.commands[1])
    }

    @Test
    fun `a failing test run stops before rendering`() = runBlocking {
        val env = GoEnv { 1 }

        val result = GoCoverage("coverage").execute(goContext(env))

        assertTrue(result is ExecutionResult.Failure<*>)
        assertEquals(1, env.commands.size)
    }
}

class GolangCiLintExecutionTest {

    @Test
    fun `lint defaults to the whole module`() = runBlocking {
        val env = GoEnv()

        GolangCiLint("lint").execute(goContext(env))

        assertEquals(listOf("golangci-lint run ./..."), env.commands)
    }

    @Test
    fun `lint accepts a custom executable and targets`() = runBlocking {
        val env = GoEnv()
        val task = GolangCiLint("lint").apply {
            executable = "bin/golangci-lint"
            targets.clear()
            targets += listOf("./cmd/...", "./internal/...")
        }

        task.execute(goContext(env))

        assertEquals(listOf("bin/golangci-lint run ./cmd/... ./internal/..."), env.commands)
    }
}

class GoTestExecutionTest {

    @Test
    fun `test defaults to the whole module`() = runBlocking {
        val env = GoEnv()

        GoTest("test").execute(goContext(env))

        assertEquals(listOf("go test ./..."), env.commands)
    }

    @Test
    fun `test passes the configured package list`() = runBlocking {
        val env = GoEnv()
        val task = GoTest("test").apply {
            packages.clear()
            packages += listOf("./cmd/...", "./pkg/...")
        }

        task.execute(goContext(env))

        assertEquals(listOf("go test ./cmd/... ./pkg/..."), env.commands)
    }

    @Test
    fun `a failing test run is a failure result`() = runBlocking {
        val env = GoEnv { 1 }

        val failure = assertFailure(GoTest("test").execute(goContext(env)))

        assertEquals(1, failure.exitCode)
    }
}

class GoModExecutionTest {

    @Test
    fun `mod defaults to tidy`() = runBlocking {
        val env = GoEnv()

        GoMod("mod").execute(goContext(env))

        assertEquals(listOf("go mod tidy"), env.commands)
    }

    @Test
    fun `mod runs the configured action`() = runBlocking {
        val env = GoEnv()
        GoMod("mod").apply { action = "download" }.execute(goContext(env))

        assertEquals(listOf("go mod download"), env.commands)
    }

    @Test
    fun `a failing mod run is a failure result`() = runBlocking {
        val env = GoEnv { 3 }

        val failure = assertFailure(GoMod("mod").execute(goContext(env)))

        assertEquals(3, failure.exitCode)
    }
}
