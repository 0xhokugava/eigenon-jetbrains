# Eigenon Quantum Toolkit for JetBrains

A JetBrains IDE plugin for editing OpenQASM files and configuring the Eigenon executable.

## Current capabilities

- OpenQASM 2.0 and OpenQASM 3.x `.qasm` file recognition
- Lexical syntax highlighting for declarations, types, built-in gates, constants, identifiers, literals, comments, operators, and punctuation
- Configurable colors under **Editor | Color Scheme | OpenQASM**
- Automatic discovery of the `eigenon` executable from `PATH`
- Manual executable selection and validation under **Settings | Tools | Eigenon**
- Asynchronous Eigenon CLI protocol v1 compatibility and capability checks

This initial release does not provide semantic validation, completion, formatting, run configurations, circuit execution, visualization, or debugging.

## Installation

### From JetBrains Marketplace

Open **Settings | Plugins | Marketplace**, search for **Eigenon Quantum Toolkit**, and select **Install**. The plugin is also available directly from the [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/35637-eigenon-quantum-toolkit).

### From a local build

Build the plugin distribution:

```shell
./gradlew buildPlugin
```

In the IDE, open **Settings | Plugins**, select the gear menu, choose **Install Plugin from Disk**, and select the ZIP from `build/distributions`.

## OpenQASM editor support

The plugin recognizes `.qasm` files and provides lexical syntax highlighting for OpenQASM 2.0 and OpenQASM 3.x. Keywords, types, declarations, built-in gates and constants, identifiers, literals, comments, operators, and punctuation use IDE-configurable colors under **Editor | Color Scheme | OpenQASM**.

This initial language layer works without the Eigenon executable. It does not yet provide structured parsing, semantic validation, completion, navigation, formatting, refactoring, or execution. OpenQASM 3 support is lexical and does not imply that the Eigenon runtime can import every OpenQASM 3 construct.

## Eigenon executable

The plugin discovers an `eigenon` executable from `PATH` by default. To use a specific installation, open **Settings | Tools | Eigenon** and select the executable manually. The configured path is stored only in the local IDE configuration and is not written to the project.

To install the executable from the Eigenon source repository:

```shell
git clone https://github.com/0xhokugava/eigenon.git
cd eigenon
cargo install --path .
```

OpenQASM editing works without the executable. The current plugin release validates and stores the executable location but does not yet run circuits from the IDE.

## Eigenon CLI protocol compatibility

CLI integration requires an Eigenon build that implements machine-readable protocol v1. The current Eigenon package version is `0.1.0`, but the plugin does not infer features from the package version. It checks the protocol and advertised capabilities directly with:

```shell
eigenon --version --format json
eigenon capabilities --format json
```

Open **Settings | Tools | Eigenon** and select **Check connection** to display the Eigenon version, protocol version, compatibility result, and detected OpenQASM capabilities. The check runs in the background. Changing the configured executable invalidates the previous result.

Protocol v1 currently advertises:

- OpenQASM 2.0 import
- OpenQASM 2.0 and 3.0 export
- supported commands, gates, and standard-input commands
- qubit ordering and execution/input resource limits

OpenQASM 3.0 import is not currently supported. Future editor and execution features must check `capabilities` rather than assume support from the Eigenon version.

The compatibility check invokes the executable directly without a shell, applies a timeout, bounds stdout and stderr, and accepts exactly one JSON document on stdout. Human-readable CLI output is never parsed.

### Troubleshooting

- **Eigenon was not found**: add `eigenon` to `PATH` or choose an absolute executable path under **Settings | Tools | Eigenon**.
- **Invalid JSON protocol output**: confirm that the selected binary supports `--format json` and does not write banners or other text to stdout in JSON mode.
- **Compatibility check timed out**: run the two protocol commands above in a terminal, then check whether the binary or its installation is blocked or unresponsive.
- **Incompatible protocol version**: install an Eigenon build that supports protocol v1. Package version alone is not a compatibility guarantee.
- **OpenQASM feature unavailable**: consult the capability summary. In particular, OpenQASM 3.0 import is not part of protocol v1's current Eigenon feature set.

## Development

The project scaffold follows the official [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template) and uses the IntelliJ Platform Gradle Plugin 2.x.

Prerequisites:

- JDK 21

Common tasks:

```shell
./gradlew check
./gradlew buildPlugin
./gradlew verifyPlugin
./gradlew runIde
```

The built plugin ZIP is written to `build/distributions`. CI runs the build, platform tests, and Plugin Verifier for pushes to `master` and for pull requests.

## Related project

The plugin is powered by the [Eigenon](https://github.com/0xhokugava/eigenon).

## Support and project links

- [Issue tracker](https://github.com/0xhokugava/eigenon-jetbrains/issues)
- [Development roadmap](ROADMAP.md)
- [Security policy](SECURITY.md)
- [Contributing guide](CONTRIBUTING.md)
- [GNU General Public License v3.0](LICENSE)
