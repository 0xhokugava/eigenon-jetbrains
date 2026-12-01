package io.eigenon.jetbrains.settings

import io.eigenon.jetbrains.cli.EigenonCancellationSource
import io.eigenon.jetbrains.cli.EigenonCapabilities
import io.eigenon.jetbrains.cli.EigenonCliCall
import io.eigenon.jetbrains.cli.EigenonCliResult
import io.eigenon.jetbrains.cli.EigenonConnectionChecker
import io.eigenon.jetbrains.cli.EigenonConnectionInfo
import io.eigenon.jetbrains.executable.EigenonExecutableResolver
import junit.framework.TestCase
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities

class EigenonSettingsComponentTest : TestCase() {
    fun testResettingInitialEmptyPathStartsExecutableValidation() {
        val checker = EigenonConnectionChecker {
            EigenonCliCall(CompletableFuture(), EigenonCancellationSource())
        }
        lateinit var component: EigenonSettingsComponent

        SwingUtilities.invokeAndWait {
            component = EigenonSettingsComponent(
                resolver = EigenonExecutableResolver(),
                connectionChecker = checker,
            )
            component.executablePath = ""
            assertEquals("Checking Eigenon executable…", component.executableStatusText)
            component.dispose()
        }
    }

    fun testChangingExecutablePathInvalidatesPendingConnectionResult() {
        val pending = CompletableFuture<EigenonCliResult<EigenonConnectionInfo>>()
        val checker = EigenonConnectionChecker {
            EigenonCliCall(pending, EigenonCancellationSource())
        }
        lateinit var component: EigenonSettingsComponent

        SwingUtilities.invokeAndWait {
            component = EigenonSettingsComponent(
                resolver = EigenonExecutableResolver(),
                connectionChecker = checker,
            )
            component.executablePath = "/opt/eigenon-one"
            component.checkConnection()
            assertEquals("Checking compatibility…", component.connectionStatusText)
            component.executablePath = "/opt/eigenon-two"
            assertEquals("Not checked.", component.connectionStatusText)
        }

        pending.complete(EigenonCliResult.Success(connectionInfo()))
        SwingUtilities.invokeAndWait {
            assertEquals("Not checked.", component.connectionStatusText)
            component.dispose()
        }
    }

    fun testSuccessfulConnectionShowsProtocolCompatibility() {
        val checker = EigenonConnectionChecker {
            EigenonCliCall(
                CompletableFuture.completedFuture(EigenonCliResult.Success(connectionInfo())),
                EigenonCancellationSource(),
            )
        }
        lateinit var component: EigenonSettingsComponent

        SwingUtilities.invokeAndWait {
            component = EigenonSettingsComponent(
                resolver = EigenonExecutableResolver(),
                connectionChecker = checker,
            )
            component.checkConnection()
        }
        SwingUtilities.invokeAndWait {
            assertEquals(
                "Compatible with Eigenon CLI protocol v1.",
                component.connectionStatusText,
            )
            component.dispose()
        }
    }

    private fun connectionInfo(): EigenonConnectionInfo =
        EigenonConnectionInfo(
            executable = Path.of("/opt/eigenon"),
            eigenonVersion = "0.2.0",
            protocolVersion = 1,
            capabilities = EigenonCapabilities(
                commands = setOf("version", "capabilities"),
                outputFormats = setOf("human", "json"),
                openqasmImport = setOf("2.0"),
                openqasmExport = setOf("2.0", "3.0"),
                gates = setOf("h", "cnot"),
                stdinCommands = setOf("import-openqasm"),
                qubitOrdering = "little_endian_lsb0",
                maxExecutionQubits = 16,
                maxExecutionWorkUnits = 16_777_216,
                maxOpenqasmInputBytes = 8_388_608,
            ),
        )
}
