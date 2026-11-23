package io.kartographer.daemon

import io.kartographer.core.daemon.DaemonEndpoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

class MainOptionsTest {

    @Test
    fun `A7b non-numeric KARTOGRAPHER_DAEMON_IDLE_MINUTES falls back to 60 and --idle-timeout wins over the env`() {
        assertEquals(60, parse(emptyArray(), "soon").idleTimeoutMinutes)
        assertEquals(0, parse(arrayOf("--idle-timeout", "0"), "1").idleTimeoutMinutes)
    }

    @Test
    fun `A8 help text documents KARTOGRAPHER_DAEMON_IDLE_MINUTES and the 60 minute default`() {
        assertTrue(USAGE.contains("--idle-timeout <mins>  Exit after this many minutes with no runs"))
        assertTrue(USAGE.contains("(default: \$KARTOGRAPHER_DAEMON_IDLE_MINUTES, else 60; 0 disables)"))
    }

    @Test
    fun `defaults to the standard socket path, no TCP port and a 60 minute idle timeout`() {
        val options = parse(emptyArray(), null)
        assertEquals(DaemonEndpoint.socketPath(), options.socket)
        assertNull(options.tcpPort)
        assertEquals(60L, options.idleTimeoutMinutes)
    }

    @Test
    fun `accepts an explicit socket path and disables the socket on request`() {
        assertEquals(File("/tmp/custom.sock"), parse(arrayOf("--socket", "/tmp/custom.sock"), null).socket)
        assertNull(parse(arrayOf("--no-socket"), null).socket)
    }

    @Test
    fun `accepts --listen-tcp and the historical bare-port form`() {
        assertEquals(1234, parse(arrayOf("--listen-tcp", "1234"), null).tcpPort)
        assertEquals(8080, parse(arrayOf("8080"), null).tcpPort)
    }

    @Test
    fun `a later option wins over an earlier one`() {
        val options = parse(
            arrayOf("--socket", "/tmp/first.sock", "--no-socket", "--listen-tcp", "1", "2", "--idle-timeout", "5"),
            "60"
        )
        assertNull(options.socket)
        assertEquals(2, options.tcpPort)
        assertEquals(5L, options.idleTimeoutMinutes)
    }

    @Test
    fun `invalid arguments and --help exit in a child VM without starting the daemon`() {
        val help = runMain("--help")
        assertEquals(0, help.exitCode, help.output)
        assertTrue(help.output.contains("Usage: kartographer-daemon"), help.output)

        val unrecognized = runMain("--definitely-not-an-option")
        assertEquals(2, unrecognized.exitCode, unrecognized.output)
        assertTrue(unrecognized.output.contains("Unrecognized argument"), unrecognized.output)

        val missingSocket = runMain("--socket")
        assertEquals(2, missingSocket.exitCode, missingSocket.output)
        assertTrue(missingSocket.output.contains("--socket needs a path"), missingSocket.output)

        val badPort = runMain("--listen-tcp", "not-a-port")
        assertEquals(2, badPort.exitCode, badPort.output)
        assertTrue(badPort.output.contains("needs a numeric port"), badPort.output)

        val missingTimeout = runMain("--idle-timeout")
        assertEquals(2, missingTimeout.exitCode, missingTimeout.output)
        assertTrue(missingTimeout.output.contains("needs minutes"), missingTimeout.output)
    }

    private data class MainResult(val exitCode: Int, val output: String)

    private fun runMain(vararg args: String): MainResult {
        val javaHome = File(System.getProperty("java.home"), "bin")
        val executable = File(javaHome, if (System.getProperty("os.name").lowercase().contains("win")) "java.exe" else "java")
        val command = mutableListOf(executable.absolutePath, "-cp", System.getProperty("java.class.path"), "io.kartographer.daemon.MainKt")
        command.addAll(args)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor(60, TimeUnit.SECONDS)) { "child daemon did not exit; output: $output" }
        return MainResult(process.exitValue(), output)
    }
}
