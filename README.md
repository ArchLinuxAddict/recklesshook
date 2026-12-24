# RecklessHook

[![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-blue.svg)](LICENSE)
![Android 28+](https://img.shields.io/badge/Android-28%2B-3DDC84?logo=android&logoColor=white)
![LSPosed API 101-102](https://img.shields.io/badge/LSPosed%20API-101--102-orange)
![Reckless 0.10.0-dev](https://img.shields.io/badge/Reckless-0.10.0--dev-8A2BE2)

**RecklessHook** is an Xposed/LSPosed module that overlays the [Reckless](https://github.com/codedeliveryservice/Reckless) chess engine on the board in Chess.com and Checkmate. It reads the position the app is displaying, runs a local UCI search, and draws the best move, evaluation, and principal variations on top of the board.

> **Fair play:** using an engine during rated or live games violates the rules of chess platforms and can get your account banned. This project is intended for analysis, bot games, and research. See the [Disclaimer](#disclaimer).

<p align="center">
  <img src="docs/screenshots/chess-board.png" alt="Reckless overlay on Chess.com" width="30%">
  <img src="docs/screenshots/checkmate-board.png" alt="Reckless overlay on Checkmate" width="30%">
  <img src="docs/screenshots/module-ui.png" alt="RecklessHook settings screen" width="30%">
</p>

## Features

- **Best-move arrow** drawn on the board, with secondary arrows for MultiPV lines.
- **Evaluation** shown as a badge and, optionally, as a vertical eval bar beside the board.
- **Detail badge** with depth, score, and principal variation for the top line.
- **Time-based or depth-limited search** with a wall-clock watchdog so searches always finish.
- **Two board renderers supported**: the legacy Chess.com `ChessBoardView` and the newer `v2` board, plus Checkmate's `ChessBoardView`.
- **Settings app** with an engine test bench to verify the bundled binary on your device.
- **Settings sync through framework preferences**: changes made in the module app apply to the hooked apps without a restart.
- **Bundled Reckless engine** (arm64-v8a) with its NNUE network embedded, so nothing needs to be downloaded at runtime.

## Requirements

- Android 8.0 or newer (API 28+).
- An arm64-v8a device.
- Root with LSPosed or Vector (libxposed API 101 or 102), **or** a non-root setup using LSPatch (see [docs/INSTALL.md](docs/INSTALL.md)).
- Chess.com and/or Checkmate installed.

## Compatibility

| Target app | Package | Tested version |
| --- | --- | --- |
| Chess.com | `com.chess` | 4.10.40 |
| Checkmate | `com.splendapps.checkmate` | 3.0.22 |

Other versions may work, but the board classes are obfuscated and can change between releases. Check the [CHANGELOG](CHANGELOG.md) for the latest status.

## Installation

1. **Build or download** the APK (`recklesshook-v1.0.0.apk`).
2. **Install** it:
   ```sh
   adb install -r recklesshook-v1.0.0.apk
   ```
3. **Enable the module** in your LSPosed or Vector manager and select the scope:
   - `com.chess` (Chess.com)
   - `com.splendapps.checkmate` (Checkmate)
4. **Refresh the module path after reinstalling.** After every reinstall or update the framework may still point at the old APK path. Disable and re-enable the module, or use the framework's refresh action, then force-stop the target apps. Reboot if the old path persists.
5. Open Chess.com or Checkmate and start a game or analysis board. The overlay appears once a position is shown.

### Non-root installation (LSPatch)

RecklessHook also runs without root when embedded into a patched copy of the target app with
[JingMatrix's LSPatch](https://github.com/JingMatrix/LSPatch) (verified with LSPatch v1.2 build 487,
libxposed API 102, non-root Android 17, Chess.com 4.10.40).

1. Download the LSPatch CLI jar (`lspatch-v1.2-487-release.jar`) and have the app's split APKs
   (`base.apk`, `split_config.arm64_v8a.apk`, `split_config.xxhdpi.apk`) ready.
2. Run the helper script, which embeds the module, sets LSPatch signature bypass level 2, bundles
   `libreckless.so` into the patched arm64 split (the module's own native dir is unavailable under
   LSPatch), and re-signs the splits:
   ```sh
   LSPATCH_KEYSTORE=release.jks LSPATCH_KEYSTORE_PASS=... \
   LSPATCH_KEY_ALIAS=release LSPATCH_KEY_PASS=... \
   scripts/lspatch_patch.sh lspatch-v1.2-487-release.jar \
     dist/recklesshook-v1.0.0.apk ./out \
     base.apk split_config.arm64_v8a.apk split_config.xxhdpi.apk
   ```
3. Install the patched split set with `adb install-multiple -r --user 0 out/*.apk` and open the app.

LSPatch is verified with Chess.com. Checkmate's PairIP protection is not handled under LSPatch
(use the companion `repairipfix` module with root). Patched copies do not receive Play updates;
re-patch after app updates. See [docs/INSTALL.md](docs/INSTALL.md#non-root-installation-lspatch)
for the full walkthrough and limitations.

For troubleshooting and the Vector CLI, see [docs/INSTALL.md](docs/INSTALL.md).

## Usage and settings

Open **RecklessHook** from the launcher. The settings are stored in the module's preferences (`reckless_config`) and read by the hooks through the framework.

| Key | Default | Allowed range | Description |
| --- | --- | --- | --- |
| `engine_enabled` | `true` | on/off | Master switch for the engine and overlay |
| `move_time_ms` | `1000` | 100–10000 ms | Time budget for each search |
| `depth` | `0` | 0–40 | `0` means time-only search; a positive value caps the search depth |
| `multi_pv` | `2` | 1–3 | Number of principal variations shown |
| `threads` | `1` | 1–2 | Engine search threads |
| `show_arrow` | `true` | on/off | Draw the best-move arrow |
| `show_eval` | `true` | on/off | Show the evaluation badge |
| `show_eval_bar` | `true` | on/off | Show the vertical eval bar |
| `show_detail` | `true` | on/off | Show the depth/score/PV detail badge |

The **Run engine test bench** action in the module app starts the bundled binary, performs the UCI handshake, and reports the result. Use it first if the overlay does not appear.

## How it works

1. LSPosed/Vector loads the module into the target process and runs the YukiHookAPI entry in `HookEntry`.
2. `ChessHook` (Chess.com) and `CheckmateHook` (Checkmate) intercept the board's position updates and convert them to a canonical FEN.
3. `EngineCoordinator` debounces positions, caches results per FEN, and submits the newest position to the engine.
4. `UciEngine` runs the bundled `libreckless.so` as a child process over UCI, enforces time limits, and streams `info` lines back.
5. `overlay/*` converts the analysis into board coordinates and draws the arrow, eval bar, and badges on top of the board view.

For the full hook targets, geometry, and engine lifecycle, see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

### PairIP and Checkmate

The Play-signed Checkmate build is protected by Google's PairIP anti-tamper runtime, which blocks hooking. PairIP handling is **not** part of this module. It lives in the separate companion module `repairipfix`, which is distributed from its own repository and should be scoped to `com.splendapps.checkmate` alongside RecklessHook.

Checkmate builds that were already patched by RePairip are also supported directly: `CheckmateHook` installs a small compatibility stub that answers the `VMRunner` calls RePairip leaves unresolved. The stub is a no-op when the class is absent, so it is harmless on other builds.

## Building from source

Requirements: JDK 17, Android SDK with platform `android-37.0` and build-tools `36.0.0`.

```sh
git clone https://github.com/ArchLinuxAddict/recklesshook.git
cd recklesshook
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleRelease
```

The output is `app/build/outputs/apk/release/app-release.apk`.

**Signing.** Without a signing configuration the release APK is signed with the debug key, so public clones build without any secrets. To sign with your own key, copy `keystore.properties.example` to `keystore.properties` and fill it in, or set the `RECKLESS_KEYSTORE_FILE`, `RECKLESS_KEYSTORE_PASSWORD`, `RECKLESS_KEY_ALIAS`, and `RECKLESS_KEY_PASSWORD` environment variables. Keystores and passwords are git-ignored and must never be committed.

**Prebuilt engine.** `app/src/main/jniLibs/arm64-v8a/libreckless.so` is a prebuilt aarch64 Reckless binary (about 65 MB, version `0.10.0-dev-8d7d1dd8`). It is committed so the module builds without a Rust toolchain. To rebuild it yourself, cross-compile Reckless for `aarch64-linux-android` from the [upstream repository](https://github.com/codedeliveryservice/Reckless), then replace the file and rebuild.

## Project structure

```
app/src/main/java/com/reckless/chessmodule/
├── App.kt                  Application class
├── Config.kt               Settings keys, defaults, validation, and preference access
├── MainActivity.kt         Module settings UI and engine test bench
├── engine/
│   ├── EngineCoordinator.kt  Debounce, caching, settings snapshot, and engine lifecycle
│   └── UciEngine.kt          UCI process driver, parser, and watchdog
├── hook/
│   ├── HookEntry.kt          YukiHook entry point and scope
│   ├── ChessHook.kt          Chess.com legacy and v2 board hooks
│   └── CheckmateHook.kt      Checkmate board hooks and RePairip compatibility stub
└── overlay/
    ├── BoardGeometry.kt      Square and arrow geometry
    ├── BoardCanvasRenderer.kt  Canvas drawing for arrows, badges, and eval bar
    ├── BoardOverlayView.kt   Overlay view
    └── ScoreFormat.kt        Score and mate formatting
```

Other documentation: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/INSTALL.md](docs/INSTALL.md), [docs/TESTING.md](docs/TESTING.md).

## Verification

See [docs/TESTING.md](docs/TESTING.md) for the manual test plan, the on-device checks, and the release verification steps.

## Contributing

Read [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) first. Report security issues privately as described in [SECURITY.md](SECURITY.md).

## Credits

- **[Reckless](https://github.com/codedeliveryservice/Reckless)** chess engine by Arseniy Surkov, Shahin M. Shahin, and Styx.
- **[YukiHookAPI](https://github.com/HighCapable/YukiHookAPI)** by HighCapable, used for hook registration.
- **[libxposed](https://github.com/libxposed/api)** API, and the **[LSPosed](https://github.com/LSPosed/LSPosed)** and **[Vector](https://github.com/JingMatrix/Vector)** frameworks.

## Disclaimer

RecklessHook is an independent project. It is not affiliated with, endorsed by, or sponsored by Chess.com, Checkmate (SplendApps), or the authors of Reckless.

Using an engine in live or rated games violates the fair-play rules of Chess.com and most other chess platforms and can result in account bans. The intended uses are analysis, bot or practice games, and research. You are responsible for how you use this software and for complying with the terms of the apps involved.

The software is provided "as is", without warranty of any kind. See the license for details.

## License

This project is licensed under the **GNU Affero General Public License v3.0**, see [LICENSE](LICENSE). The AGPL applies because the bundled Reckless engine is AGPL-3.0. Third-party components and their licenses are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
