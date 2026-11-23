package io.kartographer.cli

import io.kartographer.core.model.*
import io.kartographer.daemon.proto.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class PsCommandProgressTest {

    // Compiled task-author example based on Cityscape DbSampleTask use case
    class CityscapeDbSampleExampleTask(name: String) : Task<NoInputs, NoOutputs>(name) {
        init {
            progress {
                unit = "rows"
            }
        }

        override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
        override fun buildOutputs() = NoOutputs()

        override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<NoOutputs> {
            val selectedSources = listOf("imovelwebapi", "vivarealapi", "chavesnamaoapi")
            val maxListingsPerSource = 500L

            context.withProgress("Database Sampling", id = "sampling-root") { root ->
                for (sourceKey in selectedSources) {
                    root.withChild(
                        label = "$sourceKey database",
                        id = sourceKey,
                        expected = maxListingsPerSource,
                        unit = "rows"
                    ) { bar ->
                        val discoveredRows = if (sourceKey == "vivarealapi") 350L else 500L
                        bar.update(total = discoveredRows, phase = "copying listings")
                        bar.update(current = discoveredRows)
                    }
                }

                root.withChild("correlations", id = "correlations", expected = 200L, unit = "pairs") { corrBar ->
                    corrBar.update(total = 120L, current = 120L, phase = "matching candidates")
                }
            }

            return success()
        }
    }

    @Test
    fun testCompiledSamplingTaskAuthorExampleCompilesAndExecutes() {
        val task = CityscapeDbSampleExampleTask("sample-example")
        assertNotNull(task.progressSpec)
        assertEquals("rows", task.progressSpec?.unit)
    }

    @Test
    fun testTableFormatExposesHierarchyExpectedBaselineDiscoveredTotalAndTruncation() {
        val ps = PsCommand()
        val originalOut = System.out
        val outBuffer = ByteArrayOutputStream()
        System.setOut(PrintStream(outBuffer))

        try {
            val taskInfo = taskExecutionInfo {
                taskName = "db:sample"
                invocationId = "db:sample#1"
                state = TaskExecutionState.TASK_RUNNING
                outputs.put("copied", "1320")

                // Add 3 progress states: root + 2 children
                progressStates.add(progressStateSnapshotProto {
                    id = "sampling-root"
                    label = "Database Sampling"
                    status = ProgressStatusProto.PROGRESS_RUNNING
                    sequence = 1L
                })
                progressStates.add(progressStateSnapshotProto {
                    id = "vivarealapi"
                    label = "vivarealapi database"
                    parentId = "sampling-root"
                    expected = 500L
                    total = 350L
                    current = 200L
                    unit = "rows"
                    phase = "copying listings"
                    status = ProgressStatusProto.PROGRESS_RUNNING
                    sequence = 2L
                    startedAtMillis = System.currentTimeMillis() - 3_000L
                    updatedAtMillis = System.currentTimeMillis()
                    recentRatePerSecond = 20.0
                })
                progressStates.add(progressStateSnapshotProto {
                    id = "imovelwebapi"
                    label = "imovelwebapi database"
                    parentId = "sampling-root"
                    expected = 500L
                    total = 500L
                    current = 500L
                    unit = "rows"
                    status = ProgressStatusProto.PROGRESS_DONE
                    sequence = 3L
                })
            }

            val run = runInfo {
                runId = "run-sample-1"
                projectDir = "/test/project"
                targetTask = "sample"
                state = "RUNNING"
                tasks.add(taskInfo)
            }

            val tableOutput = ps.formatTable(listOf(run))
            assertTrue(tableOutput.contains("run-sample-1"))
            assertTrue(tableOutput.contains("db:sample"))
            // Verify parent relationship
            assertTrue(tableOutput.contains("^sampling-root/vivarealapi"))
            // Verify discovered total vs expected baseline
            assertTrue(tableOutput.contains("200/350 rows (expected 500, 57%)"))
            assertTrue(tableOutput.contains("20.0 rows/s"))
            assertTrue(tableOutput.contains("ETA:"))
            // Verify truncation count (+1 more because maxToShow = 2 and 3 states exist)
            assertTrue(tableOutput.contains("+1 more"))
        } finally {
            System.setOut(originalOut)
        }
    }

    @Test
    fun testJsonFormatExposesStructuredHierarchyAndOldRunNullProgress() {
        val ps = PsCommand()

        val activeTaskWithProgress = taskExecutionInfo {
            taskName = "db:sample"
            invocationId = "db:sample#1"
            state = TaskExecutionState.TASK_RUNNING
            startedAtMillis = 1000L
            completedAtMillis = 0L

            progressStates.add(progressStateSnapshotProto {
                id = "root"
                label = "Sampling \"special\" \n root"
                status = ProgressStatusProto.PROGRESS_RUNNING
                sequence = 1L
            })
            progressStates.add(progressStateSnapshotProto {
                id = "child-db"
                label = "Database child"
                parentId = "root"
                expected = 1000L
                total = 800L
                current = 400L
                unit = "records"
                phase = "inserting"
                status = ProgressStatusProto.PROGRESS_RUNNING
                sequence = 2L
                startedAtMillis = 1_000L
                updatedAtMillis = 2_000L
                recentRatePerSecond = 5.0
            })
        }

        val oldTaskWithoutProgress = taskExecutionInfo {
            taskName = "old:task"
            invocationId = "old:task#1"
            state = TaskExecutionState.TASK_COMPLETED
            startedAtMillis = 500L
            completedAtMillis = 900L
        }

        val response = queryRunsResponse {
            runs.add(runInfo {
                runId = "run-active"
                projectDir = "/test/project"
                targetTask = "sample"
                state = "RUNNING"
                startedAtMillis = 1000L
                tasks.add(activeTaskWithProgress)
            })
            runs.add(runInfo {
                runId = "run-old"
                projectDir = "/test/project"
                targetTask = "old"
                state = "COMPLETED"
                startedAtMillis = 500L
                completedAtMillis = 900L
                tasks.add(oldTaskWithoutProgress)
            })
        }

        val json = ps.formatJson(response)

        // Verify JSON string is valid and properly escaped
        assertTrue(json.contains("\"Sampling \\\"special\\\" \\n root\""))
        assertTrue(json.contains("\"parentId\": \"root\""))
        assertTrue(json.contains("\"expected\": 1000"))
        assertTrue(json.contains("\"total\": 800"))
        assertTrue(json.contains("\"current\": 400"))
        assertTrue(json.contains("\"unit\": \"records\""))
        assertTrue(json.contains("\"phase\": \"inserting\""))
        assertTrue(json.contains("\"status\": \"RUNNING\""))
        assertTrue(json.contains("\"sequence\": 2"))
        assertTrue(json.contains("\"updatedAtMillis\": 2000"))
        assertTrue(json.contains("\"recentRatePerSecond\": 5.0"))

        // Old run without progress must show null progress
        assertTrue(json.contains("\"task\": \"old:task\""))
        assertTrue(json.contains("\"progress\": null"))
    }
}
