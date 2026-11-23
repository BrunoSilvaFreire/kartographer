package io.kartographer.plugin

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KartographerPluginTest {

    private fun newProject(): Project = ProjectBuilder.builder().build()

    private fun expectedPluginVersion(): String =
        KartographerPlugin::class.java.`package`?.implementationVersion ?: "0.1.0-SNAPSHOT"

    @Test
    fun `applying the plugin applies the Kotlin JVM plugin`() {
        val project = newProject()

        project.pluginManager.apply(KartographerPlugin::class.java)

        assertTrue(project.plugins.hasPlugin("org.jetbrains.kotlin.jvm"))
    }

    @Test
    fun `applying the plugin registers the karto dependencies extension`() {
        val project = newProject()

        project.pluginManager.apply(KartographerPlugin::class.java)

        val extension = project.dependencies.extensions.findByName("karto")
        assertNotNull(extension)
        assertTrue(extension is KartoDependenciesExtension)
    }

    @Test
    fun `applying the plugin registers local and central repositories`() {
        val project = newProject()

        project.pluginManager.apply(KartographerPlugin::class.java)

        val names = project.repositories.map { it.name }
        assertTrue("MavenLocal" in names, "repositories were $names")
        assertTrue("MavenRepo" in names, "repositories were $names")
        assertEquals(2, project.repositories.size)
    }

    @Test
    fun `applying the plugin adds core as a compile-only dependency at the plugin version`() {
        val project = newProject()

        project.pluginManager.apply(KartographerPlugin::class.java)

        val core = project.configurations.getByName("compileOnly").dependencies
            .single { it.group == "io.kartographer" && it.name == "core" }
        assertEquals(expectedPluginVersion(), core.version)
    }

    @Test
    fun `the extension created by the plugin resolves dependencies at the plugin version`() {
        val project = newProject()
        project.pluginManager.apply(KartographerPlugin::class.java)
        val extension = project.dependencies.extensions.getByName("karto") as KartoDependenciesExtension

        extension.go()

        val go = project.configurations.getByName("compileOnly").dependencies
            .single { it.group == "io.kartographer" && it.name == "go" }
        assertEquals(expectedPluginVersion(), go.version)
    }

    @Test
    fun `the published plugin descriptor points at this implementation class`() {
        val descriptor = KartographerPlugin::class.java.classLoader
            .getResourceAsStream("META-INF/gradle-plugins/io.kartographer.plugin.properties")
        assertNotNull(descriptor, "plugin descriptor for id io.kartographer.plugin is missing")
        val properties = java.util.Properties().apply { descriptor!!.use { load(it) } }
        assertEquals(
            "io.kartographer.plugin.KartographerPlugin",
            properties.getProperty("implementation-class"),
        )
    }
}
