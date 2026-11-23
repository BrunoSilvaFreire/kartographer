package io.kartographer.daemon.project

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.NoInputs
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.daemon.testing.loadedProject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

private class CompletableTask(name: String) : Task<NoInputs, NoOutputs>(name) {
    val environment = property<String> { set("") }.withCLI("env", "Environment") {
        completeWith("dev", "prod")
    }
    val service = property<String> { set("") }.withCLI("service", "Service") {
        completeWith { listOf("api", "worker") }
    }
    val broken = property<String> { set("") }.withCLI("broken", "Fails") {
        completeWith { throw IllegalStateException("provider exploded") }
    }
    val plain = property<String> { set("") }.withCLI("plain", "No provider")

    override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
    override fun buildOutputs() = NoOutputs()
    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) = success()
}

class CompletionResolverTest {

    private fun withProject(block: suspend (LoadedProject) -> Unit) = runBlocking {
        val dir = createTempDir()
        try {
            val deploy = CompletableTask("deploy")
            val setup = CompletableTask("setup").apply { dependsOn(deploy) }
            val project = loadedProject(dir, deploy, setup)
            try {
                block(project)
            } finally {
                project.retire()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createTempDir(): File =
        kotlin.io.path.createTempDirectory("karto-completion").toFile()

    @Test
    fun `completes task names outside a run command`() = withProject { project ->
        assertEquals(
            listOf("deploy", "setup"),
            CompletionResolver.complete(project, listOf("karto", ""), 1)
        )
        assertEquals(
            listOf("setup"),
            CompletionResolver.complete(project, listOf("karto", "s"), 1)
        )
        assertEquals(
            emptyList<String>(),
            CompletionResolver.complete(project, listOf("karto", "zzz"), 1)
        )
    }

    @Test
    fun `completes the task name while it is still being typed`() = withProject { project ->
        assertEquals(
            listOf("setup"),
            CompletionResolver.complete(project, listOf("karto", "run", "set"), 2)
        )
        // An empty word in the task position offers every task name.
        assertEquals(
            listOf("deploy", "setup"),
            CompletionResolver.complete(project, listOf("karto", "run", ""), 2)
        )
        // A flag is not a task name, so nothing matches the prefix.
        assertEquals(
            emptyList<String>(),
            CompletionResolver.complete(project, listOf("karto", "run", "--dry-run"), 2)
        )
    }

    @Test
    fun `completes flags from the whole dependency closure`() = withProject { project ->
        val flags = CompletionResolver.complete(project, listOf("karto", "run", "setup", "--"), 3)
        assertEquals(listOf("--env", "--service", "--broken", "--plain"), flags)
    }

    @Test
    fun `completes literal and dynamic values for a flag`() = withProject { project ->
        assertEquals(
            listOf("dev"),
            CompletionResolver.complete(project, listOf("karto", "run", "deploy", "--env", "d"), 4)
        )
        assertEquals(
            listOf("worker"),
            CompletionResolver.complete(project, listOf("karto", "run", "deploy", "--service", "w"), 4)
        )
    }

    @Test
    fun `a provider that throws offers nothing and a flag without one offers nothing`() = withProject { project ->
        assertEquals(
            emptyList<String>(),
            CompletionResolver.complete(project, listOf("karto", "run", "deploy", "--broken", ""), 4)
        )
        assertEquals(
            emptyList<String>(),
            CompletionResolver.complete(project, listOf("karto", "run", "deploy", "--plain", ""), 4)
        )
    }

    @Test
    fun `unknown tasks and plain words produce no candidates`() = withProject { project ->
        assertEquals(
            emptyList<String>(),
            CompletionResolver.complete(project, listOf("karto", "run", "ghost", "--"), 3)
        )
        assertEquals(
            emptyList<String>(),
            CompletionResolver.complete(project, listOf("karto", "run", "deploy", "word"), 3)
        )
        assertTrue(CompletionResolver.complete(project, emptyList(), 0) == listOf("deploy", "setup"))
    }
}
