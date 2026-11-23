package io.kartographer.cli

import io.kartographer.daemon.proto.RunStatus
import io.kartographer.daemon.proto.completeRequest
import io.kartographer.daemon.proto.completeResponse
import io.kartographer.daemon.proto.pipelineCompleted
import io.kartographer.daemon.proto.runClientMessage
import io.kartographer.daemon.proto.runServerMessage
import io.kartographer.daemon.proto.runStart
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.io.path.writeText

class DaemonConnectionTest : DaemonCommandTest() {

    @Test
    fun `unary calls and the run stream go through the local protocol`() {
        daemon.onComplete = { completeResponse { candidates.addAll(listOf("run", "ps")) } }
        daemon.onRun = { session, _ ->
            session.send(
                runServerMessage {
                    pipelineCompleted = pipelineCompleted { status = RunStatus.RUN_SUCCESS }
                }
            )
        }

        DaemonConnection.connect().use { connection ->
            assertEquals(
                listOf("run", "ps"),
                connection.complete(completeRequest { words.add("ru") }).candidatesList
            )

            val stream = connection.startRun(
                runClientMessage { start = runStart { taskName = "deploy" } }
            )
            val event = stream.receive()
            assertEquals(RunStatus.RUN_SUCCESS, event?.pipelineCompleted?.status)
            assertNull(stream.receive())
        }
    }

    @Test
    fun `a protocol error on the run stream surfaces as a daemon failure`() {
        daemon.onRun = { session, _ -> session.sendError("stream desynchronised") }

        DaemonConnection.connect().use { connection ->
            val stream = connection.startRun(runClientMessage { start = runStart { taskName = "deploy" } })

            val failure = assertThrows(DaemonConnection.DaemonUnavailable::class.java) { stream.receive() }
            assertTrue(failure.message!!.contains("stream desynchronised"))
        }
    }

    @Test
    fun `connect without a daemon reports instead of spawning one`() {
        daemon.close()

        val failure = assertThrows(DaemonConnection.DaemonUnavailable::class.java) {
            DaemonConnection.connect(autoStart = false)
        }
        assertTrue(failure.message!!.contains("No Kartographer daemon is listening"))
    }

    @Test
    fun `a stale socket file is probed and reported`() {
        val socket = FakeDaemon.configuredSocketPath()!!
        daemon.close()
        socket.writeText("not a socket")
        try {
            val failure = assertThrows(DaemonConnection.DaemonUnavailable::class.java) {
                DaemonConnection.connect(autoStart = false)
            }
            assertTrue(failure.message!!.contains(socket.absolutePath))
        } finally {
            socket.delete()
        }
    }

    @Test
    fun `the daemon log lives under the kartographer directory in the user's home`() {
        val log = DaemonConnection.daemonLogFile()
        assertEquals("daemon.log", log.name)
        assertTrue(log.parentFile.name == ".kartographer")
    }
}
