package io.kartographer.plugin

import org.gradle.api.Project
import org.gradle.api.artifacts.Dependency
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class KartoDependenciesExtensionTest {

    private val project: Project = ProjectBuilder.builder().build().also {
        it.pluginManager.apply("java")
    }

    private fun compileOnly(): Set<Dependency> =
        project.configurations.getByName("compileOnly").dependencies

    private fun implementation(): Set<Dependency> =
        project.configurations.getByName("implementation").dependencies

    @Test
    fun `every tool helper adds its module as a compile-only dependency`() {
        val extension = KartoDependenciesExtension(project, "1.2.3")
        val helpers: Map<String, KartoDependenciesExtension.() -> Unit> = mapOf(
            "python" to { python() },
            "apt" to { apt() },
            "containers" to { containers() },
            "go" to { go() },
            "npm" to { npm() },
            "gradle" to { gradle() },
            "proto" to { proto() },
            "flutter" to { flutter() },
            "dart" to { dart() },
            "kubernetes" to { kubernetes() },
            "pulumi" to { pulumi() },
            "ansible" to { ansible() },
            "buf" to { buf() },
            "github" to { github() },
        )

        helpers.forEach { (_, add) -> extension.add() }

        val coordinates = compileOnly().map { "${it.group}:${it.name}:${it.version}" }.toSet()
        assertEquals(
            helpers.keys.map { "io.kartographer:$it:1.2.3" }.toSet(),
            coordinates,
        )
    }

    @Test
    fun `api adds an implementation dependency with the given notation`() {
        val extension = KartoDependenciesExtension(project, "1.2.3")

        extension.api("com.example:library:4.5.6")

        val added = implementation().single()
        assertEquals("com.example", added.group)
        assertEquals("library", added.name)
        assertEquals("4.5.6", added.version)
        assertEquals(0, compileOnly().count { it.name == "library" })
    }

    @Test
    fun `each helper uses the version it was constructed with`() {
        val extension = KartoDependenciesExtension(project, "9.9.9-alpha")

        extension.python()

        assertEquals("9.9.9-alpha", compileOnly().single { it.name == "python" }.version)
    }
}
