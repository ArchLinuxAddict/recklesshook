# Third-party notices

Reckless LSPosed bundles or depends on the following third-party components.

## Reckless chess engine

- **Component:** Reckless UCI chess engine, bundled as `app/src/main/jniLibs/arm64-v8a/libreckless.so`
- **Version:** `0.10.0-dev-8d7d1dd8`
- **Upstream:** https://github.com/codedeliveryservice/Reckless
- **Authors:** Arseniy Surkov, Shahin M. Shahin, Styx
- **License:** GNU Affero General Public License v3.0 (AGPL-3.0)
- **Note:** The engine's NNUE network (`v60-7f587dfb.nnue`) is embedded in the binary.
- **Note:** Because the engine is AGPL-3.0, this project is distributed under the AGPL-3.0. The full license text is in [LICENSE](LICENSE).

## YukiHookAPI / YukiHook

- **Version:** 1.5.2 (`yukihook-core`, `yukihook-runtime-libxposed`, `yukihook-extension-kavaref`, `yukihook-compiler`, `yukihook-bom`)
- **Upstream:** https://github.com/HighCapable/YukiHookAPI
- **License:** Apache License 2.0

## libxposed API

- **Version:** 102.0.0 (`io.github.libxposed:api`, compile-only)
- **Upstream:** https://github.com/libxposed/api
- **License:** Apache License 2.0

## Build tooling

The Kotlin compiler and standard library, KSP, and the Android Gradle Plugin are used at build time under the Apache License 2.0, as resolved from Google Maven and Maven Central.
