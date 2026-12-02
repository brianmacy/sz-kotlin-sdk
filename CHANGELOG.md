# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Changed (breaking: Senzing v5 sessions)

- The SDK runs on the Senzing v5 session API through sz-rust-sdk
  `bem_v5_sessions` (brianmacy/sz-rust-sdk#64) and its sz-rust-sdk-ffi rev; a
  4.x runtime is no longer supported (`senzing-runtime.yaml` now recognizes a
  runtime by `sdk/c/libSzSession.h`).
- `SzCoreEnvironment` is one session: creating it starts the runtime with the
  settings' runtime groups (`PIPELINE`, `LOGGING`, ...) and opens one session,
  named by `instanceName`, on the repository in the settings' repository groups
  (`SQL`, `HYBRID`, `DATA_ENCRYPTION`, `ER`, `LDR`, `STORE`). The settings stay
  one JSON document; the SDK splits it. The engine, configuration manager,
  diagnostic, `getActiveConfigId` and `reinitialize` run on the session.
- Creation fails at once (and leaves nothing active) when the runtime does not
  start or the session does not open: an unregistered `configId` or an
  unopenable repository is reported by the constructor, not by the first
  `getEngine()` / `getDiagnostic()`. Settings that are not a JSON object throw
  `SzBadInputException`.
- The runtime settings are fixed for the life of the process: a later
  environment with other runtime groups fails with SENZ9814
  (`SzConfigurationException`). Changing only the repository groups is allowed.
- `SzDiagnostic.purgeRepository(expectedRepositoryId)`: pass the `repositoryId`
  from `getRepositoryInfo()`; another ID is refused (SENZ9825).
- Session errors (SENZ9818 session closed, 9819 session cap, 9820 close in call,
  9824/9833 session faulted, 9832 destroy incomplete) are classified by the v5
  `szerrors.json`, now bundled in `native/`.
- Logging runs on the v5 `libSzLogging` API; the SDK keeps its own refusal of
  sink changes inside a callback.
- Tests: the native log messages they use are the v5 ones (the
  `SzLogging_setDefaultOutput` failure, the session-open database failure, the
  verbose `SzEnvironment_init` trace, configuration loading on the first engine
  call).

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
