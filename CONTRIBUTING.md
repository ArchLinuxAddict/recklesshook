# Contributing

Thanks for your interest in Reckless LSPosed. Bug reports, fixes, and documentation improvements are welcome.

## Getting started

1. Install JDK 17 and an Android SDK with platform `android-37.0` and build-tools `36.0.0`.
2. Create `local.properties` with `sdk.dir=...` (this file is git-ignored).
3. Build the release variant: `./gradlew :app:assembleRelease`.

Release builds work without a keystore. Do not commit keystores, `keystore.properties`, or passwords.

## Guidelines

- Keep the package name `com.reckless.chessmodule`. Changing it breaks upgrades on devices that already have the module installed.
- Hook code must no-op safely when a target class or method is missing. Target apps update often.
- Do not add runtime downloads, telemetry, or network access to the module.
- Match the existing Kotlin style and the `.editorconfig` settings.
- Keep changes focused. One logical change per pull request.
- Do not add the engine binary to a pull request unless the change is an engine update. Explain the upstream commit in that case.

## Pull requests

1. Fork the repository and create a topic branch.
2. Make sure `./gradlew :app:assembleRelease` succeeds.
3. Fill in the pull request template, including how you tested on a device.
4. Use conventional commit messages (for example `feat:`, `fix:`, `docs:`, `chore:`).

## Reporting bugs

Use the bug report issue template. Include your module version, target app version, framework (LSPosed or Vector), Android version, and the relevant logcat output (tag `RecklessChess`).

## Conduct

Participation is governed by the [Code of Conduct](CODE_OF_CONDUCT.md). Security issues must follow [SECURITY.md](SECURITY.md).
