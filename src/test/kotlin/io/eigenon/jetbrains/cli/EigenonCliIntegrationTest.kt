package io.eigenon.jetbrains.cli

import io.eigenon.jetbrains.executable.EigenonExecutableResolution
import io.eigenon.jetbrains.executable.EigenonExecutableSource
import junit.framework.TestCase
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class EigenonCliIntegrationTest : TestCase() {
    fun testChecksConnectionThroughControlledSubprocess() {
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        val directory = Files.createTempDirectory("eigenon integration fixture ")
        val executable = directory.resolve("fake eigenon")
        val script = """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then
              printf '%s\n' '{"protocol_version":1,"eigenon_version":"0.2.0","status":"success","command":"version","result":{"kind":"version","version":"0.2.0"},"diagnostics":[]}'
            else
              printf '%s\n' '{"protocol_version":1,"eigenon_version":"0.2.0","status":"success","command":"capabilities","result":{"kind":"capabilities","capabilities":{"commands":["version","capabilities"],"output_formats":["human","json"],"openqasm_import":["2.0"],"openqasm_export":["2.0","3.0"],"gates":["h","cnot"],"stdin_commands":["import-openqasm"],"qubit_ordering":"little_endian_lsb0","max_execution_qubits":16,"max_execution_work_units":16777216,"max_openqasm_input_bytes":8388608}},"diagnostics":[]}'
            fi
        """.trimIndent()
        Files.writeString(executable, script, StandardCharsets.UTF_8)
        Files.setPosixFilePermissions(
            executable,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        val commandExecutor = Executors.newSingleThreadExecutor()
        val ioExecutor = Executors.newCachedThreadPool()
        try {
            val client = EigenonCliClient(
                resolveExecutable = {
                    EigenonExecutableResolution.Found(
                        executable,
                        EigenonExecutableSource.CONFIGURED,
                    )
                },
                runner = EigenonProcessRunner(ioExecutor = ioExecutor),
                executor = commandExecutor,
                timeout = Duration.ofSeconds(2),
                outputLimitBytes = 16 * 1024,
            )

            val result = client.checkConnectionAsync(executable.toString()).future.get(3, TimeUnit.SECONDS)

            assertTrue("Expected success but got $result", result is EigenonCliResult.Success)
            val connection = (result as EigenonCliResult.Success).value
            assertEquals("0.2.0", connection.eigenonVersion)
            assertTrue(connection.capabilities.supportsOpenqasmImport("2.0"))
            assertTrue(connection.capabilities.supportsOpenqasmExport("3.0"))
            assertFalse(connection.capabilities.supportsOpenqasmImport("3.0"))
        } finally {
            commandExecutor.shutdownNow()
            ioExecutor.shutdownNow()
            directory.toFile().deleteRecursively()
        }
    }
}
