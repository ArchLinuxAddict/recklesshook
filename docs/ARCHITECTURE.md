# Architecture

This document describes how Reckless LSPosed is organized, from hook registration to overlay drawing. Source paths are relative to `app/src/main/java/com/reckless/chessmodule/`.

## Overview

```
 target app process (com.chess / com.splendapps.checkmate)
 ┌────────────────────────────────────────────────────────────┐
 │ board view ──(hooked)──► ChessHook / CheckmateHook         │
 │                               │ canonical FEN              │
 │                               ▼                            │
 │                        EngineCoordinator                   │
 │                          │ debounce, cache, settings TTL   │
 │                          ▼                                 │
 │                        UciEngine ──stdin/stdout──► libreckless.so
 │                               │ EngineUpdate              │
 │                               ▼                            │
 │                        overlay/* renderer ──► canvas over board
 └────────────────────────────────────────────────────────────┘
          ▲ settings via framework remote preferences (reckless_config)
          │
 module app (MainActivity) ──► Config.write()
```

## Module entry point

`hook/HookEntry.kt` is a YukiHook `YukiHookXposedModule` annotated with `@YukiHookLibXposedEntry(targetApiVersion = 102, minApiVersion = 101, scope = ["com.chess", "com.splendapps.checkmate"])`. The annotation generates `META-INF/xposed/{java_init.list, module.prop, scope.list}`. `java_init.list` contains only `HookEntry_YukiHookXposedInit`, and `scope.list` contains the two target packages.

`onInit` configures logging with the tag `RecklessChess` at INFO level, disables debug and the data channel. `onHook` calls `loadApp` for each target package and attaches the matching hooker:

| Package | Hooker |
| --- | --- |
| `com.chess` | `ChessHook` |
| `com.splendapps.checkmate` | `CheckmateHook` |

## Hook targets

### Chess.com (`ChessHook`)

Chess.com ships two board implementations. Both are hooked.

| Board | Class | Method | Purpose |
| --- | --- | --- | --- |
| Legacy | `com.chess.chessboard.view.ChessBoardView` | `setPosition` (arg type `com.chess.chessboard.vm.movesinput.y`) | Read position, then compute FEN |
| Legacy | same | `onLayout` | Recompute overlay geometry |
| Legacy | same | `setFlipBoard(boolean)` | Track board orientation |
| v2 | `com.chess.chessboard.v2.ChessBoardView` | `setPosition` (arg type `com.chess.chessboard.variants.e`) | Read position from the variant object |
| v2 | same | `onLayout(boolean, int, int, int, int)` | Recompute overlay geometry |
| v2 | same | `setBoardFlipped(boolean)` | Track board orientation |

Hooks are "after" hooks. Position updates are marshalled to the main thread through `runOnMain`. Method lookup walks the class hierarchy, and every install is wrapped so a missing method logs a warning and leaves the other hooks in place.

The position object is read by reflection. The legacy path reads a legacy position field, and the v2 path reads a FEN from the variant object. Both produce a FEN string that is handed to `handlePosition`.

### Checkmate (`CheckmateHook`)

Target class: `com.splendapps.checkmate.widget.chessboard.ChessBoardView`.

| Method | Behavior |
| --- | --- |
| `setFen(String)` | Canonicalize the FEN, reset state if the board is in demo mode, submit to the engine |
| `setWhiteTurn(boolean)` | Rebuild the FEN with the correct side to move when the FEN omitted it |
| `setUserType(...)` | Invalidate the view so the overlay refreshes |
| `setDemoMode(boolean)` | Clear overlay state while the demo board is shown |
| `setDemoFlip(boolean)` | Invalidate the view |
| `dispatchDraw(Canvas)` | Draw the overlay after the board's own drawing |

The board's `getFlip()` and `getDemoMode()` are read by reflection when present. Missing accessors are treated as "not flipped" and "not demo".

**RePairip compatibility stub.** `installRepairipStubHook` hooks `com.aantik.vmrunnerlogger.Object.invoke(String, Object[])` when that class exists. It returns neutral values for four obfuscated keys that RePairip leaves as stubs. If the class is absent, the method returns without doing anything.

**PairIP.** The Play-signed Checkmate build uses Google's PairIP runtime, which prevents hooks from loading. That bootstrap is not part of this module. It is provided by the companion `repairipfix` module in its own repository and must be enabled for `com.splendapps.checkmate` alongside this module.

## FEN pipeline

Both hookers normalize the board state to a canonical FEN before it reaches the engine.

1. Placement, side to move, castling, en passant, halfmove clock, and fullmove number are extracted. Missing or malformed fields are replaced with defaults (`-`, `0`, `1`).
2. `EngineCoordinator.normalizeFenInput` validates the board field, castling pattern (`^(-|[A-Ha-hKQkq]{1,4})$`), and en passant pattern (`^(-|[a-h][36])$`).
3. Checkmate uses `setWhiteTurn` to supply the side to move when the `setFen` string omits it. The FEN is rebuilt and resubmitted only if it changed.
4. A small cache (`MAX_CACHED_FENS = 16`) keeps the most recent final results keyed by FEN. Revisiting a position shows the cached result immediately.

Invalid FENs are logged once (`invalid-fen`) and ignored.

## Engine lifecycle (`engine/`)

### EngineCoordinator

- Owns a single-thread scheduled executor and one `UciEngine` instance.
- **Debounce** `DEBOUNCE_MS = 65`: rapid position changes collapse into one search.
- **Throttle** `THROTTLE_MS = 80`: intermediate updates are delivered at most every 80 ms to the overlay. The final update is always delivered.
- **Settings snapshot** with `SETTINGS_TTL_MS = 2000`: preferences are re-read at most every two seconds.
- **Generations** (`searchGeneration`, `workEpoch`): results from a superseded position are discarded.
- **Binary resolution**: the coordinator looks for `libreckless.so` in the module's `lib/<abi>/`, in the module's native directory, and, under LSPatch, in the host app's `nativeLibraryDir`. It marks the file executable if needed.
- **Failure logging** is rate-limited to one message every 30 seconds (`FAILURE_LOG_INTERVAL_NANOS`).

Search requests send `movetime` from `move_time_ms`, and `depth` when `depth > 0`. Reckless honors `depth` when both are set, so the depth acts as a cap, and the watchdog still enforces the time budget.

### UciEngine

- Starts the binary as a child process and performs the UCI handshake (`uci`, `isready`) with a `HANDSHAKE_TIMEOUT_MS = 10000` limit.
- Uses a bounded command queue (`COMMAND_QUEUE_CAPACITY = 64`) and drops lines longer than `MAX_LINE_BYTES = 65536`.
- Sets options through `setoption`. The MultiPV value is clamped to `MAX_MULTIPV = 3`.
- Watchdog: `scheduleWatchdog` sends `stop` after the time budget plus `WATCHDOG_GRACE_MS = 250`, so a stuck search cannot run indefinitely.
- Shutdown sends `quit` with a `QUIT_GRACE_MS = 500` grace period, then destroys the process. `stopAndWait` waits up to `STOP_TIMEOUT_MS = 3000`.
- Parses `info` lines into `PvLine` objects (depth, multipv, score in centipawns or mate, nodes, nps, and PV). Scores are normalized to White's perspective with `scoreWhite(fen)`.

### Settings transport

The module app writes settings with `Config.write`, which stores them in the module's preferences (`reckless_config`). The hooks read them through YukiHook `preferences(Config.PREFS_NAME)`, which uses the framework's remote preferences. Values are sanitized to the ranges listed in the README before use.

| Key | Type | Default | Range |
| --- | --- | --- | --- |
| `engine_enabled` | Boolean | `true` | |
| `move_time_ms` | Int | `1000` | 100–10000 |
| `depth` | Int | `0` | 0–40 |
| `multi_pv` | Int | `2` | 1–3 |
| `threads` | Int | `1` | 1–2 |
| `show_arrow` | Boolean | `true` | |
| `show_eval` | Boolean | `true` | |
| `show_detail` | Boolean | `true` | |
| `show_eval_bar` | Boolean | `true` | |

## Overlay (`overlay/`)

### Geometry

`BoardGeometry` maps squares to board coordinates. Square index is `rank * 8 + file`. `squareCenter` takes a `BoardRect` and a `flipped` flag, so the same code works for both orientations. `parseUci` converts `e2e4`-style moves to square pairs, and `arrowEndpoints` shortens the arrow so it stops at the square edges. `ArrowStyle` holds the constants for arrow length and head size.

### Renderer

`BoardCanvasRenderer` is created per board view and draws in this order:

1. Best-move arrow (primary), then secondary arrows for MultiPV lines when `multi_pv > 1`.
2. Evaluation badge with `ScoreFormat` output (`+1.23`, `M5`, and so on) when `show_eval` is enabled.
3. Detail badge (depth, score, PV) when `show_detail` is enabled.
4. Vertical eval bar along the board edge when `show_eval_bar` is enabled. It has a background, a border, white and black fills, tick marks, and a marker. The bar's clip path is cached and recomputed only when the board rect changes.

Sizes are derived from `density` and `scaledDensity` from the board view's display metrics. Drawing is skipped when the board has no size or when the view is in demo mode.

### Lifecycle

- `layoutOverlay` runs after `onLayout`, so the overlay rect follows the board's position on screen.
- Updates call `postInvalidate()` on the board view, so drawing happens on the next frame.
- Each new position replaces the board's state, so arrows from the previous position are not reused.

## Module app (`MainActivity`, `Config`)

The settings UI binds to `Config.read(context)`, writes through `Config.write`, and reports the framework state. The engine test bench starts `UciEngine` against the bundled binary, runs a short search from the start position, and shows the handshake result and the bestmove. It uses the same binary resolution as the hooks, so a failing test bench usually means the binary is missing or not executable on the device.

## Build layout

| File | Role |
| --- | --- |
| `build.gradle.kts` (root) | Plugin versions: AGP 9.5.3, Kotlin 2.5.0, KSP 2.3.12 |
| `app/build.gradle.kts` | Application module: SDK levels, signing, dependencies |
| `settings.gradle.kts` | Root project name and repositories |

Dependencies: `libxposed:api:102.0.0` (compile-only), and YukiHookAPI 1.5.2 (`core`, `runtime-libxposed`, `extension-kavaref`, and the KSP `compiler`). `jniLibs` uses legacy packaging, which extracts `libreckless.so` to disk where the process can execute it. `extractNativeLibs=true` is set in the manifest for the same reason.

## Separation from the PairIP companion

This repository contains no PairIP code. The `EarlyEntry` and embedded-DEX bootstrap were moved to the `repairipfix` companion module. This keeps the main module a plain YukiHook build, so it can be built and reviewed without the anti-tamper workarounds.
