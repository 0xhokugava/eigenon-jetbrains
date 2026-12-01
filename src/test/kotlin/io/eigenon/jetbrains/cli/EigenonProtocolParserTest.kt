package io.eigenon.jetbrains.cli

import junit.framework.TestCase

class EigenonProtocolParserTest : TestCase() {
    private val parser = EigenonProtocolParser()

    fun testParsesVersionResponse() {
        val result = parser.parseVersion(versionResponse())

        val envelope = assertSuccess(result)
        assertEquals(1, envelope.protocolVersion)
        assertEquals("0.2.0", envelope.eigenonVersion)
        assertEquals(EigenonResponseStatus.SUCCESS, envelope.status)
        assertEquals("version", envelope.command)
        assertEquals("0.2.0", envelope.result?.version)
        assertTrue(envelope.diagnostics.isEmpty())
    }

    fun testParsesEveryCapabilityField() {
        val result = parser.parseCapabilities(capabilitiesResponse())

        val capabilities = assertSuccess(result).result!!.capabilities
        assertEquals(
            setOf("version", "capabilities", "run", "export-openqasm", "import-openqasm"),
            capabilities.commands,
        )
        assertEquals(setOf("human", "json"), capabilities.outputFormats)
        assertEquals(setOf("2.0"), capabilities.openqasmImport)
        assertEquals(setOf("2.0", "3.0"), capabilities.openqasmExport)
        assertEquals(setOf("h", "cnot", "u3"), capabilities.gates)
        assertEquals(setOf("import-openqasm"), capabilities.stdinCommands)
        assertEquals("little_endian_lsb0", capabilities.qubitOrdering)
        assertEquals(16L, capabilities.maxExecutionQubits)
        assertEquals(16_777_216L, capabilities.maxExecutionWorkUnits)
        assertEquals(8_388_608L, capabilities.maxOpenqasmInputBytes)
        assertTrue(capabilities.supportsOpenqasmImport("2.0"))
        assertFalse(capabilities.supportsOpenqasmImport("3.0"))
        assertTrue(capabilities.supportsOpenqasmExport("3.0"))
        assertTrue(capabilities.supportsGate("u3"))
    }

    fun testIgnoresAdditiveUnknownFields() {
        val response = capabilitiesResponse()
            .replace("\"diagnostics\": []", "\"future_envelope_field\": true, \"diagnostics\": []")
            .replace(
                "\"max_openqasm_input_bytes\": 8388608",
                "\"max_openqasm_input_bytes\": 8388608, \"future_capability\": [\"value\"]",
            )

        val capabilities = assertSuccess(parser.parseCapabilities(response)).result!!.capabilities

        assertEquals(setOf("2.0"), capabilities.openqasmImport)
    }

    fun testReturnsCompatibilityErrorForUnsupportedProtocolVersion() {
        val result = parser.parseVersion(versionResponse().replace("\"protocol_version\": 1", "\"protocol_version\": 2"))

        val error = assertFailure(result)
        assertEquals(EigenonCliError.UnsupportedProtocolVersion(2), error)
    }

    fun testRejectsQuotedProtocolVersion() {
        val response = versionResponse().replace("\"protocol_version\": 1", "\"protocol_version\": \"1\"")

        val error = assertFailure(parser.parseVersion(response))

        assertEquals(
            EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.INVALID_ENVELOPE),
            error,
        )
    }

    fun testRejectsQuotedNumericCapabilityLimit() {
        val response = capabilitiesResponse().replace(
            "\"max_execution_qubits\": 16",
            "\"max_execution_qubits\": \"16\"",
        )

        val error = assertFailure(parser.parseCapabilities(response))

        assertEquals(
            EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.INVALID_ENVELOPE),
            error,
        )
    }

    fun testRejectsMalformedJson() {
        val error = assertFailure(parser.parseVersion("{\"protocol_version\": 1"))

        assertEquals(
            EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.MALFORMED_JSON),
            error,
        )
    }

    fun testRejectsEmptyStdout() {
        val error = assertFailure(parser.parseVersion("  \n\t"))

        assertEquals(
            EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.EMPTY_STDOUT),
            error,
        )
    }

    fun testRejectsTextBeforeJson() {
        val error = assertFailure(parser.parseVersion("Eigenon banner\n${versionResponse()}"))

        assertEquals(
            EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.CONTAMINATED_STDOUT),
            error,
        )
    }

    fun testRejectsTextAfterJson() {
        val error = assertFailure(parser.parseVersion("${versionResponse()}trailing output"))

        assertEquals(
            EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.CONTAMINATED_STDOUT),
            error,
        )
    }

    fun testAllowsOnlyWhitespaceAfterJson() {
        val envelope = assertSuccess(parser.parseVersion(" \n${versionResponse()} \r\n\t"))

        assertEquals("0.2.0", envelope.result?.version)
    }

    fun testParsesStructuredDiagnosticAndUnknownAdditiveCode() {
        val result = parser.parseVersion(
            """
            {
              "protocol_version": 1,
              "eigenon_version": "0.2.0",
              "status": "error",
              "command": "version",
              "diagnostics": [{
                "severity": "error",
                "code": "future_diagnostic",
                "message": "Future diagnostic",
                "source": {
                  "path": "circuit.qasm",
                  "start": {"line": 2, "column": 3},
                  "end": {"line": 2, "column": 4}
                },
                "future_field": 1
              }]
            }
            """.trimIndent(),
        )

        val diagnostic = assertSuccess(result).diagnostics.single()
        assertEquals(EigenonDiagnosticCode("future_diagnostic"), diagnostic.code)
        assertEquals(EigenonSourcePosition(2, 3), diagnostic.source?.start)
        assertEquals(EigenonSourcePosition(2, 4), diagnostic.source?.end)
    }

    private fun versionResponse(): String =
        """
        {
          "protocol_version": 1,
          "eigenon_version": "0.2.0",
          "status": "success",
          "command": "version",
          "result": {"kind": "version", "version": "0.2.0"},
          "diagnostics": []
        }
        """.trimIndent()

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
              "commands": ["version", "capabilities", "run", "export-openqasm", "import-openqasm"],
              "output_formats": ["human", "json"],
              "openqasm_import": ["2.0"],
              "openqasm_export": ["2.0", "3.0"],
              "gates": ["h", "cnot", "u3"],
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

    private fun <T> assertSuccess(result: EigenonCliResult<T>): T {
        assertTrue("Expected success but got $result", result is EigenonCliResult.Success)
        return (result as EigenonCliResult.Success).value
    }

    private fun assertFailure(result: EigenonCliResult<*>): EigenonCliError {
        assertTrue("Expected failure but got $result", result is EigenonCliResult.Failure)
        return (result as EigenonCliResult.Failure).error
    }
}
