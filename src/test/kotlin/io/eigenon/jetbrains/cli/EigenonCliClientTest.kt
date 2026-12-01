package io.eigenon.jetbrains.cli

import io.eigenon.jetbrains.executable.EigenonExecutableResolution
import io.eigenon.jetbrains.executable.EigenonExecutableSource
import io.eigenon.jetbrains.executable.InvalidExecutableReason
import junit.framework.TestCase
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

class EigenonCliClientTest : TestCase() {
    private lateinit var executor: ExecutorService

    override fun setUp() {
        super.setUp()
        executor = Executors.newSingleThreadExecutor()
    }

    override fun tearDown() {
        executor.shutdownNow()
        executor.awaitTermination(2, TimeUnit.SECONDS)
        super.tearDown()
    }

    fun testConnectionUsesDirectArgumentListsAndCapabilities() {
        val executable = Path.of("/opt/Eigenon CLI/eigenon")
        val runner = RecordingRunner(
            EigenonProcessResult.Completed(0, versionResponse(), ""),
            EigenonProcessResult.Completed(0, capabilitiesResponse(), ""),
        )
        val client = client(executable, runner)

        val result = client.checkConnectionAsync(executable.toString()).future.get(2, TimeUnit.SECONDS)

        val connection = assertSuccess(result)
        assertEquals("0.2.0", connection.eigenonVersion)
        assertEquals(1, connection.protocolVersion)
        assertTrue(connection.capabilities.supportsOpenqasmImport("2.0"))
        assertFalse(connection.capabilities.supportsOpenqasmImport("3.0"))
        assertEquals(
            listOf("--version", "--format", "json"),
            runner.requests[0].arguments,
        )
        assertEquals(
            listOf("capabilities", "--format", "json"),
            runner.requests[1].arguments,
        )
        assertEquals(executable, runner.requests[0].executable)
    }

    fun testReportsMissingExecutableWithoutStartingProcess() {
        val runner = RecordingRunner()
        val client = EigenonCliClient(
            resolveExecutable = { EigenonExecutableResolution.NotFound },
            runner = runner,
            executor = executor,
        )

        val error = assertFailure(client.versionAsync("").future.get(2, TimeUnit.SECONDS))

        assertEquals(EigenonCliError.ExecutableNotFound, error)
        assertTrue(runner.requests.isEmpty())
    }

    fun testReportsInvalidExecutablePathWithoutStartingProcess() {
        val runner = RecordingRunner()
        val client = EigenonCliClient(
            resolveExecutable = {
                EigenonExecutableResolution.InvalidConfiguredPath(
                    configuredPath = "/missing/eigenon",
                    reason = InvalidExecutableReason.DOES_NOT_EXIST,
                )
            },
            runner = runner,
            executor = executor,
        )

        val error = assertFailure(client.versionAsync("/missing/eigenon").future.get(2, TimeUnit.SECONDS))

        assertEquals(
            EigenonCliError.InvalidExecutablePath(InvalidExecutableReason.DOES_NOT_EXIST),
            error,
        )
        assertTrue(runner.requests.isEmpty())
    }

    fun testNonZeroExitWithStructuredDiagnosticIsTyped() {
        val runner = RecordingRunner(
            EigenonProcessResult.Completed(5, diagnosticResponse(), ""),
        )
        val client = client(Path.of("/opt/eigenon"), runner)

        val error = assertFailure(client.versionAsync("").future.get(2, TimeUnit.SECONDS))

        assertTrue(error is EigenonCliError.StructuredDiagnostics)
        error as EigenonCliError.StructuredDiagnostics
        assertEquals(5, error.exitCode)
        assertEquals(EigenonDiagnosticCode.UNSUPPORTED_JSON_COMMAND, error.diagnostics.single().code)
    }

    fun testNonZeroExitWithoutJsonIsTyped() {
        val runner = RecordingRunner(
            EigenonProcessResult.Completed(6, "", "operational failure"),
        )
        val client = client(Path.of("/opt/eigenon"), runner)

        val error = assertFailure(client.versionAsync("").future.get(2, TimeUnit.SECONDS))

        assertEquals(
            EigenonCliError.NonZeroExit(6, EigenonProtocolOutputProblem.EMPTY_STDOUT),
            error,
        )
    }

    fun testMapsTimeoutCancellationAndOutputLimit() {
        val executable = Path.of("/opt/eigenon")
        val outcomes = listOf(
            EigenonProcessResult.TimedOut(250),
            EigenonProcessResult.Cancelled,
            EigenonProcessResult.OutputLimitExceeded(EigenonOutputStream.STDOUT, 128),
        )

        val errors = outcomes.map { outcome ->
            val client = client(executable, RecordingRunner(outcome))
            assertFailure(client.versionAsync("").future.get(2, TimeUnit.SECONDS))
        }

        assertEquals(EigenonCliError.Timeout(250), errors[0])
        assertEquals(EigenonCliError.Cancelled, errors[1])
        assertEquals(
            EigenonCliError.OutputLimitExceeded(EigenonOutputStream.STDOUT, 128),
            errors[2],
        )
    }

    fun testCancellationPropagatesToRunningCommand() {
        val started = CountDownLatch(1)
        val runner = EigenonCommandRunner { _, token ->
            started.countDown()
            while (!token.isCancelled) {
                Thread.sleep(5)
            }
            EigenonProcessResult.Cancelled
        }
        val client = client(Path.of("/opt/eigenon"), runner)

        val call = client.versionAsync("")
        assertTrue(started.await(1, TimeUnit.SECONDS))
        call.cancel()

        assertEquals(EigenonCliError.Cancelled, assertFailure(call.future.get(2, TimeUnit.SECONDS)))
    }

    fun testProcessWorkRunsOutsideSwingEdt() {
        val wasEdt = mutableListOf<Boolean>()
        val runner = EigenonCommandRunner { _, _ ->
            synchronized(wasEdt) {
                wasEdt += SwingUtilities.isEventDispatchThread()
            }
            EigenonProcessResult.Completed(0, versionResponse(), "")
        }
        val client = client(Path.of("/opt/eigenon"), runner)
        lateinit var call: EigenonCliCall<EigenonProtocolEnvelope<EigenonVersionResult>>

        SwingUtilities.invokeAndWait {
            call = client.versionAsync("")
        }
        assertSuccess(call.future.get(2, TimeUnit.SECONDS))

        assertEquals(listOf(false), wasEdt)
    }

    private fun client(executable: Path, runner: EigenonCommandRunner): EigenonCliClient =
        EigenonCliClient(
            resolveExecutable = {
                EigenonExecutableResolution.Found(executable, EigenonExecutableSource.CONFIGURED)
            },
            runner = runner,
            executor = executor,
            timeout = Duration.ofMillis(500),
            outputLimitBytes = 1024,
        )

    private class RecordingRunner(
        vararg outcomes: EigenonProcessResult,
    ) : EigenonCommandRunner {
        private val outcomes = ArrayDeque(outcomes.toList())
        val requests = mutableListOf<EigenonProcessRequest>()

        override fun run(
            request: EigenonProcessRequest,
            cancellationToken: EigenonCancellationToken,
        ): EigenonProcessResult {
            requests += request
            return outcomes.removeFirst()
        }
    }

    private fun versionResponse(): String =
        """{"protocol_version":1,"eigenon_version":"0.2.0","status":"success","command":"version","result":{"kind":"version","version":"0.2.0"},"diagnostics":[]}"""

    private fun capabilitiesResponse(): String =
        """
        {
          "protocol_version": 1,
          "eigenon_version": "0.2.0",
          "status": "success",
          "command": "capabilities",
          "result": {
            "kind": "capabilities",
            "capabilities": {
              "commands": ["version", "capabilities"],
              "output_formats": ["human", "json"],
              "openqasm_import": ["2.0"],
              "openqasm_export": ["2.0", "3.0"],
              "gates": ["h", "cnot"],
              "stdin_commands": ["import-openqasm"],
              "qubit_ordering": "little_endian_lsb0",
              "max_execution_qubits": 16,
              "max_execution_work_units": 16777216,
              "max_openqasm_input_bytes": 8388608
            }
          },
          "diagnostics": []
        }
        """.trimIndent()

    private fun diagnosticResponse(): String =
        """
        {
          "protocol_version": 1,
          "eigenon_version": "0.2.0",
          "status": "error",
          "command": "version",
          "diagnostics": [{
            "severity": "error",
            "code": "unsupported_json_command",
            "message": "JSON is not supported"
          }]
        }
        """.trimIndent()

    private fun <T> assertSuccess(result: EigenonCliResult<T>): T {
        assertTrue("Expected success but got $result", result is EigenonCliResult.Success)
        return (result as EigenonCliResult.Success).value
    }

    private fun assertFailure(result: EigenonCliResult<*>): EigenonCliError {
        assertTrue("Expected failure but got $result", result is EigenonCliResult.Failure)
        return (result as EigenonCliResult.Failure).error
    }
}
