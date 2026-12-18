package io.github.brianmacy.sz.core

import io.github.brianmacy.sz.SzBadInputException
import io.github.brianmacy.sz.SzLogCallback
import io.github.brianmacy.sz.SzLogCallbackOptions
import io.github.brianmacy.sz.SzLogCapture
import io.github.brianmacy.sz.SzLogLevel
import io.github.brianmacy.sz.SzLogRecord
import io.github.brianmacy.sz.SzLogRegistration
import io.github.brianmacy.sz.internal.Native
import io.github.brianmacy.sz.internal.NativeLogSink
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One registration's callback, as the JNI library delivers to it. Native holds it (a JNI global
 * reference) until it releases the registration; [active] is shared with the registration, which
 * holds no reference to the callback, so the callback is collectable once native releases it.
 */
internal class LogSink(
    private val callback: SzLogCallback,
    val active: AtomicBoolean = AtomicBoolean(true),
) : NativeLogSink {
    override fun deliver(
        level: Int,
        rawModule: String,
        message: String,
        timestampNs: Long,
        threadId: Long,
        session: String?,
        present: Int,
    ) {
        // Out of range, or OFF (a filter value, never a message level): drop.
        val logLevel = SzLogLevel.entries.getOrNull(level)
        if (!active.get() || logLevel == null || logLevel == SzLogLevel.OFF) return
        val record =
            SzLogRecord(
                level = logLevel,
                rawModule = rawModule,
                message = message,
                timestampNs = timestampNs.takeIf { present and NativeLogSink.HAS_TIMESTAMP != 0 },
                threadId = threadId.takeIf { present and NativeLogSink.HAS_THREAD_ID != 0 },
                session = session,
            )
        try {
            callback(record)
        } catch (e: Throwable) {
            // A callback has no caller to report to: hand its failure to the thread's
            // uncaught-exception handler, as for any thread's unhandled exception.
            val thread = Thread.currentThread()
            thread.uncaughtExceptionHandler?.uncaughtException(thread, e)
        }
    }
}

/**
 * A native log registration.
 *
 * [handle] (the JNI library's boxed sz-rust-sdk registration) is released exactly once, by
 * [unregister] or [leak], under [lock]; [setLevel] and [getLevel] use it under the same lock, so
 * it is never freed while in use. The lock is never held across the native unregister, which
 * waits for in-flight callbacks: a callback may call any method here without deadlocking on it.
 * The native level calls neither wait nor log (libSzLogging `setCallbackLevel`), so holding the
 * lock across them blocks nothing.
 */
internal class CoreLogRegistration(
    handle: Long,
    private val active: AtomicBoolean,
) : SzLogRegistration {
    private val lock = Any()

    /** The native handle, or 0 once released. Guarded by [lock]. */
    private var handle = handle

    override val isRegistered: Boolean get() = active.get()

    /** Takes the handle (0 if it is already released). */
    private fun take(): Long =
        synchronized(lock) {
            handle.also { handle = 0L }
        }

    override fun unregister() {
        val taken = take()
        if (taken == 0L) return
        active.set(false)
        // Outside any callback this waits for in-flight invocations and releases the callback;
        // inside one (its own or another's) native returns at once and releases the callback
        // when the last in-flight invocation returns.
        Native.logUnregister(taken)
    }

    override fun leak() {
        val taken = take()
        if (taken != 0L) Native.logLeak(taken)
    }

    override fun setLevel(minLevel: SzLogLevel): Unit =
        synchronized(lock) {
            Native.logSetCallbackLevel(live(), minLevel.ordinal)
        }

    override fun getLevel(): SzLogLevel =
        synchronized(lock) {
            SzLogLevel.entries[Native.logGetCallbackLevel(live())]
        }

    /** The handle; throws once it is released. Call under [lock]. */
    private fun live(): Long =
        handle.takeIf { it != 0L }
            ?: throw SzBadInputException("The log registration was unregistered or leaked.")
}

/** The records a capture's callback collects. */
internal class LogRecordBuffer : SzLogCallback {
    private val records = mutableListOf<SzLogRecord>()

    override fun invoke(record: SzLogRecord) {
        synchronized(records) { records += record }
    }

    /** The records so far; empties the buffer. */
    fun take(): List<SzLogRecord> =
        synchronized(records) {
            records.toList().also { records.clear() }
        }
}

/** Registers [callback] for messages from every thread or, with [threadLocal], this one. */
internal fun registerLogSink(
    options: SzLogCallbackOptions,
    threadLocal: Boolean,
    callback: SzLogCallback,
): SzLogRegistration {
    val sink = LogSink(callback)
    val handle = Native.logRegister(options.minLevel.ordinal, options.format.ordinal, threadLocal, sink)
    return CoreLogRegistration(handle, sink.active)
}

/**
 * A [SzLogCapture] over a thread-local registration whose callback is [buffer].
 *
 * [finish] runs the unregister and the take under [lock], so a concurrent [finish] cannot take a
 * partial buffer while the first waits for an in-flight invocation. The callback takes only the
 * buffer's own lock, never [lock], so waiting for it under [lock] cannot deadlock.
 */
internal class CoreLogCapture(
    private val registration: SzLogRegistration,
    private val buffer: LogRecordBuffer,
) : SzLogCapture {
    private val lock = Any()

    override fun finish(): List<SzLogRecord> =
        synchronized(lock) {
            registration.unregister()
            buffer.take()
        }
}
