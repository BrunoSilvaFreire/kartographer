package io.kartographer.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import io.kartographer.daemon.proto.DependencyCondition
import io.kartographer.daemon.proto.NodeInfo
import io.kartographer.daemon.proto.PropertyInfo
import io.kartographer.daemon.proto.ResolvedNode
import io.kartographer.daemon.proto.TaskLifecycle
import io.kartographer.daemon.proto.describeProjectResponse
import io.kartographer.daemon.proto.nodeInfo
import io.kartographer.daemon.proto.resolvedDependency
import io.kartographer.daemon.proto.resolvedNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream

/**
 * Base for tests that drive the real CLI command tree.
 *
 * [FakeDaemon] serves the socket the test JVM's `KARTOGRAPHER_DAEMON_SOCKET` points at, so the
 * commands run their production code end to end without a subprocess or the developer's daemon.
 * On hosts that cannot serve a Unix socket the tests report as skipped.
 */
abstract class DaemonCommandTest {

    protected lateinit var daemon: FakeDaemon
    private val originalOut = System.out
    private val originalErr = System.err
    private val originalIn = System.`in`

    protected val out = ByteArrayOutputStream()
    protected val err = ByteArrayOutputStream()

    @BeforeEach
    fun startFakeDaemon() {
        val created = FakeDaemon.create()
        assumeTrue(created != null, "Unix-domain sockets are unavailable on this host")
        daemon = created!!
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(err, true))
    }

    @AfterEach
    fun stopFakeDaemon() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        System.setIn(originalIn)
        if (::daemon.isInitialized) daemon.close()
    }

    protected fun cli() = KartographerCommand().subcommands(
        TasksCommand(),
        GraphCommand(),
        RunCommand(),
        PsCommand(),
        StatusCommand(),
        PreferencesCommand(),
        LogsCommand()
    )

    protected fun run(vararg args: String) = cli().parse(args.toList())

    /** Runs the command tree and returns the exit code it asked the process to use. */
    protected fun exitCodeOf(vararg args: String): Int = try {
        run(*args)
        0
    } catch (e: ProgramResult) {
        e.statusCode
    }

    protected fun stdout(): String = out.toString(Charsets.UTF_8)
    protected fun stderr(): String = err.toString(Charsets.UTF_8)

    protected fun node(
        name: String,
        type: String = "Task",
        isTask: Boolean = true,
        lifecycle: TaskLifecycle = TaskLifecycle.TASK_FINITE,
        propertyList: List<PropertyInfo> = emptyList(),
        dependencyList: List<String> = emptyList()
    ): NodeInfo = nodeInfo {
        this.name = name
        this.type = type
        this.isTask = isTask
        this.lifecycle = lifecycle
        propertyList.forEach { properties.add(it) }
        dependencyList.forEach { dependencies.add(it) }
    }

    protected fun resolved(
        name: String,
        invocationId: String = name,
        lifecycle: TaskLifecycle = TaskLifecycle.TASK_FINITE,
        dependencyList: List<Pair<String, String>> = emptyList()
    ): ResolvedNode = resolvedNode {
        this.name = name
        this.invocationId = invocationId
        this.lifecycle = lifecycle
        dependencyList.forEach { (invocation, condition) ->
            dependencies.add(
                resolvedDependency {
                    this.invocationId = invocation
                    this.displayName = invocation.substringBefore('#')
                    this.condition = if (condition == "READY") {
                        DependencyCondition.DEPENDENCY_READY
                    } else {
                        DependencyCondition.DEPENDENCY_COMPLETED
                    }
                }
            )
        }
    }

    protected fun answerDescribe(vararg nodeList: NodeInfo, graphNodes: List<ResolvedNode> = emptyList()) {
        daemon.onDescribeProject = {
            describeProjectResponse {
                nodeList.forEach { nodes.add(it) }
                graphNodes.forEach { graph.add(it) }
            }
        }
    }

    /**
     * Replaces stdin with a stream whose `available()` is always zero.
     *
     * The run command dedicates a thread to forwarding stdin, and it only reads when
     * `available()` reports bytes. Keeping that at zero lets the prompt path read the answer
     * itself instead of racing the forwarder for it.
     */
    protected fun stdinLine(answer: String) {
        val bytes = (answer + "\n").toByteArray()
        System.setIn(object : InputStream() {
            private var index = 0
            override fun available(): Int = 0
            override fun read(): Int = if (index < bytes.size) bytes[index++].toInt() and 0xff else -1
        })
    }
}
