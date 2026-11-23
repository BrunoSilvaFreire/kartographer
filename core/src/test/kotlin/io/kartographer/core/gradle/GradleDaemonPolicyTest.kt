package io.kartographer.core.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class GradleDaemonPolicyTest {

    @Test
    fun `A13 default keeps the Gradle daemon alive for 10 idle minutes and a number sets the minutes`() {
        assertEquals(listOf("-Dorg.gradle.daemon.idletimeout=600000"), GradleDaemonPolicy.parse(null).args())
        assertEquals(listOf("-Dorg.gradle.daemon.idletimeout=60000"), GradleDaemonPolicy.parse("1").args())
    }

    @Test
    fun `A15 zero, negative and non-numeric values are rejected with the documented message`() {
        listOf("0", "-5", "soon").forEach { value ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                GradleDaemonPolicy.parse(value)
            }
            assertEquals(
                "KARTOGRAPHER_GRADLE_DAEMON must be 'throwaway' or a positive number of minutes, got '$value'",
                error.message
            )
        }
        assertEquals(GradleDaemonPolicy.Throwaway, GradleDaemonPolicy.parse(" Throwaway "))
    }
}
