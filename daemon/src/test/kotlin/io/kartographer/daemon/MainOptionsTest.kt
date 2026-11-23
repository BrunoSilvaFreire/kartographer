package io.kartographer.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
}
