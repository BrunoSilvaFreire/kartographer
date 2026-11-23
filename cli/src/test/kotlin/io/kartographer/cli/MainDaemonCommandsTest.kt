package io.kartographer.cli

import io.kartographer.daemon.proto.TaskLifecycle
import io.kartographer.daemon.proto.describeProjectResponse
import io.kartographer.daemon.proto.propertyInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MainDaemonCommandsTest : DaemonCommandTest() {

    @Test
    fun `tasks renders groups, services, properties and dependencies`() {
        answerDescribe(
            node(
                name = "prod/containers/push",
                propertyList = listOf(
                    propertyInfo {
                        name = "version"
                        cliName = "version"
                    },
                    propertyInfo {
                        name = "internal"
                        cliName = ""
                    }
                ),
                dependencyList = listOf("builder", "tester")
            ),
            node(name = "builder", type = "Group", isTask = false),
            node(name = "watcher", lifecycle = TaskLifecycle.TASK_SERVICE)
        )

        run("tasks")

        val text = stdout()
        assertTrue(text.contains("FULL TASK NAME"))
        assertTrue(text.contains("prod/containers/push"))
        assertTrue(text.contains("--version"))
        assertTrue(text.contains("group"))
        assertTrue(text.contains("service"))
        assertTrue(text.contains("builder, tester"))
    }

    @Test
    fun `tasks reports an empty pipeline`() {
        answerDescribe()
        run("tasks")
        assertTrue(stdout().contains("No tasks registered."))
    }

    @Test
    fun `graph prints dependencies with their condition`() {
        answerDescribe(
            node(name = "build"),
            node(name = "deploy"),
            graphNodes = listOf(
                resolved("build"),
                resolved(
                    "deploy",
                    dependencyList = listOf("build#1" to "COMPLETED", "build#2" to "READY")
                )
            )
        )

        run("graph")

        val text = stdout()
        assertTrue(text.contains("Task Dependency Graph:"))
        assertTrue(text.contains("  build"))
        assertTrue(text.contains("deploy -> [build (completed), build (ready)]"))
    }

    @Test
    fun `graph reports an empty pipeline`() {
        answerDescribe()
        run("graph")
        assertTrue(stdout().contains("No tasks registered."))
    }

    @Test
    fun `graph surfaces a validation error`() {
        daemon.onDescribeProject = {
            describeProjectResponse {
                nodes.add(node(name = "a"))
                graphError = "cycle: a -> b -> a"
            }
        }

        assertEquals(1, exitCodeOf("graph"))
        assertTrue(stderr().contains("cycle: a -> b -> a"))
    }

    @Test
    fun `project loading failures are reported`() {
        daemon.onDescribeProject = { throw IllegalStateException("pipeline did not compile") }

        assertEquals(1, exitCodeOf("tasks"))
        assertTrue(stderr().contains("Error loading pipeline:"))
    }

    @Test
    fun `preferences prints the stored renderer choice`() {
        // Preferences are per-user; asserting the output shape keeps the test independent of
        // whatever the developer (or a previous test) stored.
        run("preferences")
        assertTrue(stdout().trim().startsWith("ui="))
    }

    @Test
    fun `preferences rejects an unknown renderer`() {
        org.junit.jupiter.api.Assertions.assertThrows(com.github.ajalt.clikt.core.UsageError::class.java) {
            run("preferences", "--ui", "unknown")
        }
    }
}
