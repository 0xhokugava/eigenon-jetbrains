package io.eigenon.jetbrains.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import io.eigenon.jetbrains.cli.EigenonCliCall
import io.eigenon.jetbrains.cli.EigenonCliClient
import io.eigenon.jetbrains.cli.EigenonCliError
import io.eigenon.jetbrains.cli.EigenonCliResult
import io.eigenon.jetbrains.cli.EigenonConnectionChecker
import io.eigenon.jetbrains.cli.EigenonConnectionInfo
import io.eigenon.jetbrains.executable.EigenonExecutableResolution
import io.eigenon.jetbrains.executable.EigenonExecutableResolver
import io.eigenon.jetbrains.executable.EigenonExecutableSource
import io.eigenon.jetbrains.executable.InvalidExecutableReason
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

internal class EigenonSettingsComponent(
    private val resolver: EigenonExecutableResolver = EigenonExecutableResolver.getInstance(),
    private val connectionChecker: EigenonConnectionChecker = EigenonCliClient.getInstance(),
) {
    private val executablePathField = TextFieldWithBrowseButton()
    private val statusLabel = JBLabel()
    private val autoDetectButton = JButton("Auto-detect from PATH")
    private val checkConnectionButton = JButton("Check connection")
    private val compatibilityLabel = JBLabel(NOT_CHECKED_TEXT)
    private val versionLabel = JBLabel(EMPTY_VALUE_TEXT)
    private val protocolLabel = JBLabel(EMPTY_VALUE_TEXT)
    private val capabilitiesLabel = JBLabel(EMPTY_VALUE_TEXT)
    private var validationGeneration = 0
    private var connectionGeneration = 0
    private var activeConnectionCheck: EigenonCliCall<EigenonConnectionInfo>? = null
    private var disposed = false

    val panel: JPanel

    var executablePath: String
        get() = executablePathField.text.trim()
        set(value) {
            val previousValue = executablePathField.text
            executablePathField.text = value
            if (previousValue == value) {
                refreshStatus()
                invalidateConnectionResult()
            }
        }

    val preferredFocusedComponent: JComponent
        get() = executablePathField

    init {
        val descriptor = FileChooserDescriptorFactory
            .createSingleFileOrExecutableAppDescriptor()
            .withTitle("Select Eigenon Executable")
            .withDescription("Select the Eigenon command-line executable.")
        executablePathField.addBrowseFolderListener(null, descriptor)
        executablePathField.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(event: DocumentEvent) {
                    refreshStatus()
                    invalidateConnectionResult()
                }
            },
        )

        autoDetectButton.addActionListener {
            executablePathField.text = ""
        }
        checkConnectionButton.addActionListener {
            checkConnection()
        }

        val actionsPanel = JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
            add(autoDetectButton)
            add(JPanel().apply { preferredSize = java.awt.Dimension(8, 1) })
            add(checkConnectionButton)
        }

        panel = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Eigenon executable:"), executablePathField, 1, false)
            .addComponent(actionsPanel, 1)
            .addComponent(
                JBLabel("Leave the path empty to discover the eigenon executable from PATH."),
                1,
            )
            .addComponent(statusLabel, 1)
            .addSeparator(1)
            .addLabeledComponent(JBLabel("Compatibility:"), compatibilityLabel, 1, false)
            .addLabeledComponent(JBLabel("Eigenon version:"), versionLabel, 1, false)
            .addLabeledComponent(JBLabel("Protocol version:"), protocolLabel, 1, false)
            .addLabeledComponent(JBLabel("OpenQASM capabilities:"), capabilitiesLabel, 1, false)
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    fun dispose() {
        disposed = true
        validationGeneration++
        connectionGeneration++
        activeConnectionCheck?.cancel()
        activeConnectionCheck = null
    }

    internal val connectionStatusText: String
        get() = compatibilityLabel.text

    internal val executableStatusText: String
        get() = statusLabel.text

    internal fun checkConnection() {
        activeConnectionCheck?.cancel()
        val generation = ++connectionGeneration
        checkConnectionButton.isEnabled = false
        compatibilityLabel.text = "Checking compatibility…"
        versionLabel.text = EMPTY_VALUE_TEXT
        protocolLabel.text = EMPTY_VALUE_TEXT
        capabilitiesLabel.text = EMPTY_VALUE_TEXT

        val call = connectionChecker.checkConnectionAsync(executablePath)
        activeConnectionCheck = call
        call.future.whenComplete { result, error ->
            invokeLater {
                if (disposed || generation != connectionGeneration) {
                    return@invokeLater
                }
                activeConnectionCheck = null
                checkConnectionButton.isEnabled = true
                if (error != null || result == null) {
                    showConnectionFailure(EigenonCliError.ProcessStartFailed)
                    return@invokeLater
                }
                when (result) {
                    is EigenonCliResult.Success -> showConnectionSuccess(result.value)
                    is EigenonCliResult.Failure -> showConnectionFailure(result.error)
                }
            }
        }
    }

    private fun refreshStatus() {
        val configuredPath = executablePath
        val generation = ++validationGeneration
        statusLabel.text = "Checking Eigenon executable…"

        resolver.resolveAsync(configuredPath).whenComplete { resolution, error ->
            invokeLater {
                if (disposed || generation != validationGeneration) {
                    return@invokeLater
                }

                statusLabel.text = if (error == null) {
                    describe(resolution)
                } else {
                    "Unable to check the Eigenon executable."
                }
            }
        }
    }

    private fun invokeLater(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application == null) {
            SwingUtilities.invokeLater(action)
        } else {
            application.invokeLater(action)
        }
    }

    private fun invalidateConnectionResult() {
        connectionGeneration++
        activeConnectionCheck?.cancel()
        activeConnectionCheck = null
        checkConnectionButton.isEnabled = true
        compatibilityLabel.text = NOT_CHECKED_TEXT
        versionLabel.text = EMPTY_VALUE_TEXT
        protocolLabel.text = EMPTY_VALUE_TEXT
        capabilitiesLabel.text = EMPTY_VALUE_TEXT
    }

    private fun showConnectionSuccess(info: EigenonConnectionInfo) {
        compatibilityLabel.text = "Compatible with Eigenon CLI protocol v${info.protocolVersion}."
        versionLabel.text = info.eigenonVersion
        protocolLabel.text = info.protocolVersion.toString()
        val importVersions = info.capabilities.openqasmImport.sorted().ifEmpty { listOf("none") }
        val exportVersions = info.capabilities.openqasmExport.sorted().ifEmpty { listOf("none") }
        val openqasm3Import = if (info.capabilities.supportsOpenqasmImport("3.0")) {
            "OpenQASM 3 import available"
        } else {
            "OpenQASM 3 import unavailable"
        }
        capabilitiesLabel.text =
            "Import: ${importVersions.joinToString()}; export: ${exportVersions.joinToString()}; " +
                "$openqasm3Import; ${info.capabilities.gates.size} gates."
    }

    private fun showConnectionFailure(error: EigenonCliError) {
        compatibilityLabel.text = describe(error)
        if (error is EigenonCliError.UnsupportedProtocolVersion) {
            protocolLabel.text = error.actual.toString()
        }
    }

    private fun describe(error: EigenonCliError): String = when (error) {
        EigenonCliError.ExecutableNotFound ->
            "Eigenon was not found. Configure an executable or add it to PATH."

        is EigenonCliError.InvalidExecutablePath ->
            "The configured Eigenon executable path is invalid."

        EigenonCliError.ProcessStartFailed ->
            "Eigenon could not be started."

        is EigenonCliError.Timeout ->
            "The Eigenon compatibility check timed out."

        EigenonCliError.Cancelled ->
            "The Eigenon compatibility check was cancelled."

        is EigenonCliError.OutputLimitExceeded ->
            "Eigenon produced too much output during the compatibility check."

        is EigenonCliError.NonZeroExit ->
            "Eigenon exited with code ${error.exitCode} without a valid protocol response."

        is EigenonCliError.InvalidProtocolOutput ->
            "Eigenon returned invalid JSON protocol output."

        is EigenonCliError.UnsupportedProtocolVersion ->
            "Incompatible Eigenon CLI protocol v${error.actual}; protocol v${error.supported} is required."

        is EigenonCliError.StructuredDiagnostics -> {
            val diagnostic = error.diagnostics.firstOrNull()
            if (diagnostic == null) {
                "Eigenon reported an error."
            } else {
                "Eigenon reported ${diagnostic.code.value}: ${diagnostic.message}"
            }
        }
    }

    private fun describe(resolution: EigenonExecutableResolution): String = when (resolution) {
        is EigenonExecutableResolution.Found -> when (resolution.source) {
            EigenonExecutableSource.CONFIGURED ->
                "Valid executable: ${resolution.path}"

            EigenonExecutableSource.PATH ->
                "Detected on PATH: ${resolution.path}"
        }

        is EigenonExecutableResolution.InvalidConfiguredPath -> when (resolution.reason) {
            InvalidExecutableReason.INVALID_PATH -> "The configured path is not valid."
            InvalidExecutableReason.NOT_ABSOLUTE -> "Choose an absolute path to the Eigenon executable."
            InvalidExecutableReason.DOES_NOT_EXIST -> "The configured path does not exist."
            InvalidExecutableReason.NOT_A_FILE -> "The configured path is not a file."
            InvalidExecutableReason.NOT_EXECUTABLE -> "The configured file is not executable."
        }

        EigenonExecutableResolution.NotFound ->
            "Eigenon was not found on PATH. Choose the executable manually or add it to PATH."
    }

    private companion object {
        const val NOT_CHECKED_TEXT = "Not checked."
        const val EMPTY_VALUE_TEXT = "—"
    }
}
