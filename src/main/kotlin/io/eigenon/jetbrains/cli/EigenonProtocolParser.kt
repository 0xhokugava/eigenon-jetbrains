package io.eigenon.jetbrains.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

internal class EigenonProtocolParser(
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun parseVersion(stdout: String): EigenonCliResult<EigenonProtocolEnvelope<EigenonVersionResult>> =
        parse(stdout, expectedCommand = "version") { result ->
            requireKind(result, "version")
            EigenonVersionResult(version = result.requiredString("version"))
        }

    fun parseCapabilities(
        stdout: String,
    ): EigenonCliResult<EigenonProtocolEnvelope<EigenonCapabilitiesResult>> =
        parse(stdout, expectedCommand = "capabilities") { result ->
            requireKind(result, "capabilities")
            val capabilities = result.requiredObject("capabilities")
            EigenonCapabilitiesResult(
                EigenonCapabilities(
                    commands = capabilities.requiredStringSet("commands"),
                    outputFormats = capabilities.requiredStringSet("output_formats"),
                    openqasmImport = capabilities.requiredStringSet("openqasm_import"),
                    openqasmExport = capabilities.requiredStringSet("openqasm_export"),
                    gates = capabilities.requiredStringSet("gates"),
                    stdinCommands = capabilities.requiredStringSet("stdin_commands"),
                    qubitOrdering = capabilities.requiredString("qubit_ordering"),
                    maxExecutionQubits = capabilities.requiredNonNegativeLong("max_execution_qubits"),
                    maxExecutionWorkUnits = capabilities.requiredNonNegativeLong("max_execution_work_units"),
                    maxOpenqasmInputBytes = capabilities.requiredNonNegativeLong("max_openqasm_input_bytes"),
                ),
            )
        }

    private fun <T> parse(
        stdout: String,
        expectedCommand: String,
        parseResult: (JsonObject) -> T,
    ): EigenonCliResult<EigenonProtocolEnvelope<T>> {
        val document = when (val extraction = extractSingleJsonObject(stdout)) {
            is DocumentExtraction.Success -> extraction.document
            is DocumentExtraction.Failure -> return EigenonCliResult.Failure(
                EigenonCliError.InvalidProtocolOutput(extraction.problem),
            )
        }

        val root = try {
            json.parseToJsonElement(document).jsonObject
        } catch (_: RuntimeException) {
            return EigenonCliResult.Failure(
                EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.MALFORMED_JSON),
            )
        }

        return try {
            val protocolVersion = root.requiredInt("protocol_version")
            if (protocolVersion != SUPPORTED_EIGENON_PROTOCOL_VERSION) {
                return EigenonCliResult.Failure(
                    EigenonCliError.UnsupportedProtocolVersion(protocolVersion),
                )
            }

            val eigenonVersion = root.requiredString("eigenon_version")
            val status = root.requiredStatus("status")
            val command = root.requiredString("command")
            if (command != expectedCommand) {
                throw ProtocolStructureException()
            }

            val diagnostics = root.requiredArray("diagnostics").map(::parseDiagnostic)
            val result = when (status) {
                EigenonResponseStatus.SUCCESS -> parseResult(root.requiredObject("result"))
                EigenonResponseStatus.ERROR -> null
            }

            if (status == EigenonResponseStatus.ERROR && diagnostics.isEmpty()) {
                throw ProtocolStructureException()
            }

            EigenonCliResult.Success(
                EigenonProtocolEnvelope(
                    protocolVersion = protocolVersion,
                    eigenonVersion = eigenonVersion,
                    status = status,
                    command = command,
                    result = result,
                    diagnostics = diagnostics,
                ),
            )
        } catch (_: ProtocolStructureException) {
            EigenonCliResult.Failure(
                EigenonCliError.InvalidProtocolOutput(EigenonProtocolOutputProblem.INVALID_ENVELOPE),
            )
        }
    }

    private fun parseDiagnostic(element: JsonElement): EigenonDiagnostic {
        val diagnostic = element.asObject()
        val severity = when (diagnostic.requiredString("severity")) {
            "error" -> EigenonDiagnosticSeverity.ERROR
            "warning" -> EigenonDiagnosticSeverity.WARNING
            else -> throw ProtocolStructureException()
        }
        val source = diagnostic.optionalObject("source")?.let(::parseSource)
        return EigenonDiagnostic(
            severity = severity,
            code = EigenonDiagnosticCode(diagnostic.requiredString("code")),
            message = diagnostic.requiredString("message"),
            source = source,
        )
    }

    private fun parseSource(source: JsonObject): EigenonSourceRange =
        EigenonSourceRange(
            path = source.requiredString("path"),
            start = source.optionalObject("start")?.let(::parsePosition),
            end = source.optionalObject("end")?.let(::parsePosition),
        )

    private fun parsePosition(position: JsonObject): EigenonSourcePosition {
        val line = position.requiredNonNegativeLong("line")
        val column = position.requiredNonNegativeLong("column")
        if (line == 0L || column == 0L) {
            throw ProtocolStructureException()
        }
        return EigenonSourcePosition(line, column)
    }

    private fun requireKind(result: JsonObject, expectedKind: String) {
        if (result.requiredString("kind") != expectedKind) {
            throw ProtocolStructureException()
        }
    }

    private fun extractSingleJsonObject(stdout: String): DocumentExtraction {
        if (stdout.isBlank()) {
            return DocumentExtraction.Failure(EigenonProtocolOutputProblem.EMPTY_STDOUT)
        }

        val first = stdout.indexOfFirst { !it.isWhitespace() }
        if (first < 0 || stdout[first] != '{') {
            return DocumentExtraction.Failure(EigenonProtocolOutputProblem.CONTAMINATED_STDOUT)
        }

        var depth = 0
        var inString = false
        var escaped = false
        for (index in first until stdout.length) {
            val character = stdout[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
                continue
            }

            when (character) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth < 0) {
                        return DocumentExtraction.Failure(EigenonProtocolOutputProblem.MALFORMED_JSON)
                    }
                    if (depth == 0) {
                        val remainder = stdout.substring(index + 1)
                        if (remainder.any { !it.isWhitespace() }) {
                            return DocumentExtraction.Failure(
                                EigenonProtocolOutputProblem.CONTAMINATED_STDOUT,
                            )
                        }
                        return DocumentExtraction.Success(stdout.substring(first, index + 1))
                    }
                }
            }
        }

        return DocumentExtraction.Failure(EigenonProtocolOutputProblem.MALFORMED_JSON)
    }

    private sealed interface DocumentExtraction {
        data class Success(val document: String) : DocumentExtraction
        data class Failure(val problem: EigenonProtocolOutputProblem) : DocumentExtraction
    }

    private class ProtocolStructureException : RuntimeException()

    private fun JsonElement.asObject(): JsonObject =
        this as? JsonObject ?: throw ProtocolStructureException()

    private fun JsonObject.requiredString(name: String): String =
        (this[name] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf { it.isNotEmpty() }
            ?: throw ProtocolStructureException()

    private fun JsonObject.requiredInt(name: String): Int =
        (this[name] as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.intOrNull
            ?: throw ProtocolStructureException()

    private fun JsonObject.requiredNonNegativeLong(name: String): Long =
        ((this[name] as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.longOrNull
            ?: throw ProtocolStructureException())
            .takeIf { it >= 0L }
            ?: throw ProtocolStructureException()

    private fun JsonObject.requiredStatus(name: String): EigenonResponseStatus =
        when (requiredString(name)) {
            "success" -> EigenonResponseStatus.SUCCESS
            "error" -> EigenonResponseStatus.ERROR
            else -> throw ProtocolStructureException()
        }

    private fun JsonObject.requiredArray(name: String): JsonArray =
        this[name] as? JsonArray ?: throw ProtocolStructureException()

    private fun JsonObject.requiredObject(name: String): JsonObject =
        this[name] as? JsonObject ?: throw ProtocolStructureException()

    private fun JsonObject.optionalObject(name: String): JsonObject? = when (val value = this[name]) {
        null -> null
        is JsonObject -> value
        else -> throw ProtocolStructureException()
    }

    private fun JsonObject.requiredStringSet(name: String): Set<String> =
        requiredArray(name).mapTo(linkedSetOf()) { element ->
            (element as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf { it.isNotEmpty() }
                ?: throw ProtocolStructureException()
        }
}
