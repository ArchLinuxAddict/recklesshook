# Installation and troubleshooting

This guide expands on the install steps in the [README](../README.md).

## Prerequisites

- An arm64-v8a Android device running Android 8.0 or newer.
- For the standard route: root and LSPosed or Vector (libxposed API 101 or 102).
- Chess.com (`com.chess`) and/or Checkmate (`com.splendapps.checkmate`) installed.
- For Play-signed Checkmate: the companion `repairipfix` module, from its own repository, scoped to `com.splendapps.checkmate`.

## Install with adb or pm

Install the APK over an existing version without losing settings:

```sh
adb install -r recklesshook-v1.0.0.apk
```

On the device, with a file manager or a root shell:

```sh
pm install -r /data/local/tmp/recklesshook-v1.0.0.apk
```

Signature changes between builds prevent in-place upgrades. Use the same signing key for every release.

## Enable and scope

1. Open the LSPosed or Vector manager.
2. Enable **RecklessHook**.
3. Set the scope to:
   - `com.chess`
   - `com.splendapps.checkmate`
4. If you also use Play-signed Checkmate, enable the `repairipfix` module and scope it to `com.splendapps.checkmate`.

### Vector CLI (root)

On Vector the same steps can be done from a root shell. The `/0` suffix is the Android user id:

```sh
# Optional: install via pm first
su -c "pm install -r /data/local/tmp/recklesshook-v1.0.0.apk"

su -c "/data/adb/lspd/cli modules enable com.reckless.chessmodule"
su -c "/data/adb/lspd/cli scope set com.reckless.chessmodule com.chess/0 com.splendapps.checkmate/0"

# Companion PairIP bypass for the original Play-signed Checkmate (separate module):
su -c "/data/adb/lspd/cli modules enable com.repairipfix.lsposed"
su -c "/data/adb/lspd/cli scope add com.repairipfix.lsposed com.splendapps.checkmate/0"

# Verify and restart targets
su -c "/data/adb/lspd/cli modules ls"
su -c "/data/adb/lspd/cli scope ls com.reckless.chessmodule"
su -c "am force-stop com.chess; am force-stop com.splendapps.checkmate"
```

### Refresh the module path after reinstall

After every reinstall, update, or path change the framework may still reference the previous APK path. Symptoms are the module showing as enabled but no overlay, or a `module not loaded` message in the logs.

Fix it by:

1. Disabling the module in the framework manager, then re-enabling it (on Vector CLI: `/data/adb/lspd/cli modules enable com.reckless.chessmodule`).
2. Using the framework's refresh or reload action for the module, if present.
3. Force-stopping Chess.com and Checkmate, then reopening them.
4. Rebooting the device if the old path persists.

## Non-root installation (LSPatch)

RecklessHook runs without root when embedded into a patched copy of the target app with
[JingMatrix's LSPatch](https://github.com/JingMatrix/LSPatch). This was verified with LSPatch
v1.2 build 487 (libxposed API 102 support) on a non-root SM-A176B (Android 17) with Chess.com
4.10.40 (base + `split_config.arm64_v8a` + `split_config.xxhdpi`).

How it works under LSPatch:

- LSPatch embeds the module APK into the patched app and loads it in-process; no root or LSPosed
  daemon is involved.
- The embedded module is cached in the host app's data directory, so its own `lib/arm64/`
  directory is not available. `EngineCoordinator` falls back to
  `ActivityThread.currentApplication().applicationInfo.nativeLibraryDir/libreckless.so`, which
  resolves the `libreckless.so` bundled into the patched app's arm64 split.
- `libreckless.so` is added to the patched arm64 split as an uncompressed (STORED), 4096-aligned
  entry. The patched splits are re-signed with the same key as the LSPatch-patched base.

### Steps

1. Requirements: Java 21+ for `lspatch.jar`, Android build-tools (`apksigner`), `python3`,
   `adb`, a signing keystore, the app's split APKs, and the RecklessHook APK (`dist/` or release).
2. Download LSPatch CLI v1.2 build 487:
   `https://github.com/JingMatrix/LSPatch/releases/download/v1.2/lspatch-v1.2-487-release.jar`
3. Run the included helper script (does LSPatch patching, engine bundling, split re-signing):
   ```sh
   LSPATCH_KEYSTORE=release.jks LSPATCH_KEYSTORE_PASS=... \
   LSPATCH_KEY_ALIAS=release LSPATCH_KEY_PASS=... \
   scripts/lspatch_patch.sh lspatch-v1.2-487-release.jar \
     dist/recklesshook-v1.0.0.apk ./out \
     base.apk split_config.arm64_v8a.apk split_config.xxhdpi.apk
   ```
4. Install the patched split set (use `--user 0` on multi-user Samsung builds; uninstall an
   existing Play-signed copy first if the installer rejects the signature):
   ```sh
   adb install-multiple -r --user 0 out/*.apk
   ```
5. Open the patched app and check a board. Confirm in `logcat` (tag `RecklessChess`) that the
   binary resolves from the host's `lib/arm64/libreckless.so` and that the engine starts.

### LSPatch limitations

- Verified with Chess.com; Checkmate is not verified under LSPatch (its PairIP startup bypass is
  handled by the separate `repairipfix` module with root/LSPosed).
- LSPatch logs a warning about the missing original `AppComponentFactory`
  (`com.chess.ChessAppComponentFactory`); guest bot play works.
- The embedded module uses the default settings (engine on, 1000 ms time-only search, MultiPV 2,
  arrows/eval/eval bar on) unless framework preferences are bridged; the standalone settings app
  is not required.
- Patched copies do not receive Play Store updates. Re-patch after every target app update.

## Verifying the install

1. Open the module app from the launcher. The status should show the framework as connected.
2. Run **Run engine test bench**. It should report a successful UCI handshake and a bestmove.
3. Open a board in the target app. The best-move arrow and evaluation should appear within a few seconds.

## Troubleshooting

| Symptom | Likely cause | Fix |
| --- | --- | --- |
| Module not listed as active | Module not enabled in the framework | Enable it and set the scope |
| No overlay, module enabled | Stale module path after reinstall | Refresh the module path, then reboot if needed |
| Test bench fails | Engine binary missing or not executable | Reinstall the APK; check `RecklessChess` logs for `binary=` |
| Checkmate crashes or shows no hooks | PairIP protection on the Play build | Enable `repairipfix` for Checkmate |
| Overlay shows "engine off" | Engine disabled or binary failure | Check the master switch, then the test bench |
| Arrows are stale after a game change | Previous board state | Open a new game; a fresh position replaces the state |

Logs: filter `logcat` for the tag `RecklessChess`. Share the relevant lines when reporting an issue, with personal information removed.

## Uninstall

Disable the module in the framework and remove the scope, then uninstall the app:

```sh
adb uninstall com.reckless.chessmodule
```
