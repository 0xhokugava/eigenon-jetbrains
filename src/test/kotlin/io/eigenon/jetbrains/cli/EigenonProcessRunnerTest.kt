package io.eigenon.jetbrains.cli

import junit.framework.TestCase
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class EigenonProcessRunnerTest : TestCase() {
    fun testRunsControlledExecutableWhosePathContainsSpaces() {
        if (isWindows()) return
        val directory = Files.createTempDirectory("eigenon fake executable ")
        val executable = createScript(
            directory.resolve("fake eigenon"),
            """
            #!/bin/sh
            printf '%s\n' '{"protocol_version":1}'
            """.trimIndent(),
        )
        val ioExecutor = Executors.newCachedThreadPool()
        try {
            val runner = EigenonProcessRunner(ioExecutor = ioExecutor)

            val result = runner.run(
                EigenonProcessRequest(
                    executable = executable,
                    arguments = listOf("--version", "--format", "json"),
                    timeout = Duration.ofSeconds(2),
                    outputLimitBytes = 1024,
                ),
                EigenonCancellationSource().token,
            )

            assertTrue("Expected completed process but got $result", result is EigenonProcessResult.Completed)
            result as EigenonProcessResult.Completed
            assertEquals(0, result.exitCode)
            assertEquals("{\"protocol_version\":1}\n", result.stdout)
            assertEquals("", result.stderr)
        } finally {
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }

    fun testTimesOutLongRunningProcess() {
        if (isWindows()) return
        val directory = Files.createTempDirectory("eigenon-timeout-")
        val executable = createScript(directory.resolve("fake-eigenon"), "#!/bin/sh\nsleep 5\n")
        val ioExecutor = Executors.newCachedThreadPool()
        try {
            val result = EigenonProcessRunner(ioExecutor = ioExecutor).run(
                EigenonProcessRequest(
                    executable,
                    emptyList(),
                    Duration.ofMillis(50),
                    1024,
                ),
                EigenonCancellationSource().token,
            )

            assertEquals(EigenonProcessResult.TimedOut(50), result)
        } finally {
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }

    fun testTimeoutTerminatesDescendantProcesses() {
        if (isWindows()) return
        val directory = Files.createTempDirectory("eigenon-process-tree-")
        val childPidFile = directory.resolve("child.pid")
        val escapedPidPath = childPidFile.toString().replace("'", "'\\''")
        val executable = createScript(
            directory.resolve("fake-eigenon"),
            """
            #!/bin/sh
            sleep 5 &
            child=${'$'}!
            printf '%s' "${'$'}child" > '$escapedPidPath'
            wait "${'$'}child"
            """.trimIndent(),
        )
        val ioExecutor = Executors.newCachedThreadPool()
        try {
            val result = EigenonProcessRunner(ioExecutor = ioExecutor).run(
                EigenonProcessRequest(
                    executable,
                    emptyList(),
                    Duration.ofMillis(500),
                    1024,
                ),
                EigenonCancellationSource().token,
            )

            assertEquals(EigenonProcessResult.TimedOut(500), result)
            val childPid = Files.readString(childPidFile).toLong()
            val childAlive = ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)
            assertFalse("The timeout must terminate descendant process $childPid", childAlive)
        } finally {
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }

    fun testCancelsLongRunningProcess() {
        if (isWindows()) return
        val directory = Files.createTempDirectory("eigenon-cancel-")
        val executable = createScript(directory.resolve("fake-eigenon"), "#!/bin/sh\nsleep 5\n")
        val ioExecutor = Executors.newCachedThreadPool()
        val commandExecutor = Executors.newSingleThreadExecutor()
        val cancellation = EigenonCancellationSource()
        try {
            val future = commandExecutor.submit<EigenonProcessResult> {
                EigenonProcessRunner(ioExecutor = ioExecutor).run(
                    EigenonProcessRequest(
                        executable,
                        emptyList(),
                        Duration.ofSeconds(5),
                        1024,
                    ),
                    cancellation.token,
                )
            }
            Thread.sleep(75)
            cancellation.cancel()

            assertEquals(EigenonProcessResult.Cancelled, future.get(2, TimeUnit.SECONDS))
        } finally {
            commandExecutor.shutdownNow()
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }

    fun testStopsWhenStdoutExceedsLimit() {
        if (isWindows()) return
        val directory = Files.createTempDirectory("eigenon-output-limit-")
        val executable = createScript(
            directory.resolve("fake-eigenon"),
            """
            #!/bin/sh
            i=0
            while [ "${'$'}i" -lt 200 ]; do
              printf x
              i=${'$'}((i + 1))
            done
            """.trimIndent(),
        )
        val ioExecutor = Executors.newCachedThreadPool()
        try {
            val result = EigenonProcessRunner(ioExecutor = ioExecutor).run(
                EigenonProcessRequest(
                    executable,
                    emptyList(),
                    Duration.ofSeconds(2),
                    64,
                ),
                EigenonCancellationSource().token,
            )

            assertEquals(
                EigenonProcessResult.OutputLimitExceeded(EigenonOutputStream.STDOUT, 64),
                result,
            )
        } finally {
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }

    fun testStopsWhenStderrExceedsLimit() {
        if (isWindows()) return
        val directory = Files.createTempDirectory("eigenon-stderr-limit-")
        val executable = createScript(
            directory.resolve("fake-eigenon"),
            """
            #!/bin/sh
            i=0
            while [ "${'$'}i" -lt 200 ]; do
              printf x >&2
              i=${'$'}((i + 1))
            done
            """.trimIndent(),
        )
        val ioExecutor = Executors.newCachedThreadPool()
        try {
            val result = EigenonProcessRunner(ioExecutor = ioExecutor).run(
                EigenonProcessRequest(
                    executable,
                    emptyList(),
                    Duration.ofSeconds(2),
                    64,
                ),
                EigenonCancellationSource().token,
            )

            assertEquals(
                EigenonProcessResult.OutputLimitExceeded(EigenonOutputStream.STDERR, 64),
                result,
            )
        } finally {
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }

    private fun createScript(path: java.nio.file.Path, content: String): java.nio.file.Path {
        Files.writeString(path, content, StandardCharsets.UTF_8)
        Files.setPosixFilePermissions(
            path,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        return path
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
}
