package io.kartographer.daemon.project

import io.kartographer.core.Property
import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.Group
import io.kartographer.core.model.NoInputs
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.daemon.testing.loadedProject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

private class DescribedTask(name: String) : Task<NoInputs, NoOutputs>(name) {
    val environment = property<String> { set("dev") }.withCLI("env", "Target environment") {
        completeWith("dev", "prod")
    }
    val dynamic = property<String> { set("") }.withCLI("service", "Service name") {
        completeWith { listOf("api", "worker") }
    }
    val plain = property<String> { set("") }.withCLI("plain", "No completions")
    val hidden = property<String> { set("") }

    override val requiresElevation: Boolean get() = true

    override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
    override fun buildOutputs() = NoOutputs()
    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs) = success()
}

class ProjectDescriptionTest {

    @Test
    fun `describes nodes, properties and the resolved graph`(@TempDir dir: File) {
        val task = DescribedTask("deploy")
        val group = Group("release").apply {
            registeredProperties += Property<String>().apply {
                withCLI("mode", "Release mode") { completeWith("fast", "full") }
            }
            registeredProperties += Property<String>()
            dependsOn(task)
        }
        val project = loadedProject(dir, task, group).apply { registry.projectRoot = "service" }

        try {
            val response = ProjectDescription.of(project)
            assertEquals("service", response.projectRoot)
            assertEquals("", response.graphError)
            assertEquals(listOf("deploy", "release"), response.nodesList.map { it.name })

            val deploy = response.nodesList.first { it.name == "deploy" }
            assertTrue(deploy.isTask)
            assertTrue(deploy.requiresElevation)
            assertTrue(deploy.dependenciesList.isEmpty())
            val env = deploy.propertiesList.first { it.name == "environment" }
            assertEquals("env", env.cliName)
            assertEquals("Target environment", env.description)
            assertEquals("String", env.typeName)
            assertEquals(listOf("dev", "prod"), env.literalCompletionsList)
            assertEquals(false, env.hasDynamicCompletions)

            val service = deploy.propertiesList.first { it.name == "dynamic" }
            assertTrue(service.hasDynamicCompletions)

            val release = response.nodesList.first { it.name == "release" }
            assertEquals(false, release.isTask)
            assertEquals("mode", release.propertiesList[0].name)
            assertEquals("fast", release.propertiesList[0].literalCompletionsList.first())
            assertEquals("Unknown", release.propertiesList[1].typeName)
            assertEquals(listOf("deploy"), release.dependenciesList)

            assertTrue(response.graphList.any { it.name == "deploy" })
            assertTrue(response.graphList.first { it.name == "release" }
                .dependenciesList.any { it.displayName == "deploy" })
        } finally {
            project.retire()
        }
    }

    @Test
    fun `a broken dependency graph is reported as a field rather than an error`(@TempDir dir: File) {
        val broken = DescribedTask("broken").apply { dependsOn("missing-node") }
        val project = loadedProject(dir, broken)

        try {
            val response = ProjectDescription.of(project)
            assertEquals(listOf("broken"), response.nodesList.map { it.name })
            assertTrue(response.graphError.isNotBlank())
            assertEquals(0, response.graphCount)
        } finally {
            project.retire()
        }
    }

    @Test
    fun `executionSet walks both declared and named dependencies`(@TempDir dir: File) {
        val a = DescribedTask("a")
        val b = DescribedTask("b").apply { dependsOn(a) }
        val c = DescribedTask("c").apply { dependsOn("b") }
        val project = loadedProject(dir, a, b, c)

        try {
            assertEquals(setOf(a, b, c), ProjectDescription.executionSet(project, c))
        } finally {
            project.retire()
        }
    }
}
