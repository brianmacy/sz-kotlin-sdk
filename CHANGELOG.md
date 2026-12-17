# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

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
  changes before the first engine initialization or after `destroy()`; the
  level at any time. Removed with no shim: `SzEnvironment.getLogging()`, the
  `SzLogging` interface and `SzCoreLogging` (folded into the `SzLogging`
  object, same function names). Migration:
  `environment.getLogging().setDefaultLogLevel(level)` and
  `SzCoreLogging.setDefaultLogLevel(level)` become
  `SzLogging.setDefaultLogLevel(level)`. The JNI crate calls sz-rust-sdk's
  `SzLogging` associated functions directly instead of reaching logging through
  a throwaway environment: sz-rust-sdk `12302cd` (brianmacy/sz-rust-sdk#67);
  sz-rust-sdk-ffi stays `f2f3671`, the rev that commit uses.
