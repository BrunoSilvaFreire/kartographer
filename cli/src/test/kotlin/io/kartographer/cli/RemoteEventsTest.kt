package io.kartographer.cli

import io.kartographer.core.model.*
import io.kartographer.daemon.proto.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RemoteEventsTest {

    @Test
    fun testTaskProgressWireRoundTrip() {
        val snapshot = ProgressStateSnapshot(
            id = "child-1",
            label = "Downloading source",
            parentId = "root-progress",
            expected = 1000L,
            total = 800L,
            current = 400L,
            unit = "KB",
            phase = "transferring",
            status = ProgressStatus.RUNNING,
            sequence = 5L,
            startedAtMillis = 123456789L,
            updatedAtMillis = 123457789L,
            recentRatePerSecond = 12.5
        )

        val protoSnapshot = RemoteEvents.toProto(snapshot)
        assertEquals(123456789L, protoSnapshot.startedAtMillis)
        assertEquals(123457789L, protoSnapshot.updatedAtMillis)
        assertEquals(12.5, protoSnapshot.recentRatePerSecond)
        assertTrue(protoSnapshot.hasParentId())
        assertEquals("root-progress", protoSnapshot.parentId)
        assertTrue(protoSnapshot.hasExpected())
        assertEquals(1000L, protoSnapshot.expected)
        assertTrue(protoSnapshot.hasTotal())
        assertEquals(800L, protoSnapshot.total)
        assertTrue(protoSnapshot.hasCurrent())
        assertEquals(400L, protoSnapshot.current)
        assertTrue(protoSnapshot.hasUnit())
        assertEquals("KB", protoSnapshot.unit)
        assertTrue(protoSnapshot.hasPhase())
        assertEquals("transferring", protoSnapshot.phase)
        assertEquals(ProgressStatusProto.PROGRESS_RUNNING, protoSnapshot.status)
        assertEquals(5L, protoSnapshot.sequence)

        val decodedSnapshot = RemoteEvents.fromProto(protoSnapshot)
        assertEquals(snapshot, decodedSnapshot)

        // Build server message
        val serverMsg = runServerMessage {
            taskProgress = taskProgress {
                task = "sample-task"
                invocationId = "sample-task#1"
                stateId = "child-1"
                parentId = "root-progress"
                status = ProgressStatusProto.PROGRESS_RUNNING
                this.snapshot = protoSnapshot
            }
        }

        val event = RemoteEvents.toExecutionEvent(serverMsg)
        assertNotNull(event)
        assertTrue(event is ExecutionEvent.TaskProgress)
        val progressEvent = event as ExecutionEvent.TaskProgress
        assertEquals("sample-task", progressEvent.task.name)
        assertEquals("sample-task#1", progressEvent.invocationId)
        assertEquals("child-1", progressEvent.stateId)
        assertEquals("root-progress", progressEvent.parentId)
        assertEquals(ProgressStatus.RUNNING, progressEvent.status)
        assertEquals(snapshot, progressEvent.snapshot)
    }

    @Test
    fun testNullableFieldsPreservedWhenAbsent() {
        val indeterminateSnapshot = ProgressStateSnapshot(
            id = "indet-root",
            label = "Scanning",
            parentId = null,
            expected = null,
            total = null,
            current = null,
            unit = null,
            phase = null,
            status = ProgressStatus.RUNNING,
            sequence = 1L
        )

        val proto = RemoteEvents.toProto(indeterminateSnapshot)
        assertFalse(proto.hasParentId())
        assertFalse(proto.hasExpected())
        assertFalse(proto.hasTotal())
        assertFalse(proto.hasCurrent())
        assertFalse(proto.hasUnit())
        assertFalse(proto.hasPhase())

        val decoded = RemoteEvents.fromProto(proto)
        assertEquals(indeterminateSnapshot, decoded)
        assertNull(decoded.parentId)
        assertNull(decoded.expected)
        assertNull(decoded.total)
        assertNull(decoded.current)
        assertNull(decoded.unit)
        assertNull(decoded.phase)
        assertTrue(decoded.isIndeterminate)
    }

    @Test
    fun testAllProgressStatusesSurviveRoundTrip() {
        for (status in ProgressStatus.values()) {
            val protoStatus = RemoteEvents.toProto(status)
            val decodedStatus = RemoteEvents.fromProto(protoStatus)
            assertEquals(status, decodedStatus)
        }
    }

    @Test
    fun testOldMessageAbsenceIsSafe() {
        // A message with an unset oneof or unknown case
        val emptyMessage = runServerMessage { }
        assertNull(RemoteEvents.toExecutionEvent(emptyMessage))

        // TaskExecutionInfo without progress_states
        val taskExecutionInfo = taskExecutionInfo {
            taskName = "old-task"
            invocationId = "inv-old"
            state = TaskExecutionState.TASK_COMPLETED
        }
        assertEquals(0, taskExecutionInfo.progressStatesCount)
        assertTrue(taskExecutionInfo.progressStatesList.isEmpty())
    }
}
