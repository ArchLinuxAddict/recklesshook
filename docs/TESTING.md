# Testing and verification

This document describes how to verify a build of Reckless LSPosed. The repository does not currently include an automated JVM unit test suite. Verification consists of build checks, APK inspection, and manual device tests.

## Build checks

```sh
./gradlew :app:assembleRelease
```

This is the same command the CI workflow runs. Compiler warnings about deprecated YukiHook and Android APIs are expected in this version.

### APK inspection

After the build, confirm the APK contains what the framework needs:

```sh
APK=app/build/outputs/apk/release/app-release.apk
unzip -l "$APK" | grep -E 'lib/arm64-v8a/libreckless.so|META-INF/xposed/'
unzip -p "$APK" META-INF/xposed/java_init.list   # expect only HookEntry_YukiHookXposedInit
unzip -p "$APK" META-INF/xposed/scope.list       # expect com.chess and com.splendapps.checkmate
```

Also confirm the signing certificate with `apksigner verify --print-certs`. Public builds are signed with the debug key unless you configure your own release key.

## Manual device test plan

Run these on a device with the module enabled and the target app scoped.

### Module app

| # | Step | Expected |
| --- | --- | --- |
| 1 | Launch the module app | Settings load with defaults on first run |
| 2 | Change move time to 500 ms, save, reopen | Value persists |
| 3 | Set MultiPV to 3, then 1 | Secondary arrows appear for 3, not for 1 |
| 4 | Run engine test bench | UCI handshake succeeds, bestmove is printed |

### Chess.com

| # | Step | Expected |
| --- | --- | --- |
| 1 | Open a game or analysis board | Best-move arrow and eval badge appear |
| 2 | Make a move | Overlay updates to the new position |
| 3 | Flip the board | Arrow and eval bar follow the flipped orientation |
| 4 | Turn off the engine switch in the module app | Overlay disappears after the next settings refresh |
| 5 | Turn on the eval bar | Bar appears on the board edge |

### Checkmate

| # | Step | Expected |
| --- | --- | --- |
| 1 | Open a board with a position | Overlay appears |
| 2 | Open the demo board | Overlay is not drawn on the demo board |
| 3 | Flip the board | Overlay follows the flip |

Checkmate Play builds need the `repairipfix` module. Without it, the hook installation fails and the log shows `failed to load`

## Log checks

Filter `logcat` for `RecklessChess`. Expected lines on a healthy start:

- `HookEntry: com.chess loaded` and `HookEntry: com.splendapps.checkmate loaded`
- `CheckmateHook: hooked setFen(String)` and the other Checkmate hook lines
- `EngineCoordinator: binary=... exists=true canExecute=true`
- `CheckmateHook: first FEN seen: ...` after the first position

Errors that need attention: `cannot resolve engine binary`, `handshake timeout`, or repeated `failed to hook`.

## Release verification checklist

- [ ] `./gradlew :app:assembleRelease` succeeds on a clean checkout
- [ ] APK contains `lib/arm64-v8a/libreckless.so` and the three `META-INF/xposed` files
- [ ] `java_init.list` lists only `HookEntry_YukiHookXposedInit`
- [ ] Module installs with `adb install -r` and enables in the framework
- [ ] Manual test plan passes on Chess.com and Checkmate
- [ ] `SHA-256` of the published APK is recorded in the release notes
- [ ] No keystore, password, or local path is included in the repository
