package io.eigenon.jetbrains.cli

import com.intellij.util.concurrency.AppExecutorUtil
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class EigenonProcessRequest(
    val executable: Path,
    val arguments: List<String>,
    val timeout: Duration,
    val outputLimitBytes: Int,
)

internal sealed interface EigenonProcessResult {
    data class Completed(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    ) : EigenonProcessResult

    data object StartFailed : EigenonProcessResult

    data class TimedOut(val timeoutMillis: Long) : EigenonProcessResult

    data object Cancelled : EigenonProcessResult

    data class OutputLimitExceeded(
        val stream: EigenonOutputStream,
        val limitBytes: Int,
    ) : EigenonProcessResult

    data class InvalidUtf8(val stream: EigenonOutputStream) : EigenonProcessResult
}

internal fun interface EigenonCommandRunner {
    fun run(
        request: EigenonProcessRequest,
        cancellationToken: EigenonCancellationToken,
    ): EigenonProcessResult
}

internal class EigenonCancellationToken internal constructor(
    private val cancelled: AtomicBoolean,
) {
    val isCancelled: Boolean
        get() = cancelled.get()
}

internal class EigenonCancellationSource {
    private val cancelled = AtomicBoolean(false)
    val token = EigenonCancellationToken(cancelled)

    fun cancel() {
        cancelled.set(true)
    }
}

internal class EigenonProcessRunner(
    private val processStarter: (List<String>) -> Process = ::startProcess,
    private val ioExecutor: Executor = AppExecutorUtil.getAppExecutorService(),
    private val nanoTime: () -> Long = System::nanoTime,
) : EigenonCommandRunner {
    override fun run(
        request: EigenonProcessRequest,
        cancellationToken: EigenonCancellationToken,
    ): EigenonProcessResult {
        if (cancellationToken.isCancelled) {
            return EigenonProcessResult.Cancelled
        }
        require(request.outputLimitBytes > 0) { "The output limit must be positive." }
        require(!request.timeout.isNegative && !request.timeout.isZero) {
            "The process timeout must be positive."
        }

        val command = buildList {
            add(request.executable.toString())
            addAll(request.arguments)
        }
        val process = try {
            processStarter(command)
        } catch (_: IOException) {
            return EigenonProcessResult.StartFailed
        } catch (_: SecurityException) {
            return EigenonProcessResult.StartFailed
        }

        val stdoutFuture = CompletableFuture.supplyAsync(
            { readBounded(process.inputStream, request.outputLimitBytes) },
            ioExecutor,
        )
        val stderrFuture = CompletableFuture.supplyAsync(
            { readBounded(process.errorStream, request.outputLimitBytes) },
            ioExecutor,
        )
        val deadline = saturatingAdd(nanoTime(), request.timeout.toNanos())

        try {
            while (true) {
                if (cancellationToken.isCancelled) {
                    terminate(process)
                    return EigenonProcessResult.Cancelled
                }
                if (stdoutFuture.completedLimitExceeded()) {
                    terminate(process)
                    return EigenonProcessResult.OutputLimitExceeded(
                        EigenonOutputStream.STDOUT,
                        request.outputLimitBytes,
                    )
                }
                if (stderrFuture.completedLimitExceeded()) {
                    terminate(process)
                    return EigenonProcessResult.OutputLimitExceeded(
                        EigenonOutputStream.STDERR,
                        request.outputLimitBytes,
                    )
                }
                if (process.waitFor(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)) {
                    break
                }
                if (nanoTime() >= deadline) {
                    terminate(process)
                    return EigenonProcessResult.TimedOut(request.timeout.toMillis())
                }
            }

            val stdout = stdoutFuture.awaitStreamRead(process.inputStream)
            val stderr = stderrFuture.awaitStreamRead(process.errorStream)
            if (stdout is StreamRead.LimitExceeded) {
                return EigenonProcessResult.OutputLimitExceeded(
                    EigenonOutputStream.STDOUT,
                    request.outputLimitBytes,
                )
            }
            if (stderr is StreamRead.LimitExceeded) {
                return EigenonProcessResult.OutputLimitExceeded(
                    EigenonOutputStream.STDERR,
                    request.outputLimitBytes,
                )
            }

            val stdoutText = decodeUtf8((stdout as StreamRead.Content).bytes)
                ?: return EigenonProcessResult.InvalidUtf8(EigenonOutputStream.STDOUT)
            val stderrText = decodeUtf8((stderr as StreamRead.Content).bytes)
                ?: return EigenonProcessResult.InvalidUtf8(EigenonOutputStream.STDERR)
            return EigenonProcessResult.Completed(process.exitValue(), stdoutText, stderrText)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            terminate(process)
            return EigenonProcessResult.Cancelled
        } finally {
            if (process.isAlive || process.toHandle().hasLiveDescendants()) {
                terminate(process)
            }
            if (!stdoutFuture.isDone) stdoutFuture.cancel(true)
            if (!stderrFuture.isDone) stderrFuture.cancel(true)
        }
    }

    private fun CompletableFuture<StreamRead>.completedLimitExceeded(): Boolean =
        isDone && runCatching { getNow(StreamRead.Content(ByteArray(0))) }.getOrNull() is StreamRead.LimitExceeded

    private fun CompletableFuture<StreamRead>.awaitStreamRead(stream: InputStream): StreamRead = try {
        get(STREAM_JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (_: Exception) {
        runCatching { stream.close() }
        StreamRead.LimitExceeded
    }

    private fun readBounded(stream: InputStream, limitBytes: Int): StreamRead = try {
        stream.use { input ->
            val output = ByteArrayOutputStream(minOf(limitBytes, INITIAL_BUFFER_BYTES))
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) {
                    break
                }
                if (total > limitBytes - count) {
                    return StreamRead.LimitExceeded
                }
                output.write(buffer, 0, count)
                total += count
            }
            StreamRead.Content(output.toByteArray())
        }
    } catch (_: IOException) {
        StreamRead.Content(ByteArray(0))
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    private fun terminate(process: Process) {
        val descendants = process.toHandle().descendantList()
        descendants.forEach(ProcessHandle::destroy)
        process.destroy()
        val deadline = saturatingAdd(nanoTime(), TimeUnit.MILLISECONDS.toNanos(TERMINATION_GRACE_MILLIS))
        while (
            (process.isAlive || descendants.any(ProcessHandle::isAlive)) &&
            nanoTime() < deadline
        ) {
            try {
                Thread.sleep(TERMINATION_POLL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        descendants.filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly)
        if (process.isAlive) {
            process.destroyForcibly()
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (right > 0 && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private fun ProcessHandle.descendantList(): List<ProcessHandle> =
        descendants().use { stream -> stream.toList() }

    private fun ProcessHandle.hasLiveDescendants(): Boolean =
        descendants().use { stream -> stream.anyMatch(ProcessHandle::isAlive) }

    private sealed interface StreamRead {
        data class Content(val bytes: ByteArray) : StreamRead
        data object LimitExceeded : StreamRead
    }

    private companion object {
        const val POLL_INTERVAL_MILLIS = 25L
        const val TERMINATION_GRACE_MILLIS = 100L
        const val TERMINATION_POLL_MILLIS = 5L
        const val STREAM_JOIN_TIMEOUT_SECONDS = 2L
        const val INITIAL_BUFFER_BYTES = 8 * 1024
        const val READ_BUFFER_BYTES = 8 * 1024

        fun startProcess(command: List<String>): Process = ProcessBuilder(command).start()
    }
}
