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
- Error classes come from libSz at run time: a native code takes the exception
  class named by its error category (`SzError_getCategory`), and a category the
  SDK has no class for takes its nearest ancestor's (`SzError_getCategories`).
  The generated code table, `native/szerrors.json`, the sz-rust-sdk-ffi
  `codegen` build dependency and CI's `szerrors.json` comparison are gone.
  `SzException.classNameForErrorCode` returns the category name;
  `SzException.categoryParents` lists the runtime's categories.
- New session exceptions: `SzSessionClosedException` (9818),
  `SzSessionCapReachedException` (9819, retryable), `SzCloseInCallException`
  (9820), `SzSessionFaultedException` (9824, unrecoverable),
  `SzDestroyIncompleteException` (9832, retryable) and
  `SzCloseTimedOutException` (9833, retryable).
- sz-rust-sdk `df9a1ce` and sz-rust-sdk-ffi `e4ae6a2`: the plain v5 C API names
  (the 4.x C API is gone from libSz).
- sz-rust-sdk `e7fb194` (`SzSession::close()` returns `SzSessionCloseError`;
  the bridge only destroys the environment, so it is unchanged).
- sz-rust-sdk `98c094a` (`SzSessionCache`, sessions track calls in flight and
  faults, no cross-repository checks (SENZ9826 removed)); sz-rust-sdk-ffi stays
  `e4ae6a2`, the rev that commit uses.
- sz-rust-sdk `66456a6` / sz-rust-sdk-ffi `40757fa`: `SzEnvironment_init` takes
  no verbose argument (G2 GDEV-5157), matching the v5 C header. The old pin
  declared three arguments, so the call linked but verbose was ignored.
  `SzCoreEnvironment` drops `verboseLogging` (constructor, property and
  builder); register a logging callback or call `setDefaultLogLevel` before
  creating the environment to see engine trace output.
- Logging runs on the v5 `libSzLogging` API. Every logging call is now allowed
  from inside a callback, as in sz-rust-sdk v5: registering, setting the
  default callback, output or format no longer throw `SzConfigurationException`
  there, and `unregister()` inside a callback unregisters natively (native
  releases the callback when its last in-flight invocation returns) instead of
  leaving the native registration for the process. Outside a callback
  `unregister()` waits for in-flight invocations, and the callback is
  collectable when it returns; the registration object no longer references
  it.
- `SzLogOutputType` adds `CALLBACK` and `FILE_APPEND`; `SzLogOutput.File` takes
  `append` (default `false`).
- `NativeLogSink.deliver` carries the record's timestamp, thread id and
  session; `Native.logRegister` takes the scope.
- `native/Cargo.lock`: serde_json 1.0.157 and serde 1.0.230 (RUSTSEC-2026-0649,
  RUSTSEC-2026-0650, RUSTSEC-2026-0659; serde 1.0.229 was yanked).
- **Logging is independent of the environment.** `SzLogging` is now a static
  `object` (its functions are `@JvmStatic` for Java callers) instead of an
  interface reached through `SzEnvironment.getLogging()`: logging is
  process-global native state with one implementation (libSzLogging), so there
  is no logging object to create, keep alive or destroy, and no lifetime or
  ordering requirement between logging, registrations and the environment. The
  environment uses whatever logging is configured. Removed with no shim:
  `SzEnvironment.getLogging()`, the `SzLogging` interface and `SzCoreLogging`
  (folded into the `SzLogging` object, same function names). Migration:
  `environment.getLogging().setDefaultLogLevel(level)` and
  `SzCoreLogging.setDefaultLogLevel(level)` become
  `SzLogging.setDefaultLogLevel(level)`. The JNI crate calls sz-rust-sdk's
  `SzLogging` associated functions directly instead of reaching logging through
  a throwaway environment: sz-rust-sdk `e5fe239` (brianmacy/sz-rust-sdk#66);
  sz-rust-sdk-ffi stays `40757fa`, the rev that commit uses.
- Tests: the native log messages they use are the v5 ones (the
  `SzLogging_setDefaultOutput` failure, the session-open database failure, the
  verbose `SzEnvironment_init` trace, configuration loading on the first engine
  call).

### Added

- The rest of the v5 logging surface of sz-rust-sdk v5 (`e5fe239`):
  `SzLogging.registerThreadLocalCallback`, `captureThreadLogs` (`SzLogCapture`),
  `getDefaultOutput` / `getDefaultFormat` / `getDefaultLogLevel`,
  `SzLogOutput.appendFile(path)` and `SzLogOutput.Callback` (get-only),
  `SzLogRegistration.setLevel` / `getLevel`, and `SzLogRecord.timestamp`,
  `timestampNs`, `threadId` and `session`.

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
  by the error category libSz names for them.
- `SzAsyncEngine`: `suspend` functions on a fixed pool of worker threads;
  exports and the redo queue as `Flow`.
- `kotlinx.serialization` models and typed overloads of the common calls.
- Android: `./gradlew :sdk:cargoBuildAndroid` builds the arm64-v8a JNI library
  with cargo-ndk (Android 13, API 33).
- Real-engine tests, examples, Dokka API docs and CI.
