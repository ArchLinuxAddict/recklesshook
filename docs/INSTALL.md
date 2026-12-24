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
adb install -r reckless-lsposed-v1.0.0.apk
```

On the device, with a file manager or a root shell:

```sh
pm install -r /data/local/tmp/reckless-lsposed-v1.0.0.apk
```

Signature changes between builds prevent in-place upgrades. Use the same signing key for every release.

## Enable and scope

1. Open the LSPosed or Vector manager.
2. Enable **Reckless LSPosed**.
3. Set the scope to:
   - `com.chess`
   - `com.splendapps.checkmate`
4. If you also use Play-signed Checkmate, enable the `repairipfix` module and scope it to `com.splendapps.checkmate`.

### Vector CLI (root)

On Vector the same steps can be done from a root shell. The `/0` suffix is the Android user id:

```sh
# Optional: install via pm first
su -c "pm install -r /data/local/tmp/reckless-lsposed-v1.0.0.apk"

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

## Non-root installation with LSPatch

LSPatch embeds the module into a patched copy of the target app, so no root or framework is required on the device.

1. Install LSPatch on the device.
2. Select the target app (Chess.com or Checkmate) and the Reckless LSPosed APK as the module.
3. Patch the app and install the resulting APK, which runs alongside the original.
4. Open the patched app and check that the overlay appears on a board.

Under LSPatch the engine binary is taken from the host app's `nativeLibraryDir`, because the module is extracted into the host's cache. If the overlay does not appear, the patched app may be missing `libreckless.so`. Check the logs for `cannot resolve engine binary`.

Patched copies do not receive updates from the Play Store. Repatch after every target app update.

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
