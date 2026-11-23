package io.kartographer.daemon.logs

import com.sun.jna.Memory
import io.kartographer.core.logs.TaskLogRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class JournaldSinkTest {

    private fun record(
        failed: Boolean = false,
        exitCode: Int? = null,
        durationMs: Long? = null
    ) = TaskLogRecord(
        time = Instant.EPOCH,
        runId = "run",
        task = "task",
        invocationId = "invocation",
        stream = TaskLogRecord.Stream.OUT,
        text = "message",
        exitCode = exitCode,
        durationMs = durationMs,
        failed = failed
    )

    @Test
    fun `A9 every native buffer is released after a record is sent`() {
        val buffers = mutableListOf<Memory>()
        val systemd = object : JournaldSink.Systemd {
            override fun sd_journal_sendv(iov: Array<JournaldSink.Iovec>, n: Int): Int {
                buffers += (0 until n).map { iov[it].iov_base as Memory }
                assertTrue(buffers.all { it.valid() })
                return 0
            }
        }
        val sink = JournaldSink(systemd)

        sink.write(record())

        assertFalse(buffers.isEmpty())
        buffers.forEach { assertFalse(it.valid()) }
    }

    @Test
    fun `sends structured fields including priority, exit code and duration`() {
        val fields = mutableListOf<String>()
        val systemd = object : JournaldSink.Systemd {
            override fun sd_journal_sendv(iov: Array<JournaldSink.Iovec>, n: Int): Int {
                for (i in 0 until n) {
                    val memory = iov[i].iov_base as Memory
                    fields += String(memory.getByteArray(0, memory.size().toInt()), Charsets.UTF_8).trimEnd('\n')
                }
                return 0
            }
        }

        JournaldSink(systemd).write(record(failed = true, exitCode = 7, durationMs = 1234))

        assertTrue(fields.contains("PRIORITY=3"))
        assertTrue(fields.contains("KARTO_EXIT_CODE=7"))
        assertTrue(fields.contains("KARTO_DURATION_MS=1234"))
        assertTrue(fields.contains("KARTO_RUN_ID=run"))
        assertTrue(fields.contains("KARTO_STREAM=out"))
        assertTrue(fields.any { it.startsWith("MESSAGE=") && it.contains("message") })
    }

    @Test
    fun `releases every buffer even when the native send throws`() {
        val buffers = mutableListOf<Memory>()
        val systemd = object : JournaldSink.Systemd {
            override fun sd_journal_sendv(iov: Array<JournaldSink.Iovec>, n: Int): Int {
                buffers += (0 until n).map { iov[it].iov_base as Memory }
                throw IllegalStateException("journald unavailable")
            }
        }

        assertThrows(IllegalStateException::class.java) {
            JournaldSink(systemd).write(record())
        }
        assertFalse(buffers.isEmpty())
        buffers.forEach { assertFalse(it.valid()) }
    }

    @Test
    fun `iovec can be built empty or from a pointer and length`() {
        val empty = JournaldSink.Iovec()
        assertEquals(null, empty.iov_base)
        assertEquals(0L, empty.iov_len.toLong())

        val memory = Memory(4)
        val populated = JournaldSink.Iovec(memory, 4)
        assertNotNull(populated.iov_base)
        assertEquals(4L, populated.iov_len.toLong())
        memory.close()
    }

    @Test
    fun `availability probing and opening never throw on a host without journald`() {
        // On a host that does have journald these open a real sink; close it so the test
        // leaves no resource behind either way.
        val available = JournaldSink.isAvailable()
        JournaldSink.open()?.close()
        assertEquals(available, JournaldSink.open() != null)
    }

    @Test
    fun `event log probing and opening are safe no-ops off Windows`() {
        val available = EventLogSink.isAvailable()
        EventLogSink.open()?.close()
        if (!System.getProperty("os.name").lowercase().contains("win")) {
            assertFalse(available)
            assertEquals(null, EventLogSink.open())
        }
    }
}
