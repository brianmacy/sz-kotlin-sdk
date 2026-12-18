# CLAUDE.md

Guidance for Claude Code when working in this repository.

## What this is

`sz-kotlin-sdk` is an unofficial Kotlin SDK for Senzing v5 (the session API), for the JVM and
Android. It follows the C# SDK's object model with Kotlin naming, and its shape
matches sz-swift-sdk. [docs/api-mapping.md](docs/api-mapping.md) is the C# to
Kotlin contract. The repository is public: no internal details, unreleased
Senzing features, or private build information.

## Architecture

Kotlin (`sdk/`) → Rust JNI crate (`native/`, the `jni` crate) →
[sz-rust-sdk](https://github.com/brianmacy/sz-rust-sdk) → libSz's public C API.
The SDK binds only public surfaces: never libSz's `Java_com_senzing_sdk_*`
entry points (the Java SDK's internal contract).

## Layout

| Path | Contents |
|---|---|
| `sdk/src/main/kotlin/io/github/brianmacy/sz/*.kt` | Public interfaces, `SzException`, `SzFlags` (generated), logging types, `SzAsyncEngine`, typed overloads (`SzTyped.kt`). |
| `sdk/.../sz/core` | `SzCore*` classes. |
| `sdk/.../sz/internal` | `Native` (the JNI methods), `EnvironmentState` (lifecycle lock), `EngineWorkerPool`, `SzJson`, `ConfigComment`. |
| `sdk/.../sz/models` | `@Serializable` response models. |
| `native/` | The JNI crate; error categories come from libSz at run time (`SzError_getCategory`, through sz-rust-sdk-ffi). |
| `test-support/` | Repository provisioning, truth set (shared by tests and examples). |
| `examples/` | Example programs (`./gradlew :examples:run<Name>`). |
| `tools/` | `GenerateFlags.kt`: `SzFlags.kt` from `szflags.json`. |
| `senzing-runtime.yaml`, `android-build.yaml` | Where the build finds the runtime; Android ABI and API level. |

## Commands

```bash
export SENZING_DIR=<runtime er directory>          # else senzing-runtime.yaml candidates
./gradlew :sdk:test                                # real engine; needs sqlite3
./gradlew :sdk:test :sdk:koverVerify               # 100% line coverage gate
./gradlew ktlintCheck                              # ktlintFormat to fix
./gradlew :tools:generateFlags                     # regenerate SzFlags.kt
./gradlew :sdk:cargoBuildAndroid                   # ANDROID_NDK_HOME; SENZING_ANDROID_DIR optional
./gradlew :sdk:dokkaGeneratePublicationHtml
(cd native && cargo fmt --check && cargo clippy --all-targets --all-features -- -D warnings && cargo test)
```

Use rustup's cargo (`/opt/homebrew/opt/rustup/bin` on this Mac), not
Homebrew's: mixing them in one target directory fails. The Gradle cargo tasks
take `$CARGO`, else the first `cargo` on the build's PATH.

## Rules

- **Every native call runs inside `EnvironmentState.execute`** (shared lock);
  `destroy()` takes it exclusively. A call from inside an SDK call (a log
  callback) throws instead of deadlocking; `destroy()` from there is deferred.
- **One environment per process**: `SzCoreEnvironment` enforces it, and the JNI
  crate keeps the one `SzEnvironmentCore` and the one session it opened.
  Kotlin splits the settings into runtime and session groups (`SettingsTiers`).
  v5 fixes the runtime settings for the life of the process (SENZ9814), so every
  test in a JVM uses the same runtime groups.
- **The JNI crate holds no SDK policy**: lifecycle, defaults, null-for-none and
  result shaping live in Kotlin. Errors cross as the libSz error category name,
  code and message (`Native.raise`); `SzException.create` maps the name to its
  class, walking the libSz category parents for an unknown one. Never copy
  `szerrors.json` or a code table into this repo: a new libSz category needs
  only its exception class (the categories test fails until it has one).
- **`SzAsyncEngine` runs calls on its own worker threads**, never a coroutine
  dispatcher's shared pool: the engine keeps working state per OS thread.
  Every `SzEngine` method needs a `suspend` counterpart (a test checks).
- **`SzLogging` is a process-wide `object`**, independent of the environment
  (no `getLogging()`, no lifetime or ordering rule). Every logging call is
  allowed at any time from any thread, also inside a callback (v5). Native
  releases each callback through sz-rust-sdk's release hook, possibly on the
  thread that finishes its last invocation (the JNI global reference's drop
  attaches that thread). A registration's handle is freed exactly once, under
  its lock; the lock is never held across the native unregister. Unregistering
  outside a callback waits for in-flight invocations: doing it while holding a
  lock the callback takes deadlocks.
- **Adding a native method**: an `external fun` in `internal/Native.kt` and a
  `Java_io_github_brianmacy_sz_internal_Native_<name>` in `native/src`; the
  JNI symbols test checks both directions.
- **No mocks.** Tests use the real engine (see TEST_STANDARDS.md).
- **100% line coverage** of `sdk`; ktlint, rustfmt and clippy
  (`--all-targets --all-features -- -D warnings`) clean.
- **Generated files** (`SzFlags.kt`) change only through the generator; CI
  fails on drift.
- **Dependencies** from git are pinned by full commit SHA.
- **No AI attribution** in commits, PR bodies or files. Commits are signed.
- Docs: README, CHANGELOG (Keep a Changelog), KDoc and `docs/api-mapping.md`
  change with the API.
