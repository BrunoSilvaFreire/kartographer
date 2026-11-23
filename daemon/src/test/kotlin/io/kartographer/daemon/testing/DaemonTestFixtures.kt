package io.kartographer.daemon.testing

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.NoInputs
import io.kartographer.core.model.OutputSet
import io.kartographer.core.model.Task
import io.kartographer.daemon.project.LoadedProject
import io.kartographer.daemon.project.ProjectFingerprint
import io.kartographer.core.model.Node
import io.kartographer.core.plugins.PluginLoader
import io.kartographer.dsl.NodeRegistry
import java.io.File

/**
 * Small task types and project construction helpers shared by the daemon unit tests.
 *
 * The real loader compiles Kotlin scripts, which costs seconds and hides the run path behind a
 * compiler. These fixtures build a [LoadedProject] straight from a [NodeRegistry] so a run's
 * event/stream behaviour can be tested in milliseconds.
 */

class SampleOutputs : OutputSet() {
    val endpoint = output<String>("endpoint")
    val token = output<String>("token", secret = true)
}

open class SampleTask(name: String) : Task<NoInputs, SampleOutputs>(name) {
    /** Written by test bodies and copied into the outputs the scheduler sees. */
    val sampleOutputs = SampleOutputs()
    var endpointValue: String? = null
    var tokenValue: String? = null
    var body: (suspend (ExecutionContext) -> Unit)? = null

    override suspend fun buildInputs(context: ExecutionContext) = NoInputs()

    // A fresh set each call: the scheduler may bind the set it receives, and a task cannot
    // set a bound output.
    override fun buildOutputs(): SampleOutputs = SampleOutputs()

    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<SampleOutputs> {
        body?.invoke(context)
        val outputs = SampleOutputs()
        endpointValue?.let { outputs.endpoint.set(it) }
        tokenValue?.let { outputs.token.set(it) }
        return ExecutionResult.Success(outputs)
    }
}

class ElevatedSampleTask(name: String) : SampleTask(name) {
    override val requiresElevation: Boolean get() = true
}

class FailingSampleTask(name: String) : SampleTask(name) {
    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<SampleOutputs> =
        ExecutionResult.Failure(IllegalStateException("fixture failure"), 9, sampleOutputs)
}

class UpToDateSampleTask(name: String) : SampleTask(name) {
    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<SampleOutputs> =
        ExecutionResult.UpToDate(sampleOutputs)
}

class ThrowingConstructorTask(name: String) : SampleTask(name) {
    init {
        error("fixture constructor failure")
    }
}

/** Deliberately has no `(String)` constructor, to exercise the reflection guard. */
class NoStringConstructorTask : SampleTask("no-string-constructor")

/**
 * Builds a loaded project from nodes without running the Kotlin compiler.
 *
 * A real `karto.kts` is written only so the fingerprint has something to point at.
 */
fun loadedProject(dir: File, vararg nodes: Node): LoadedProject {
    dir.mkdirs()
    val registry = NodeRegistry()
    nodes.forEach { registry.register(it) }
    val script = File(dir, "karto.kts").apply { writeText("// fixture\n") }
    val pluginSet = PluginLoader.createProjectSet()
    val fingerprint = ProjectFingerprint.of(script, dir, pluginSet.getPluginJars())
    return LoadedProject(dir, script.absolutePath, registry, pluginSet, fingerprint)
}
