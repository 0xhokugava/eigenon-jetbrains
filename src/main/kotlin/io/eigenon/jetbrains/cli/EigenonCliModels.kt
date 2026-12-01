package io.eigenon.jetbrains.cli

import io.eigenon.jetbrains.executable.InvalidExecutableReason
import java.nio.file.Path

const val SUPPORTED_EIGENON_PROTOCOL_VERSION: Int = 1

enum class EigenonResponseStatus {
    SUCCESS,
    ERROR,
}

enum class EigenonDiagnosticSeverity {
    ERROR,
    WARNING,
}

@JvmInline
value class EigenonDiagnosticCode(val value: String) {
    companion object {
        val INVALID_ARGUMENTS = EigenonDiagnosticCode("invalid_arguments")
        val INVALID_QUBIT_COUNT = EigenonDiagnosticCode("invalid_qubit_count")
        val INVALID_GATE = EigenonDiagnosticCode("invalid_gate")
        val INPUT_IO = EigenonDiagnosticCode("input_io")
        val INPUT_TOO_LARGE = EigenonDiagnosticCode("input_too_large")
        val INVALID_INPUT_ENCODING = EigenonDiagnosticCode("invalid_input_encoding")
        val QUBIT_LIMIT_EXCEEDED = EigenonDiagnosticCode("qubit_limit_exceeded")
        val EXECUTION_BUDGET_EXCEEDED = EigenonDiagnosticCode("execution_budget_exceeded")
        val OPENQASM_SYNTAX = EigenonDiagnosticCode("openqasm_syntax")
        val UNSUPPORTED_OPENQASM_VERSION = EigenonDiagnosticCode("unsupported_openqasm_version")
        val UNSUPPORTED_OPENQASM_FEATURE = EigenonDiagnosticCode("unsupported_openqasm_feature")
        val UNSUPPORTED_OPENQASM_INCLUDE = EigenonDiagnosticCode("unsupported_openqasm_include")
        val UNKNOWN_OPENQASM_GATE = EigenonDiagnosticCode("unknown_openqasm_gate")
        val OPENQASM_SEMANTIC = EigenonDiagnosticCode("openqasm_semantic")
        val MISSING_QUANTUM_REGISTER = EigenonDiagnosticCode("missing_quantum_register")
        val UNSUPPORTED_EXPORT_OPERATION = EigenonDiagnosticCode("unsupported_export_operation")
        val UNSUPPORTED_JSON_COMMAND = EigenonDiagnosticCode("unsupported_json_command")
        val EXECUTION_FAILED = EigenonDiagnosticCode("execution_failed")
    }
}

data class EigenonSourcePosition(
    val line: Long,
    val column: Long,
)

data class EigenonSourceRange(
    val path: String,
    val start: EigenonSourcePosition? = null,
    val end: EigenonSourcePosition? = null,
)

data class EigenonDiagnostic(
    val severity: EigenonDiagnosticSeverity,
    val code: EigenonDiagnosticCode,
    val message: String,
    val source: EigenonSourceRange? = null,
)

data class EigenonProtocolEnvelope<out T>(
    val protocolVersion: Int,
    val eigenonVersion: String,
    val status: EigenonResponseStatus,
    val command: String,
    val result: T?,
    val diagnostics: List<EigenonDiagnostic>,
)

data class EigenonVersionResult(
    val version: String,
)

data class EigenonCapabilitiesResult(
    val capabilities: EigenonCapabilities,
)

data class EigenonCapabilities(
    val commands: Set<String>,
    val outputFormats: Set<String>,
    val openqasmImport: Set<String>,
    val openqasmExport: Set<String>,
    val gates: Set<String>,
    val stdinCommands: Set<String>,
    val qubitOrdering: String,
    val maxExecutionQubits: Long,
    val maxExecutionWorkUnits: Long,
    val maxOpenqasmInputBytes: Long,
) {
    fun supportsCommand(command: String): Boolean = command in commands

    fun supportsGate(gate: String): Boolean = gate in gates

    fun supportsOpenqasmImport(version: String): Boolean = version in openqasmImport

    fun supportsOpenqasmExport(version: String): Boolean = version in openqasmExport
}

data class EigenonConnectionInfo(
    val executable: Path,
    val eigenonVersion: String,
    val protocolVersion: Int,
    val capabilities: EigenonCapabilities,
)

enum class EigenonOutputStream {
    STDOUT,
    STDERR,
}

enum class EigenonProtocolOutputProblem {
    EMPTY_STDOUT,
    INVALID_UTF8,
    MALFORMED_JSON,
    CONTAMINATED_STDOUT,
    INVALID_ENVELOPE,
    UNEXPECTED_RESPONSE,
}

sealed interface EigenonCliError {
    data object ExecutableNotFound : EigenonCliError

    data class InvalidExecutablePath(
        val reason: InvalidExecutableReason,
    ) : EigenonCliError

    data object ProcessStartFailed : EigenonCliError

    data class Timeout(
        val timeoutMillis: Long,
    ) : EigenonCliError

    data object Cancelled : EigenonCliError

    data class OutputLimitExceeded(
        val stream: EigenonOutputStream,
        val limitBytes: Int,
    ) : EigenonCliError

    data class NonZeroExit(
        val exitCode: Int,
        val outputProblem: EigenonProtocolOutputProblem? = null,
    ) : EigenonCliError

    data class InvalidProtocolOutput(
        val problem: EigenonProtocolOutputProblem,
    ) : EigenonCliError

    data class UnsupportedProtocolVersion(
        val actual: Int,
        val supported: Int = SUPPORTED_EIGENON_PROTOCOL_VERSION,
    ) : EigenonCliError

    data class StructuredDiagnostics(
        val exitCode: Int,
        val diagnostics: List<EigenonDiagnostic>,
    ) : EigenonCliError
}

sealed interface EigenonCliResult<out T> {
    data class Success<T>(val value: T) : EigenonCliResult<T>

    data class Failure(val error: EigenonCliError) : EigenonCliResult<Nothing>
}
