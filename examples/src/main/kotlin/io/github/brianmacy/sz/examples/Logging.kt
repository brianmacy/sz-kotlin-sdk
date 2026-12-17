// Logging: capture the engine's native log messages with SzLogging.
//
// SzLogging is process-wide and independent of the environment: no environment is needed to
// configure it, and the environment uses whatever is configured. The Senzing 4.5.0 usage rule
// asks for this order:
//   1. register a callback BEFORE the engine is initialized, so initialization messages are
//      captured, and silence the default output (the callback is the only sink);
//   2. use the engine; only setDefaultLogLevel (and getEffectiveLogLevel) while it runs;
//   3. destroy the environment, THEN unregister and restore the default output.
//
// The callback only updates counters under a lock: callbacks must be fast and must never call
// back into the engine.
//
// Run: ./gradlew -q :examples:runLogging

package io.github.brianmacy.sz.examples

import io.github.brianmacy.sz.SzLogLevel
import io.github.brianmacy.sz.SzLogOutput
import io.github.brianmacy.sz.SzLogging
import io.github.brianmacy.sz.core.SzCoreEnvironment
import io.github.brianmacy.sz.testsupport.ExampleFailure
import io.github.brianmacy.sz.testsupport.ExampleRepository
import kotlin.system.exitProcess

/** What the callback collects: counts per level and the first few messages. */
private class LogStats {
    val byLevel = sortedMapOf<SzLogLevel, Int>()
    val firstMessages = mutableListOf<String>()
}

private fun run() {
    val repository = ExampleRepository()
    try {
        val stats = LogStats()
        // (1): before the environment exists.
        val registration =
            SzLogging.registerCallback(SzLogLevel.TRACE) { record ->
                synchronized(stats) {
                    stats.byLevel.merge(record.level, 1, Int::plus)
                    if (stats.firstMessages.size < 3) {
                        stats.firstMessages += "[${record.level}] ${record.module}: ${record.message.take(100)}"
                    }
                }
            }
        registration.use {
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            println("Effective log level with a TRACE callback: ${SzLogging.getEffectiveLogLevel()}")

            SzCoreEnvironment(
                instanceName = "example_logging",
                settings = repository.settings,
                verboseLogging = true,
            ).use { environment ->
                // (2): initialization and engine calls reach the callback.
                val engine = environment.getEngine()
                engine.addRecord("CUSTOMERS", "LOG1", """{"NAME_FULL":"Robert Smith","PHONE_NUMBER":"702-919-1300"}""")
                SzLogging.setDefaultLogLevel(SzLogLevel.WARN)
                engine.addRecord("CUSTOMERS", "LOG2", """{"NAME_FULL":"Bob Smith","PHONE_NUMBER":"702-919-1300"}""")
            }
            // (3): the environment is destroyed; nothing else is logging, so sinks may change.
        }
        SzLogging.setDefaultOutput(SzLogOutput.Stderr)
        SzLogging.setDefaultLogLevel(SzLogLevel.ERROR)

        synchronized(stats) {
            val total = stats.byLevel.values.sum()
            if (total == 0) throw ExampleFailure("the callback received no log messages")
            println("Captured $total messages:")
            for ((level, count) in stats.byLevel) println("  $level: $count")
            println("First messages:")
            stats.firstMessages.forEach { println("  $it") }
        }
    } finally {
        repository.remove()
    }
}

fun main() {
    try {
        run()
    } catch (e: Exception) {
        System.err.println("example_logging failed: $e")
        exitProcess(1)
    }
}
