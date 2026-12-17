package io.github.brianmacy.sz

import io.github.brianmacy.sz.core.CoreLogCapture
import io.github.brianmacy.sz.core.LogRecordBuffer
import io.github.brianmacy.sz.core.LogSink
import io.github.brianmacy.sz.core.registerLogSink
import io.github.brianmacy.sz.internal.Native
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant

/** The severity of a Senzing log message, in increasing order (native `SzLogLevel`). */
public enum class SzLogLevel {
    TRACE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
    CRITICAL,

    /** A filter value that disables logging; never the level of a message. */
    OFF,
    ;

    public companion object {
        /**
         * Parses a level name, ignoring case and surrounding blanks (`WARNING` means [WARN]).
         *
         * @throws SzBadInputException for an unknown name.
         */
        public fun parse(text: String): SzLogLevel {
            val name = text.trim().uppercase().let { if (it == "WARNING") "WARN" else it }
            return entries.firstOrNull { it.name == name }
                ?: throw SzBadInputException("Unknown log level: \"$text\"")
        }
    }
}

/** The layout of a Senzing log message (native `SzLogFormat`). */
public enum class SzLogFormat {
    /** The classic Senzing layout. */
    LEGACY,

    /** One JSON object per message. */
    JSONL,

    /** The message text only. */
    BARE,

    /** The engine's default layout. */
    DEFAULT,
    ;

    public companion object {
        /**
         * Parses a format name, ignoring case and surrounding blanks (`JSON` means [JSONL]).
         *
         * @throws SzBadInputException for an unknown name.
         */
        public fun parse(text: String): SzLogFormat {
            val name = text.trim().uppercase().let { if (it == "JSON") "JSONL" else it }
            return entries.firstOrNull { it.name == name }
                ?: throw SzBadInputException("Unknown log format: \"$text\"")
        }
    }
}

/**
 * The kind of a default log output (native `SzLogOutputType`; the ordinals are the native
 * values).
 */
public enum class SzLogOutputType {
    STDERR,
    STDOUT,

    /** A file, truncated when set. */
    FILE,
    NULL,

    /** A default callback is set; reported by [SzLogging.getDefaultOutput] only. */
    CALLBACK,

    /** A file, appended to. */
    FILE_APPEND,
}

/** Where the default log sink writes. */
public sealed class SzLogOutput {
    /** The kind of this output. */
    public abstract val outputType: SzLogOutputType

    /** The file path of a [File] output, otherwise null. */
    public open val path: String? get() = null

    /** Standard error (the engine's initial default). */
    public data object Stderr : SzLogOutput() {
        override val outputType: SzLogOutputType get() = SzLogOutputType.STDERR
    }

    /** Standard output. */
    public data object Stdout : SzLogOutput() {
        override val outputType: SzLogOutputType get() = SzLogOutputType.STDOUT
    }

    /** Discards every message. */
    public data object Null : SzLogOutput() {
        override val outputType: SzLogOutputType get() = SzLogOutputType.NULL
    }

    /**
     * A default callback is set ([SzLogging.setDefaultCallback]). Reported by
     * [SzLogging.getDefaultOutput] only: [SzLogging.setDefaultOutput] rejects it.
     */
    public data object Callback : SzLogOutput() {
        override val outputType: SzLogOutputType get() = SzLogOutputType.CALLBACK
    }

    /**
     * A file; its parent directories are created. Setting it truncates the file, or with
     * [append] keeps its content.
     */
    public data class File(
        override val path: String,
        val append: Boolean = false,
    ) : SzLogOutput() {
        override val outputType: SzLogOutputType
            get() = if (append) SzLogOutputType.FILE_APPEND else SzLogOutputType.FILE
    }

    public companion object {
        /** A file output that appends, keeping the file's content (`SZ_LOG_OUTPUT_FILE_APPEND`). */
        @JvmStatic
        public fun appendFile(path: String): SzLogOutput = File(path, append = true)
    }
}

/**
 * How a log callback receives messages.
 *
 * @property minLevel The lowest level delivered.
 * @property format The layout of each message (default [SzLogFormat.BARE]: the text only).
 */
public data class SzLogCallbackOptions(
    public val minLevel: SzLogLevel,
    public val format: SzLogFormat = SzLogFormat.BARE,
)

/**
 * One log message delivered to a callback.
 *
 * @property level The message's level.
 * @property rawModule The native module text, `module:threadHash`.
 * @property message The message, laid out in the registration's [SzLogFormat].
 * @property timestampNs When native logged the message: UTC nanoseconds since the Unix epoch.
 *   Always set on a record native delivers.
 * @property threadId The OS id of the logging thread (the id thread-local registrations filter
 *   on), as a `Long` with the native unsigned value's bits. Always set on a record native
 *   delivers.
 * @property session The session the message was logged for (its `instanceName`); null for a
 *   process-level message (environment initialization and destruction, the logging API itself,
 *   threads no session owns).
 */
public data class SzLogRecord(
    public val level: SzLogLevel,
    public val rawModule: String,
    public val message: String,
    public val timestampNs: Long? = null,
    public val threadId: Long? = null,
    public val session: String? = null,
) {
    /** When native logged the message (UTC), from [timestampNs], to the nanosecond. */
    public val timestamp: Instant?
        get() = timestampNs?.let { Instant.ofEpochSecond(Math.floorDiv(it, NANOS_PER_SECOND), Math.floorMod(it, NANOS_PER_SECOND)) }

    /** The module name ([rawModule] before its last `:`). */
    public val module: String get() = rawModule.substringBeforeLast(':', rawModule)

    /** The logging thread's hash ([rawModule] after its last `:`), or empty. */
    public val threadHash: String get() = if (':' in rawModule) rawModule.substringAfterLast(':') else ""

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

/**
 * Receives log records. Called on the thread that logged, possibly inside an SDK call, and
 * concurrently across threads: it must not call the engine (such a call throws inside an SDK call
 * on the same thread; elsewhere, such as on a session's background thread, it can deadlock) and
 * should return quickly. It may call any [SzLogging] function and any [SzLogRegistration] method. An exception
 * it throws goes to that thread's uncaught-exception handler.
 */
public typealias SzLogCallback = (SzLogRecord) -> Unit

/**
 * A log callback registration; [close] unregisters it, so it works with `use`.
 *
 * A registration lives until [close] or [unregister]: garbage collection never unregisters it,
 * so a dropped handle keeps the callback registered for the rest of the process (as [leak]).
 *
 * Native owns the end of the callback's life: it releases the callback (and everything it
 * captured) exactly once, after the registration is removed and no invocation of it is in
 * flight. The registration object holds no reference to the callback.
 *
 * **Deadlock rule:** [unregister] (and [close]) outside a callback waits for invocations in
 * flight on other threads. Calling it while holding a lock that the callback takes deadlocks:
 * the callback waits for the lock, and [unregister] waits for the callback.
 */
public interface SzLogRegistration : AutoCloseable {
    /**
     * Stops delivery and unregisters the callback (native `SzLogging_unregisterCallback`).
     * Idempotent.
     *
     * Outside any log callback it waits for invocations in flight on other threads, and native
     * has released the callback when it returns: once nothing else references it, the callback
     * is collectable. Inside a log callback (its own or another's) delivery stops and it returns
     * at once; native releases the callback when its last in-flight invocation returns, on the
     * thread that finishes it.
     *
     * Once process exit has started, delivery still stops, but native refuses the unregister:
     * the native registration and the callback are never released.
     */
    public fun unregister()

    /** Keeps the callback registered for the life of the process, releasing this handle. */
    public fun leak()

    /** Whether the callback still receives records. */
    public val isRegistered: Boolean

    /**
     * Changes this callback's minimum level in place (native `SzLogging_setCallbackLevel`);
     * native recomputes the effective level. Any thread, any time, also inside a callback.
     *
     * @throws SzBadInputException once the registration is unregistered or leaked.
     */
    public fun setLevel(minLevel: SzLogLevel)

    /**
     * This callback's current minimum level (native `SzLogging_getCallbackLevel`).
     *
     * @throws SzBadInputException once the registration is unregistered or leaked.
     */
    public fun getLevel(): SzLogLevel

    /** Unregisters ([unregister]). */
    override fun close(): Unit = unregister()
}

/**
 * The records logged on the thread that created it ([SzLogging.captureThreadLogs]), collected
 * until [finish]; [close] ends the capture and discards them. Garbage collection never ends a
 * capture: it lives until [finish] or [close].
 *
 * It is one thread-local registration whose callback owns the buffer. Work the engine does on
 * its own threads is not captured, nor are calls made through [SzAsyncEngine] (its own worker
 * threads) or after a coroutine resumes on another thread.
 */
public interface SzLogCapture : AutoCloseable {
    /**
     * Unregisters, then returns everything captured. Concurrent and later calls return an empty
     * list: the first call waits for any invocation in flight and returns its records too.
     */
    public fun finish(): List<SzLogRecord>

    /** Ends the capture, discarding what it collected ([finish]). */
    override fun close() {
        finish()
    }
}

/**
 * The process-wide Senzing log controls, over the native v5 `libSzLogging` API (through
 * sz-rust-sdk). Mirrors the C++ and Rust SDKs' static `SzLogging`.
 *
 * Logging is process-global native state, independent of every [SzEnvironment]: there is no
 * logging instance to create, keep alive or destroy. Configure it before, during or after an
 * environment's life (an environment uses whatever is configured), and register or unregister
 * callbacks in any order relative to the environment; a [SzLogRegistration] and an environment
 * never have to outlive each other. Registering before creating an environment captures its
 * initialization messages.
 *
 * Every function may be called at any time, from any thread, including from inside a log
 * callback (registering, unregistering, changing levels, and replacing the default output,
 * format or callback). See [SzLogRegistration] for when native releases a callback and for the
 * deadlock rule of unregistering while holding a lock the callback takes.
 *
 * Every function throws [SzUnrecoverableException] once process exit has started.
 */
public object SzLogging {
    /** Registers a callback for messages from every thread (native scope `PROCESS`). */
    @JvmStatic
    public fun registerCallback(
        options: SzLogCallbackOptions,
        callback: SzLogCallback,
    ): SzLogRegistration = registerLogSink(options, threadLocal = false, callback)

    /** Registers a callback for messages at [minLevel] and above, in [SzLogFormat.BARE]. */
    @JvmStatic
    public fun registerCallback(
        minLevel: SzLogLevel,
        callback: SzLogCallback,
    ): SzLogRegistration = registerCallback(SzLogCallbackOptions(minLevel), callback)

    /**
     * Registers a callback for messages logged on the **calling OS thread** only (native scope
     * `THREAD`).
     *
     * Work the engine does on its own threads is not delivered, nor are calls made through
     * [SzAsyncEngine] (its own worker threads). Register from a platform thread: a virtual
     * thread can move between carrier threads. The registration stays registered after its
     * thread exits, and OS thread ids can be reused, so unregister it before the thread exits.
     * While it lives, native lowers the effective level process-wide to its level if needed.
     */
    @JvmStatic
    public fun registerThreadLocalCallback(
        options: SzLogCallbackOptions,
        callback: SzLogCallback,
    ): SzLogRegistration = registerLogSink(options, threadLocal = true, callback)

    /** [registerThreadLocalCallback] at [minLevel] and above, in [SzLogFormat.BARE]. */
    @JvmStatic
    public fun registerThreadLocalCallback(
        minLevel: SzLogLevel,
        callback: SzLogCallback,
    ): SzLogRegistration = registerThreadLocalCallback(SzLogCallbackOptions(minLevel), callback)

    /**
     * Collects the records logged on the calling thread until [SzLogCapture.finish]: one
     * thread-local registration ([registerThreadLocalCallback]) whose callback owns the buffer.
     */
    @JvmStatic
    public fun captureThreadLogs(options: SzLogCallbackOptions): SzLogCapture {
        val buffer = LogRecordBuffer()
        return CoreLogCapture(registerThreadLocalCallback(options, buffer), buffer)
    }

    /** [captureThreadLogs] at [minLevel] and above, in [SzLogFormat.BARE]. */
    @JvmStatic
    public fun captureThreadLogs(minLevel: SzLogLevel): SzLogCapture = captureThreadLogs(SzLogCallbackOptions(minLevel))

    /**
     * Makes [callback] the default output, at `options.minLevel` and in `options.format`, in one
     * call (native `SzLogging_setDefaultCallbackEx`). There is no handle: the callback stays
     * until [setDefaultOutput] or another `setDefaultCallback` replaces it, and native then
     * releases it. Marks native logging as user-configured: environment initialization no
     * longer changes the default level or format.
     */
    @JvmStatic
    public fun setDefaultCallback(
        options: SzLogCallbackOptions,
        callback: SzLogCallback,
    ) {
        Native.logSetDefaultCallback(options.minLevel.ordinal, options.format.ordinal, LogSink(callback))
    }

    /**
     * Replaces the default output; the default level and format are kept. A file output is
     * flushed when the output is replaced, when the environment is destroyed, and at process
     * exit.
     *
     * @throws SzBadInputException for [SzLogOutput.Callback] (get-only: use
     *   [setDefaultCallback]), or a file path that is empty, contains NUL, or cannot be opened
     *   (the previous output is kept).
     */
    @JvmStatic
    public fun setDefaultOutput(output: SzLogOutput) {
        val path = output.path?.let(::writableLogFile)
        Native.logSetDefaultOutput(output.outputType.ordinal, path)
    }

    /** The current default output, including a file's path and mode. */
    @JvmStatic
    public fun getDefaultOutput(): SzLogOutput {
        val path = arrayOfNulls<String>(1)
        return when (SzLogOutputType.entries[Native.logGetDefaultOutput(path)]) {
            SzLogOutputType.STDERR -> SzLogOutput.Stderr
            SzLogOutputType.STDOUT -> SzLogOutput.Stdout
            SzLogOutputType.NULL -> SzLogOutput.Null
            SzLogOutputType.CALLBACK -> SzLogOutput.Callback
            SzLogOutputType.FILE -> SzLogOutput.File(path[0]!!)
            SzLogOutputType.FILE_APPEND -> SzLogOutput.File(path[0]!!, append = true)
        }
    }

    /**
     * Sets the default output's message layout. Registered callbacks keep their own. Marks
     * native logging as user-configured.
     */
    @JvmStatic
    public fun setDefaultFormat(format: SzLogFormat) {
        Native.logSetDefaultFormat(format.ordinal)
    }

    /** The default output's message layout. */
    @JvmStatic
    public fun getDefaultFormat(): SzLogFormat = SzLogFormat.entries[Native.logGetDefaultFormat()]

    /**
     * Sets the default output's minimum level. Registered callbacks keep their own. Marks native
     * logging as user-configured.
     */
    @JvmStatic
    public fun setDefaultLogLevel(level: SzLogLevel) {
        Native.logSetDefaultLevel(level.ordinal)
    }

    /** The default output's minimum level: exactly what [setDefaultLogLevel] set. */
    @JvmStatic
    public fun getDefaultLogLevel(): SzLogLevel = SzLogLevel.entries[Native.logGetDefaultLevel()]

    /** The lowest level any sink receives: the minimum over the default output and every callback. */
    @JvmStatic
    public fun getEffectiveLogLevel(): SzLogLevel = SzLogLevel.entries[Native.logEffectiveLevel()]

    /**
     * Validates a log file path: creates its parent directories and opens it for appending
     * (which keeps its content), so an unusable path is reported before native logs an ERROR
     * for it.
     */
    private fun writableLogFile(path: String): String {
        if (path.isEmpty() || '\u0000' in path) {
            throw SzBadInputException("Log file path must be non-empty and contain no NUL: \"$path\"")
        }
        val file = File(path)
        file.absoluteFile.parentFile?.mkdirs()
        try {
            FileOutputStream(file, true).close()
        } catch (e: IOException) {
            throw SzBadInputException("Cannot open log file \"$path\" for appending: ${e.message}")
        }
        return path
    }
}
