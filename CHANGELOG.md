# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [0.1.0] - 2026-12-20

### Added

- The Kotlin SDK at parity with sz-swift-sdk: `SzCoreEnvironment`, `SzEngine`,
  `SzConfigManager`, `SzConfig`, `SzDiagnostic`, `SzProduct` and `SzLogging`
  over the native engine, through a Rust JNI library (`native/`) that calls
  sz-rust-sdk.
- `SzCoreEnvironment(configId = ...)` / `Builder.configId(...)` start the engine
  and diagnostic with a registered configuration instead of the repository's
  default; `reinitialize` switches both.
- `SzFlags` and `SzFlagUsageGroup`, generated from `szflags.json`
  (`./gradlew :tools:generateFlags`).
- The `SzException` hierarchy of the C# SDK; native error codes are classified
  by a table the JNI library generates from `szerrors.json` with sz-rust-sdk-ffi.
- `SzAsyncEngine`: `suspend` functions on a fixed pool of worker threads;
  exports and the redo queue as `Flow`.
- `kotlinx.serialization` models and typed overloads of the common calls.
- Android: `./gradlew :sdk:cargoBuildAndroid` builds the arm64-v8a JNI library
  with cargo-ndk (Android 13, API 33).
- Real-engine tests, examples, Dokka API docs and CI.

### Changed

- **Logging is independent of the environment.** `SzLogging` is now a static
  `object` (its functions are `@JvmStatic` for Java callers) instead of an
  interface reached through `SzEnvironment.getLogging()`: logging is
  process-global native state with one implementation (libSzLogging), so there
  is no logging object to create, keep alive or destroy, and the environment
  uses whatever is configured. The Senzing 4.5.0 usage rule is unchanged: sink
  changes before the first initialization of any subsystem (engine, diagnostic,
  config manager or product) or after `destroy()`; the level at any time. Removed with no shim: `SzEnvironment.getLogging()`, the
  `SzLogging` interface and `SzCoreLogging` (folded into the `SzLogging`
  object, same function names). Migration:
  `environment.getLogging().setDefaultLogLevel(level)` and
  `SzCoreLogging.setDefaultLogLevel(level)` become
  `SzLogging.setDefaultLogLevel(level)`. The JNI crate calls sz-rust-sdk's
  `SzLogging` associated functions directly instead of reaching logging through
  a throwaway environment: sz-rust-sdk `12302cd` (brianmacy/sz-rust-sdk#67);
  sz-rust-sdk-ffi stays `f2f3671`, the rev that commit uses.

### Fixed

- **Logging use-after-free on Senzing 4.5.0**, inherited from sz-rust-sdk:
  unregistering freed the callback right after `SzLogging_unregisterCallback`,
  but 4.5.0 never waits for invocations running on other threads and ignores
  unregistering once process exit has begun, so native could call freed memory.
  Repinned to sz-rust-sdk `0ebbb25` (brianmacy/sz-rust-sdk#68): native holds a
  small shell that is never freed (intended), the callback (and its JNI global
  reference to the Kotlin sink) is released exactly once when idle, possibly on
  a native logging thread, and one process-wide lock serializes the SDK's
  sink-touching native calls. sz-rust-sdk-ffi stays `f2f3671`.
- `SzLogRegistration.unregister()` inside a callback now goes through
  sz-rust-sdk instead of leaking the registration: delivery stops at the shell
  (native no longer calls into the JVM for it) and the Kotlin callback is
  released once idle. An inactive native registration still stays for the
  process on 4.5.0 and keeps the effective level lowered.
- `setDefaultOutput(File)` checks the file in native's own mode (write, create,
  truncate) in sz-rust-sdk; the Kotlin pre-check opened it for appending, so an
  append-only file passed it. The Kotlin pre-check is removed.
- **Docs (4.5.0):** "first initialization" means any subsystem's (engine,
  diagnostic, config manager or product); breaking the usage rule is undefined
  behavior inside native; the level calls are safe while logging threads run;
  do not call `SzLogging` while holding a lock your callback takes; a default
  callback with several logging threads should use `BARE`, `LEGACY` or `JSONL`,
  not `DEFAULT` (native v5 fixes that race).
- `native/Cargo.lock`: serde_json 1.0.154 -> 1.0.157 (RUSTSEC-2026-0649,
  -0650, -0659) and serde 1.0.229 (yanked) -> 1.0.230.

[Unreleased]: https://github.com/brianmacy/sz-kotlin-sdk/compare/0.1.0...HEAD
[0.1.0]: https://github.com/brianmacy/sz-kotlin-sdk/releases/tag/0.1.0
