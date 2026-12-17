package io.github.brianmacy.sz.core

import io.github.brianmacy.sz.SzConfigurationException
import io.github.brianmacy.sz.SzLogCallback
import io.github.brianmacy.sz.SzLogLevel
import io.github.brianmacy.sz.SzLogRecord
import io.github.brianmacy.sz.SzLogRegistration
import io.github.brianmacy.sz.internal.Native
import io.github.brianmacy.sz.internal.NativeLogSink
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One registration's callback, as the JNI library delivers to it. */
internal class LogSink(
    private val callback: SzLogCallback,
) : NativeLogSink {
    val active = AtomicBoolean(true)

    override fun deliver(
        level: Int,
        rawModule: String,
        message: String,
    ) {
        // Out of range, or OFF (a filter value, never a message level): drop.
        val logLevel = SzLogLevel.entries.getOrNull(level)
        if (!active.get() || logLevel == null || logLevel == SzLogLevel.OFF) return
        LogCallbackDepth.during {
            try {
                callback(SzLogRecord(logLevel, rawModule, message))
            } catch (e: Throwable) {
                // A callback has no caller to report to: hand its failure to the thread's
                // uncaught-exception handler, as for any thread's unhandled exception.
                val thread = Thread.currentThread()
                thread.uncaughtExceptionHandler?.uncaughtException(thread, e)
            }
        }
    }
}

/** A native log registration. */
internal class CoreLogRegistration(
    handle: Long,
    private val sink: LogSink,
) : SzLogRegistration {
    /** The native handle, or 0 once released. */
    private val handle = AtomicLong(handle)

    override val isRegistered: Boolean get() = sink.active.get()

    override fun unregister() {
        val taken = handle.getAndSet(0L)
        if (taken == 0L) return
        sink.active.set(false)
        // From inside a callback, sz-rust-sdk deactivates the callback but leaves an inactive
        // native registration for the process (4.5.0 cannot unregister there). Either way it
        // drops the forwarder, and with it the global reference to [sink], once no invocation
        // is running it, possibly on a native logging thread.
        Native.logUnregister(taken)
    }

    override fun leak() {
        val taken = handle.getAndSet(0L)
        if (taken != 0L) Native.logLeak(taken)
    }
}

/** How deep the current thread is inside SDK log callbacks. */
internal object LogCallbackDepth {
    private val depth = ThreadLocal.withInitial { 0 }

    val isInside: Boolean get() = depth.get() > 0

    fun during(body: () -> Unit) {
        depth.set(depth.get() + 1)
        try {
            body()
        } finally {
            depth.set(depth.get() - 1)
        }
    }

    fun refuseInside(operation: String) {
        if (isInside) {
            throw SzConfigurationException("Cannot change log sinks from inside a log callback ($operation).")
        }
    }
}
