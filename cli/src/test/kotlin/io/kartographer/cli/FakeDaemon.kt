package io.kartographer.cli

import io.kartographer.core.daemon.LocalProtocol
import io.kartographer.daemon.proto.CompleteRequest
import io.kartographer.daemon.proto.CompleteResponse
import io.kartographer.daemon.proto.DescribeProjectRequest
import io.kartographer.daemon.proto.DescribeProjectResponse
import io.kartographer.daemon.proto.LocalRequest
import io.kartographer.daemon.proto.LocalResponse
import io.kartographer.daemon.proto.QueryRunsRequest
import io.kartographer.daemon.proto.QueryRunsResponse
import io.kartographer.daemon.proto.RunClientMessage
import io.kartographer.daemon.proto.RunServerMessage
import io.kartographer.daemon.proto.RunStart
import io.kartographer.daemon.proto.RunStatus
import io.kartographer.daemon.proto.completeResponse
import io.kartographer.daemon.proto.daemonInfoResponse
import io.kartographer.daemon.proto.localError
import io.kartographer.daemon.proto.localResponse
import io.kartographer.daemon.proto.pipelineCompleted
import io.kartographer.daemon.proto.queryRunsResponse
import io.kartographer.daemon.proto.runServerMessage
import io.kartographer.daemon.proto.shutdownResponse
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.Collections
import kotlin.concurrent.thread

/**
 * An in-process stand-in for the Kartographer daemon.
 *
 * The CLI commands talk to whatever `KARTOGRAPHER_DAEMON_SOCKET` names, so the test task points
 * that environment variable at a private path under `build/` and this class serves the framed
 * local protocol there. It means command tests exercise the real parsing, rendering and
 * streaming code without a subprocess, a network port or the developer's own daemon.
 *
 * Unsupported platforms (older JDKs, or filesystems that refuse Unix sockets) make [create]
 * return null; the tests then report themselves as skipped instead of failing.
 */
class FakeDaemon private constructor(private val socketFile: File) : AutoCloseable {

    private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    private val connections = Collections.synchronizedList(mutableListOf<SocketChannel>())
    @Volatile
    private var closed = false
    private val acceptThread: Thread

    /** Answer for `DescribeProject`; override per test. */
    @Volatile
    var onDescribeProject: (DescribeProjectRequest) -> DescribeProjectResponse = {
        throw IOException("FakeDaemon has no DescribeProject response configured")
    }

    /** Answer for `QueryRuns`; override per test. */
    @Volatile
    var onQueryRuns: (QueryRunsRequest) -> QueryRunsResponse = { queryRunsResponse { } }

    /** Answer for `Complete`; override per test. */
    @Volatile
    var onComplete: (CompleteRequest) -> CompleteResponse = { completeResponse { } }

    /**
     * Script for one run. Runs on the daemon's connection thread, so it may block waiting for
     * the CLI's prompt answers or cancel message. Defaults to an immediately successful run.
     */
    @Volatile
    var onRun: (RunSession, RunStart) -> Unit = { session, _ -> session.completeSuccessfully() }

    /** Reported by the liveness probe. Blank keeps the CLI from comparing installed builds. */
    @Volatile
    var daemonVersion: String = ""

    init {
        socketFile.parentFile?.mkdirs()
        socketFile.delete()
        server.bind(UnixDomainSocketAddress.of(socketFile.toPath()))
        acceptThread = thread(isDaemon = true, name = "fake-daemon") {
            while (!closed) {
                val channel = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                connections += channel
                thread(isDaemon = true, name = "fake-daemon-connection") { serve(channel) }
            }
        }
    }

    private fun serve(channel: SocketChannel) {
        try {
            while (true) {
                val frame = LocalProtocol.readFrame(channel) ?: return
                val request = LocalRequest.parseFrom(frame)
                when {
                    request.hasDaemonInfo() -> write(
                        channel,
                        localResponse { daemonInfo = daemonInfoResponse { version = daemonVersion } }
                    )
                    request.hasDescribeProject() -> write(
                        channel,
                        localResponse { describeProject = onDescribeProject(request.describeProject) }
                    )
                    request.hasQueryRuns() -> write(
                        channel,
                        localResponse { queryRuns = onQueryRuns(request.queryRuns) }
                    )
                    request.hasComplete() -> write(
                        channel,
                        localResponse { complete = onComplete(request.complete) }
                    )
                    request.hasShutdown() -> write(
                        channel,
                        localResponse { shutdown = shutdownResponse { accepted = true } }
                    )
                    request.hasRun() -> {
                        onRun(RunSession(channel), request.run.start)
                        return
                    }
                    else -> return
                }
            }
        } catch (_: Exception) {
            // A command that closes mid-conversation is normal here.
        } finally {
            runCatching { channel.close() }
        }
    }

    private fun write(channel: SocketChannel, response: LocalResponse) {
        LocalProtocol.writeFrame(channel, response.toByteArray())
    }

    /** The CLI's side of a streaming run: send rendered events, read prompt answers/cancel. */
    class RunSession internal constructor(private val channel: SocketChannel) {

        fun send(message: RunServerMessage) {
            LocalProtocol.writeFrame(
                channel,
                localResponse { run = message }.toByteArray()
            )
        }

        /** Blocks until the CLI sends the next message, or null when it hangs up. */
        fun receiveClientMessage(): RunClientMessage? {
            while (true) {
                val frame = LocalProtocol.readFrame(channel) ?: return null
                val request = LocalRequest.parseFrom(frame)
                if (request.hasRun()) return request.run
            }
        }

        fun awaitPromptResponse(requestId: String): String? {
            while (true) {
                val message = receiveClientMessage() ?: return null
                if (message.hasPromptResponse() && message.promptResponse.requestId == requestId) {
                    return message.promptResponse.value
                }
                if (message.hasCancel()) return null
            }
        }

        fun awaitCancel(): Boolean {
            while (true) {
                val message = receiveClientMessage() ?: return false
                if (message.hasCancel()) return true
                if (message.hasPromptResponse()) return false
            }
        }

        /** Answers the next frame with a protocol-level error instead of a run message. */
        fun sendError(message: String) {
            LocalProtocol.writeFrame(
                channel,
                localResponse { error = localError { this.message = message } }.toByteArray()
            )
        }

        fun completeSuccessfully() {
            send(
                runServerMessage {
                    pipelineCompleted = pipelineCompleted {
                        status = RunStatus.RUN_SUCCESS
                        exitCode = 0
                    }
                }
            )
        }

        fun close() {
            runCatching { channel.close() }
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        connections.forEach { runCatching { it.close() } }
        runCatching { acceptThread.join(2_000) }
        socketFile.delete()
    }

    companion object {
        /** The socket path the test JVM was pointed at, or null when tests run without it. */
        fun configuredSocketPath(): File? =
            System.getenv("KARTOGRAPHER_DAEMON_SOCKET")
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it) }

        /** Returns null when this host cannot serve a Unix-domain socket. */
        fun create(): FakeDaemon? {
            val socket = configuredSocketPath() ?: return null
            return try {
                val daemon = FakeDaemon(socket)
                // Some hosts accept the bind but do not expose the address as a filesystem
                // entry; DaemonEndpoint probes with File.exists(), so such a daemon would
                // never be reached. Treat it as unsupported so the tests skip instead.
                if (socket.exists()) {
                    daemon
                } else {
                    daemon.close()
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
}
