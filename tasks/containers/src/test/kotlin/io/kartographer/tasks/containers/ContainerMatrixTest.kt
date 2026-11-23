package io.kartographer.tasks.containers

import io.kartographer.core.model.Task
import io.kartographer.core.model.TaskId
import io.kartographer.core.Property
import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.InputSet
import io.kartographer.core.model.OutputSet
import io.kartographer.core.model.SemaphoreHandle
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import io.kartographer.dsl.NodeRegistry
import io.kartographer.dsl.TaskRegistry
import io.kartographer.dsl.group
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContainerMatrixTest {

    private val images = listOf(
        ContainerImage("dependencies", "containers/dependencies/Containerfile"),
        ContainerImage("playwright", "containers/playwright/Containerfile", deps = listOf("dependencies")),
        ContainerImage("vivarealapi", "sources/vivarealapi/Containerfile", deps = listOf("playwright")),
    )

    private fun build(
        requireImmutableTag: Boolean = false,
        releaseTag: String = "v1.2.3",
        images: List<ContainerImage> = this.images,
        maxConcurrentBuilds: Int = 2,
    ): NodeRegistry {
        val registry = NodeRegistry()
        TaskRegistry.withRegistry(registry) {
            group("prod") {
                group("containers") {
                    containerMatrix(
                        images = images,
                        registry = "harbor.lunari.studio",
                        namespace = "cityscape",
                        releaseTag = releaseTag,
                        client = ContainerClient.NERDCTL_ROOTFUL,
                        platforms = listOf("linux/amd64"),
                        requireImmutableTag = requireImmutableTag,
                        maxConcurrentBuilds = maxConcurrentBuilds,
                    )
                }
            }
        }
        return registry
    }

    private fun NodeRegistry.deps(path: String): Set<String> =
        (nodes.getValue(TaskId(path)) as Task<*, *>).dependencyObjects.map { it.name }.toSet()

    @Test
    fun `registers a build and a push per image under the env-first path`() {
        val registry = build()

        for (image in listOf("dependencies", "playwright", "vivarealapi")) {
            assertTrue(registry.nodes.containsKey(TaskId("prod/containers/build/$image")), "build/$image")
            assertTrue(registry.nodes.containsKey(TaskId("prod/containers/push/$image")), "push/$image")
        }
    }

    @Test
    fun `every build shares one capped buildkit resource`() {
        val registry = build(maxConcurrentBuilds = 3)

        for (image in listOf("dependencies", "playwright", "vivarealapi")) {
            val task = registry.nodes.getValue(TaskId("prod/containers/build/$image")) as Task<*, *>
            assertEquals(
                setOf(SemaphoreHandle(CONTAINER_BUILD_RESOURCE, 3)),
                task.semaphores,
                "build/$image should hold the shared buildkit resource",
            )
        }
    }

    @Test
    fun `the buildkit resource defaults to two concurrent builds`() {
        val registry = build()

        val task = registry.nodes.getValue(TaskId("prod/containers/build/playwright")) as Task<*, *>

        assertEquals(setOf(SemaphoreHandle(CONTAINER_BUILD_RESOURCE, 2)), task.semaphores)
    }

    @Test
    fun `pushes are not capped by the build resource`() {
        val registry = build()

        val push = registry.nodes.getValue(TaskId("prod/containers/push/playwright")) as Task<*, *>

        assertTrue(push.semaphores.isEmpty(), "push should not wait on the build resource")
    }

    @Test
    fun `image deps become build dependencies`() {
        val registry = build()

        assertTrue("prod/containers/build/dependencies" in registry.deps("prod/containers/build/playwright"))
        assertTrue("prod/containers/build/playwright" in registry.deps("prod/containers/build/vivarealapi"))
        // Transitive only — not restated on the far end.
        assertFalse("prod/containers/build/dependencies" in registry.deps("prod/containers/build/vivarealapi"))
    }

    @Test
    fun `each push depends on its own build as a plain dependency`() {
        val registry = build()

        assertEquals(
            setOf("prod/containers/build/vivarealapi"),
            registry.deps("prod/containers/push/vivarealapi"),
        )
    }

    @Test
    fun `a push reads the default build invocation, not a duplicate parametrized one`() {
        val registry = build()

        val push = registry.nodes.getValue(TaskId("prod/containers/push/vivarealapi")) as ContainerPush
        // A parametrized dependency would mint `push/...->build/...#1`; the push must
        // read the single, shared build invocation so it cannot run the build twice.
        assertEquals("prod/containers/build/vivarealapi", push.imageRef.producingInvocation!!.id)
    }

    @Test
    fun `push carries the version CLI property like build does`() {
        val registry = build()

        val push = registry.nodes.getValue(TaskId("prod/containers/push/vivarealapi")) as ContainerPush
        val cli = push.registeredProperties.mapNotNull { it.cliName }

        assertTrue("version" in cli, "push should expose --version; got: $cli")
    }

    @Test
    fun `the push group also exposes the version CLI property`() {
        val registry = build()

        val group = registry.nodes.getValue(TaskId("prod/containers/push"))
        val cli = group.registeredProperties.mapNotNull { it.cliName }

        assertTrue("version" in cli, "push group should expose --version; got: $cli")
    }

    @Test
    fun `the release tag guard is registered and gates every build only when required`() {
        val guarded = build(requireImmutableTag = true)
        val guard = "prod/containers/validate_release_tag"

        assertTrue(guarded.nodes.containsKey(TaskId(guard)))
        assertTrue(guard in guarded.deps("prod/containers/build/dependencies"))

        val unguarded = build(requireImmutableTag = false)
        assertFalse(unguarded.nodes.containsKey(TaskId(guard)))
    }

    @Test
    fun `the release tag guard validates the per-run version override`() = runBlocking {
        val registry = build(requireImmutableTag = true, releaseTag = "latest")
        @Suppress("UNCHECKED_CAST")
        val guard = registry.nodes.getValue(TaskId("prod/containers/validate_release_tag"))
            as Task<InputSet, OutputSet>
        @Suppress("UNCHECKED_CAST")
        (guard.registeredProperties.single { it.cliName == "version" } as Property<String>).set("1.1.0")
        val context = ExecutionContext(
            projectDir = java.nio.file.Paths.get("").toAbsolutePath(),
            worker = Worker(WorkerId("test-worker")),
        )

        assertTrue(guard.execute(context, guard.buildInputs(context)) is ExecutionResult.Success)
    }

    @Test
    fun `matrix builds carry the registry name, client, platforms, namespace and build args`() = runBlocking {
        val registry = NodeRegistry()
        TaskRegistry.withRegistry(registry) {
            group("prod") {
                group("containers") {
                    containerMatrix(
                        images = listOf(ContainerImage("app", "app/Containerfile", context = "src", imageName = "published")),
                        registry = "r.example",
                        namespace = "ns",
                        releaseTag = "v1",
                        client = ContainerClient.NERDCTL,
                        platforms = listOf("linux/arm64"),
                        buildArgs = mapOf("FOO" to "bar"),
                    )
                }
            }
        }
        val build = registry.nodes.getValue(TaskId("prod/containers/build/app")) as ContainerBuild
        val context = ExecutionContext(
            projectDir = java.nio.file.Paths.get("").toAbsolutePath(),
            worker = Worker(WorkerId("test-worker")),
        )

        val inputs = build.buildInputs(context)

        assertEquals("r.example/ns/published", inputs.imageName)
        assertEquals("app/Containerfile", inputs.containerfile)
        assertEquals("src", inputs.context)
        assertEquals(listOf("linux/arm64"), inputs.platforms)
        assertEquals(ContainerClient.NERDCTL, inputs.containerClient)
        assertEquals("k8s.io", inputs.namespace)
        assertEquals("v1", inputs.version)
        assertEquals(mapOf("FOO" to "bar"), inputs.buildArgs)
    }

    @Test
    fun `an image depending on one declared after it is rejected`() {
        val outOfOrder = listOf(
            ContainerImage("app", "Dockerfile", deps = listOf("base")),
            ContainerImage("base", "base/Dockerfile"),
        )

        val error = assertThrows(IllegalArgumentException::class.java) {
            build(images = outOfOrder)
        }
        assertTrue(error.message!!.contains("'base'"), error.message)
    }
}
