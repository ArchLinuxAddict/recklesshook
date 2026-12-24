# Changelog

All notable changes to this project are documented in this file. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses [Semantic Versioning](https://semver.org/).

## [1.0.0] - 2026-12-24

First public release.

### Added

- Best-move arrow, optional secondary MultiPV arrows, evaluation badge, detail badge, and vertical eval bar drawn over the board.
- Hooks for Chess.com (`com.chess`) on the legacy `ChessBoardView` and the `v2` board, and for Checkmate (`com.splendapps.checkmate`).
- Engine coordinator with per-FEN result caching, debounced submission, and a settings snapshot with a short TTL.
- UCI driver for the bundled Reckless engine (`libreckless.so`, arm64-v8a) with handshake timeout, search watchdog, and bounded output parsing.
- Module settings UI with an engine test bench and settings synced through framework preferences.
- RePairip compatibility stub in the Checkmate hook for RePairip-patched builds.
- Release builds fall back to the debug key when no release keystore is configured.

### Notes

- PairIP handling for the Play-signed Checkmate build is provided by the separate `repairipfix` companion module, not by this repository.
- Targets were verified against Chess.com 4.10.40 and Checkmate 3.0.22.
