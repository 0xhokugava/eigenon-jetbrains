package io.eigenon.jetbrains.cli

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.util.concurrency.AppExecutorUtil
import io.eigenon.jetbrains.executable.EigenonExecutableResolution
import io.eigenon.jetbrains.executable.EigenonExecutableResolver
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

internal class EigenonCliCall<T>(
    val future: CompletableFuture<EigenonCliResult<T>>,
    private val cancellationSource: EigenonCancellationSource,
) {
    fun cancel() {
        cancellationSource.cancel()
    }
}

internal fun interface EigenonConnectionChecker {
    fun checkConnectionAsync(configuredPath: String): EigenonCliCall<EigenonConnectionInfo>
}

@Service(Service.Level.APP)
internal class EigenonCliClient(
    private val resolveExecutable: (String) -> EigenonExecutableResolution = { configuredPath: String ->
        EigenonExecutableResolver.getInstance().resolve(configuredPath)
    },
    private val runner: EigenonCommandRunner = EigenonProcessRunner(),
    private val parser: EigenonProtocolParser = EigenonProtocolParser(),
    private val executor: Executor = AppExecutorUtil.getAppExecutorService(),
    private val timeout: Duration = DEFAULT_TIMEOUT,
    private val outputLimitBytes: Int = DEFAULT_OUTPUT_LIMIT_BYTES,
) : EigenonConnectionChecker {
    override fun checkConnectionAsync(configuredPath: String): EigenonCliCall<EigenonConnectionInfo> =
        submit(configuredPath) { executable, cancellationToken ->
            val version = execute(
                executable = executable,
                arguments = VERSION_ARGUMENTS,
                cancellationToken = cancellationToken,
                parse = parser::parseVersion,
            )
            if (version is EigenonCliResult.Failure) {
                return@submit version
            }
            version as EigenonCliResult.Success

            val capabilities = execute(
                executable = executable,
                arguments = CAPABILITIES_ARGUMENTS,
                cancellationToken = cancellationToken,
                parse = parser::parseCapabilities,
            )
            if (capabilities is EigenonCliResult.Failure) {
                return@submit capabilities
            }
            capabilities as EigenonCliResult.Success

            val versionEnvelope = version.value
            val capabilitiesEnvelope = capabilities.value
            val versionResult = versionEnvelope.result
                ?: return@submit unexpectedResponse()
            val capabilitiesResult = capabilitiesEnvelope.result
                ?: return@submit unexpectedResponse()
            if (
                versionResult.version != versionEnvelope.eigenonVersion ||
                capabilitiesEnvelope.eigenonVersion != versionEnvelope.eigenonVersion ||
                capabilitiesEnvelope.protocolVersion != versionEnvelope.protocolVersion
            ) {
                return@submit unexpectedResponse()
            }

            EigenonCliResult.Success(
                EigenonConnectionInfo(
                    executable = executable,
                    eigenonVersion = versionResult.version,
                    protocolVersion = versionEnvelope.protocolVersion,
                    capabilities = capabilitiesResult.capabilities,
                ),
            )
        }

    internal fun versionAsync(configuredPath: String): EigenonCliCall<EigenonProtocolEnvelope<EigenonVersionResult>> =
        submit(configuredPath) { executable, cancellationToken ->
            execute(
                executable = executable,
                arguments = VERSION_ARGUMENTS,
                cancellationToken = cancellationToken,
                parse = parser::parseVersion,
            )
        }

    internal fun capabilitiesAsync(
        configuredPath: String,
    ): EigenonCliCall<EigenonProtocolEnvelope<EigenonCapabilitiesResult>> =
        submit(configuredPath) { executable, cancellationToken ->
            execute(
                executable = executable,
                arguments = CAPABILITIES_ARGUMENTS,
                cancellationToken = cancellationToken,
                parse = parser::parseCapabilities,
            )
        }

    private fun <T> submit(
        configuredPath: String,
        operation: (Path, EigenonCancellationToken) -> EigenonCliResult<T>,
    ): EigenonCliCall<T> {
        val cancellationSource = EigenonCancellationSource()
        val future = CompletableFuture.supplyAsync(
            {
                if (cancellationSource.token.isCancelled) {
                    return@supplyAsync EigenonCliResult.Failure(EigenonCliError.Cancelled)
                }
                when (val resolution = resolveExecutable(configuredPath)) {
                    is EigenonExecutableResolution.Found -> try {
                        operation(resolution.path, cancellationSource.token)
                    } catch (_: Exception) {
                        EigenonCliResult.Failure(EigenonCliError.ProcessStartFailed)
                    }

                    is EigenonExecutableResolution.InvalidConfiguredPath ->
                        EigenonCliResult.Failure(
                            EigenonCliError.InvalidExecutablePath(resolution.reason),
                        )

                    EigenonExecutableResolution.NotFound ->
                        EigenonCliResult.Failure(EigenonCliError.ExecutableNotFound)
                }
            },
            executor,
        )
        return EigenonCliCall(future, cancellationSource)
    }

    private fun <T> execute(
        executable: Path,
        arguments: List<String>,
        cancellationToken: EigenonCancellationToken,
        parse: (String) -> EigenonCliResult<EigenonProtocolEnvelope<T>>,
    ): EigenonCliResult<EigenonProtocolEnvelope<T>> {
        val processResult = runner.run(
            EigenonProcessRequest(
                executable = executable,
                arguments = arguments,
                timeout = timeout,
                outputLimitBytes = outputLimitBytes,
            ),
            cancellationToken,
        )
        return when (processResult) {
            is EigenonProcessResult.Completed -> handleCompleted(processResult, parse)
            EigenonProcessResult.StartFailed ->
                EigenonCliResult.Failure(EigenonCliError.ProcessStartFailed)

            is EigenonProcessResult.TimedOut ->
                EigenonCliResult.Failure(EigenonCliError.Timeout(processResult.timeoutMillis))

            EigenonProcessResult.Cancelled ->
                EigenonCliResult.Failure(EigenonCliError.Cancelled)

            is EigenonProcessResult.OutputLimitExceeded ->
                EigenonCliResult.Failure(
                    EigenonCliError.OutputLimitExceeded(
                        processResult.stream,
                        processResult.limitBytes,
                    ),
                )

            is EigenonProcessResult.InvalidUtf8 ->
                EigenonCliResult.Failure(
                    EigenonCliError.InvalidProtocolOutput(
                        EigenonProtocolOutputProblem.INVALID_UTF8,
                    ),
                )
        }
    }

    private fun <T> handleCompleted(
        processResult: EigenonProcessResult.Completed,
        parse: (String) -> EigenonCliResult<EigenonProtocolEnvelope<T>>,
    ): EigenonCliResult<EigenonProtocolEnvelope<T>> {
        val parsed = parse(processResult.stdout)
        if (parsed is EigenonCliResult.Failure) {
            if (
                processResult.exitCode != 0 &&
                parsed.error is EigenonCliError.InvalidProtocolOutput
            ) {
                return EigenonCliResult.Failure(
                    EigenonCliError.NonZeroExit(
                        exitCode = processResult.exitCode,
                        outputProblem = parsed.error.problem,
                    ),
                )
            }
            return parsed
        }

        parsed as EigenonCliResult.Success
        val envelope = parsed.value
        if (envelope.status == EigenonResponseStatus.ERROR) {
            return EigenonCliResult.Failure(
                EigenonCliError.StructuredDiagnostics(
                    exitCode = processResult.exitCode,
                    diagnostics = envelope.diagnostics,
                ),
            )
        }
        if (processResult.exitCode != 0) {
            return EigenonCliResult.Failure(
                EigenonCliError.NonZeroExit(processResult.exitCode),
            )
        }
        return parsed
    }

    private fun unexpectedResponse(): EigenonCliResult.Failure =
        EigenonCliResult.Failure(
            EigenonCliError.InvalidProtocolOutput(
                EigenonProtocolOutputProblem.UNEXPECTED_RESPONSE,
            ),
        )

    companion object {
        private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(5)
        private const val DEFAULT_OUTPUT_LIMIT_BYTES = 1024 * 1024
        private val VERSION_ARGUMENTS = listOf("--version", "--format", "json")
        private val CAPABILITIES_ARGUMENTS = listOf("capabilities", "--format", "json")

        fun getInstance(): EigenonCliClient =
            ApplicationManager.getApplication().getService(EigenonCliClient::class.java)
    }
}
