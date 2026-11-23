package io.kartographer.core.gradle

/** How a Gradle build that karto launches treats the Gradle daemon. */
sealed interface GradleDaemonPolicy {
    /** Gradle flags to put before the user's arguments. */
    fun args(): List<String>

    /** `--no-daemon`: a single-use build JVM that exits with the build. */
    data object Throwaway : GradleDaemonPolicy {
        override fun args() = listOf("--no-daemon")
    }

    /** Reuse a compatible daemon; one that this build starts exits after [idleMinutes] idle. */
    data class KeepAlive(val idleMinutes: Long) : GradleDaemonPolicy {
        init {
            require(idleMinutes > 0) { "idleMinutes must be positive, got $idleMinutes" }
        }

        override fun args() = listOf("-Dorg.gradle.daemon.idletimeout=${idleMinutes * 60_000}")
    }

    companion object {
        const val ENV = "KARTOGRAPHER_GRADLE_DAEMON"
        val DEFAULT: GradleDaemonPolicy = KeepAlive(10)

        fun parse(value: String?): GradleDaemonPolicy {
            val normalized = value?.trim().orEmpty()
            if (normalized.isEmpty()) return DEFAULT
            if (normalized.equals("throwaway", ignoreCase = true)) return Throwaway
            normalized.toLongOrNull()?.takeIf { it > 0 }?.let { return KeepAlive(it) }
            throw IllegalArgumentException(
                "$ENV must be 'throwaway' or a positive number of minutes, got '$value'"
            )
        }
    }
}