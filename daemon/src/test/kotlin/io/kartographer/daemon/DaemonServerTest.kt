package io.kartographer.daemon

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

class DaemonServerTest {

    @Test
    fun `requires at least one transport`() {
        val error = assertThrows(IllegalArgumentException::class.java) { DaemonServer() }
        assertTrue(error.message!!.contains("TCP port, a socket path, or both"))
    }

    @Test
    fun `serves a unix socket and can be stopped twice`(@TempDir dir: File) {
        val socket = File(dir, "nested/deep/daemon.sock")
        val server = DaemonServer(socketPath = socket)

        // No gRPC listener: there is no port to report.
        assertThrows(IllegalStateException::class.java) { server.actualPort }
        assertTrue(server.awaitTermination(1, TimeUnit.SECONDS))

        server.start()
        assertTrue(socket.exists(), "socket was not created at ${socket.absolutePath}")

        // blockUntilShutdown parks until the accept loop is closed; run it while another
        // thread stops the server so the test does not hang.
        val stopper = Thread {
            Thread.sleep(200)
            server.stop()
        }.apply { isDaemon = true }
        stopper.start()
        server.blockUntilShutdown()
        stopper.join(5_000)

        assertTrue(server.awaitTermination(1, TimeUnit.SECONDS))
        server.stop()
    }

    @Test
    fun `a tcp listener reports its bound port and terminates on request`(@TempDir dir: File) {
        val server = DaemonServer(tcpPort = 0, socketPath = File(dir, "daemon.sock"))
        server.start()
        try {
            assertTrue(server.actualPort > 0)
            assertFalse(server.awaitTermination(50, TimeUnit.MILLISECONDS))
        } finally {
            server.stop()
        }
        assertTrue(server.awaitTermination(5, TimeUnit.SECONDS))
    }
}
