package io.github.brianmacy.sz

import io.github.brianmacy.sz.core.CoreLogRegistration
import io.github.brianmacy.sz.core.LogCallbackDepth
import io.github.brianmacy.sz.core.LogSink
import io.github.brianmacy.sz.internal.Native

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

/** The kind of a default log output (native `SzLogOutputType`). */
public enum class SzLogOutputType { STDERR, STDOUT, FILE, NULL }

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
     * A file, truncated when set; its parent directories are created. [SzLogging.setDefaultOutput]
     * first opens it the way native does (write, create, truncate), so a file native cannot open,
     * an append-only one included, throws [SzBadInputException] and the previous output stays.
     */
    public data class File(
        override val path: String,
    ) : SzLogOutput() {
        override val outputType: SzLogOutputType get() = SzLogOutputType.FILE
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
 */
public data class SzLogRecord(
    public val level: SzLogLevel,
    public val rawModule: String,
    public val message: String,
) {
    /** The module name ([rawModule] before its last `:`). */
    public val module: String get() = rawModule.substringBeforeLast(':', rawModule)

    /** The logging thread's hash ([rawModule] after its last `:`), or empty. */
    public val threadHash: String get() = if (':' in rawModule) rawModule.substringAfterLast(':') else ""
}

/**
 * Receives log records. Called on the thread that logged, possibly inside an SDK call: it must
 * not call the SDK (such calls fail) and should return quickly. An exception it throws goes to
 * that thread's uncaught-exception handler.
 *
 * Do not call [SzLogging] while holding a lock this callback also takes: native can log
 * synchronously during an [SzLogging] call (on a native failure path), and the callback then runs
 * on that thread under the SDK's logging lock and deadlocks on yours.
 */
public typealias SzLogCallback = (SzLogRecord) -> Unit

/** A log callback registration; [close] unregisters it, so it works with `use`. */
public interface SzLogRegistration : AutoCloseable {
    /**
     * Stops delivery and releases the callback. Idempotent. The callback is released as soon as
     * no invocation is running it (possibly on a native logging thread).
     *
     * From inside a log callback, delivery stops at once and the callback is still released once
     * idle, but on Senzing 4.5.0 an inactive native registration stays for the rest of the
     * process: native still formats each record at or above its level for it, and its level
     * keeps [SzLogging.getEffectiveLogLevel] lowered.
     */
    public fun unregister()

    /** Keeps the callback registered for the life of the process, releasing this handle. */
    public fun leak()

    /** Whether the callback still receives records. */
    public val isRegistered: Boolean

    /** Unregisters ([unregister]). */
    override fun close(): Unit = unregister()
}

/**
 * The process-wide Senzing log controls, over the native `libSzLogging` API (through
 * sz-rust-sdk). Mirrors the C++ and Rust SDKs' static `SzLogging`.
 *
 * Logging is process-global native state, independent of every [SzEnvironment]: there is no
 * logging instance to create, keep alive or destroy, and an environment uses whatever is
 * configured. Its functions are static for Java callers (`@JvmStatic`).
 *
 * **Senzing 4.5.0 usage rule:** register or unregister callbacks, and set the default callback,
 * output or format, only while no Senzing threads are running: before the first initialization
 * of any subsystem ([SzEnvironment.getEngine], [SzEnvironment.getDiagnostic],
 * [SzEnvironment.getConfigManager] or [SzEnvironment.getProduct]; each runs its native `*_init`)
 * or after [SzEnvironment.destroy]. In 4.5.0 these changes rebuild native's sink list unlocked
 * while logging threads iterate it, and engine initialization starts a native thread that logs
 * on its own until destroy. Breaking the rule is undefined behavior inside native: the SDK
 * serializes its own logging calls and keeps its own memory valid, but cannot make native safe,
 * and does not enforce the rule. [setDefaultLogLevel] and [getEffectiveLogLevel] are safe at any
 * time, also while logging threads run. Registering before the first initialization also
 * captures its messages.
 *
 * Changing a sink (registering a callback, or setting the default callback, output or format)
 * from inside a log callback throws [SzConfigurationException].
 *
 * Native holds a small per-callback shell (two words), never freed, not the callback itself:
 * 4.5.0 does not wait for running invocations when it unregisters and ignores unregistering
 * during process exit. That leak is intended; the callback itself is released once idle.
 */
public object SzLogging {
    /** Registers a callback for messages from every thread (see the usage rule above). */
    @JvmStatic
    public fun registerCallback(
        options: SzLogCallbackOptions,
        callback: SzLogCallback,
    ): SzLogRegistration {
        LogCallbackDepth.refuseInside("registering a log callback")
        val sink = LogSink(callback)
        val handle = Native.logRegister(options.minLevel.ordinal, options.format.ordinal, sink)
        return CoreLogRegistration(handle, sink)
    }

    /** Registers a callback for messages at [minLevel] and above, in [SzLogFormat.BARE]. */
    @JvmStatic
    public fun registerCallback(
        minLevel: SzLogLevel,
        callback: SzLogCallback,
    ): SzLogRegistration = registerCallback(SzLogCallbackOptions(minLevel), callback)

    /**
     * Replaces the default sink with a callback, until another default callback or output
     * replaces it (the replaced callback is released once idle).
     *
     * On Senzing 4.5.0, with several logging threads use [SzLogFormat.BARE], [SzLogFormat.LEGACY]
     * or [SzLogFormat.JSONL] here, not [SzLogFormat.DEFAULT]: native's default callback sink is
     * unlocked and the default pattern formatter rewrites a cached timestamp per record, so
     * concurrent records race (torn timestamps). Registered callbacks and the outputs are
     * unaffected; native v5 fixes this.
     */
    @JvmStatic
    public fun setDefaultCallback(
        options: SzLogCallbackOptions,
        callback: SzLogCallback,
    ) {
        LogCallbackDepth.refuseInside("setDefaultCallback")
        Native.logSetDefaultCallback(options.minLevel.ordinal, options.format.ordinal, LogSink(callback))
    }

    /** Replaces the default sink with an output. */
    @JvmStatic
    public fun setDefaultOutput(output: SzLogOutput) {
        LogCallbackDepth.refuseInside("setDefaultOutput")
        Native.logSetDefaultOutput(output.outputType.ordinal, output.path)
    }

    /** Sets the default sink's message layout. */
    @JvmStatic
    public fun setDefaultFormat(format: SzLogFormat) {
        LogCallbackDepth.refuseInside("setDefaultFormat")
        Native.logSetDefaultFormat(format.ordinal)
    }

    /** Sets the default sink's minimum level. Safe at any time, also while logging threads run. */
    @JvmStatic
    public fun setDefaultLogLevel(level: SzLogLevel) {
        Native.logSetDefaultLevel(level.ordinal)
    }

    /** The lowest level any sink receives. Safe at any time, also while logging threads run. */
    @JvmStatic
    public fun getEffectiveLogLevel(): SzLogLevel = SzLogLevel.entries[Native.logEffectiveLevel()]
}
