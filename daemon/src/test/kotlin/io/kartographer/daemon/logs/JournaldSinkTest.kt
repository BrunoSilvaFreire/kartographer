package io.kartographer.daemon.logs

import com.sun.jna.Memory
import io.kartographer.core.logs.TaskLogRecord
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class JournaldSinkTest {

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

        sink.write(
            TaskLogRecord(
                time = Instant.EPOCH,
                runId = "run",
                task = "task",
                invocationId = "invocation",
                stream = TaskLogRecord.Stream.OUT,
                text = "message"
            )
        )

        assertFalse(buffers.isEmpty())
        buffers.forEach { assertFalse(it.valid()) }
    }
}
