package io.github.brianmacy.sz

import io.github.brianmacy.sz.core.LogSink
import io.github.brianmacy.sz.core.SzCoreEnvironment
import io.github.brianmacy.sz.testsupport.SenzingRuntime
import io.github.brianmacy.sz.testsupport.TestRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [SzLogging] against the real native `libSzLogging` (no mocks).
 *
 * Logging is process-wide, so each test changes sinks only while no engine is initialized (the
 * Senzing 4.5.0 usage rule; only the level changes while an engine runs), silences the default
 * output on entry and restores the native defaults (stderr, legacy format, ERROR) on exit.
 *
 * A deterministic native message without an engine: `SzConfigMgr_init` logs
 * `SzConfigMgr_init([<instance name>],[<settings>],[0])` at TRACE on the calling thread (when
 * some sink receives TRACE), before it rejects settings that are not JSON. The instance name is
 * each test's marker. (The SDK rejects an unopenable log file before native, so the native
 * "Failed to create file log sink" ERROR the other SDKs' tests use is out of reach here.)
 */
class SzLoggingTest {
    /** A thread-safe sink of the records a callback receives. */
    private class LogCollector : (SzLogRecord) -> Unit {
        private val storage = Collections.synchronizedList(mutableListOf<SzLogRecord>())

        val records: List<SzLogRecord> get() = synchronized(storage) { storage.toList() }

        override fun invoke(record: SzLogRecord) {
            storage += record
        }

        fun matching(marker: String): List<SzLogRecord> = records.filter { marker in it.message }
    }

    /** Process-wide logging state for one test; [close] restores the native defaults. */
    private class LoggingFixture : AutoCloseable {
        val directory: File = Files.createTempDirectory("sz-kotlin-sdk-logging-").toFile()

        /** A regular file: any path beneath it cannot be opened. */
        private val blocker = directory.resolve("blocker").apply { writeText("blocker") }

        init {
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            SzLogging.setDefaultLogLevel(SzLogLevel.ERROR)
        }

        override fun close() {
            SzLogging.setDefaultOutput(SzLogOutput.Stderr)
            SzLogging.setDefaultFormat(SzLogFormat.LEGACY)
            SzLogging.setDefaultLogLevel(SzLogLevel.ERROR)
            directory.deleteRecursively()
        }

        /** A path that cannot be opened, naming [marker]. */
        fun unopenablePath(marker: String): String = blocker.resolve("$marker.log").path

        /**
         * Makes native log a TRACE message naming [marker] on the calling thread, inside an SDK
         * call ([SzEnvironment.getConfigManager]); [during] runs while the environment is active.
         */
        fun emitTrace(
            marker: String,
            during: (SzCoreEnvironment) -> Unit = {},
        ) {
            SzCoreEnvironment(instanceName = marker, settings = "{not json").use { environment ->
                during(environment)
                assertFailsWith<SzException> { environment.getConfigManager() }
            }
        }

        /**
         * Makes native log `Exception: unable to open database file` at CRITICAL: the config
         * manager cannot open a repository in a directory that does not exist. Logged inside
         * an SDK call on the calling thread; [during] runs while the environment is active.
         */
        fun emitCritical(during: (SzCoreEnvironment) -> Unit = {}) {
            val settings = SenzingRuntime.current.settings("sqlite3://na:na@${unopenablePath("db")}/G2C.db")
            SzCoreEnvironment(instanceName = "sz-logging-critical", settings = settings).use { environment ->
                during(environment)
                assertFailsWith<SzDatabaseException> { environment.getConfigManager() }
            }
        }
    }

    private fun parseJson(text: String) = Json.parseToJsonElement(text).jsonObject

    // Each helper returns only a weak reference to a capturing (so not singleton) callback, so
    // nothing in the test keeps it reachable.

    private fun leakedCallback(): WeakReference<SzLogCallback> {
        val delivered = AtomicInteger()
        val callback: SzLogCallback = { delivered.incrementAndGet() }
        // CRITICAL lowers nothing (the native default is ERROR).
        SzLogging.registerCallback(SzLogLevel.CRITICAL, callback).leak()
        return WeakReference(callback)
    }

    private fun unregisteredCallback(fixture: LoggingFixture): WeakReference<SzLogCallback> {
        val delivered = AtomicInteger()
        val callback: SzLogCallback = { if (DATABASE_FAILURE in it.message) delivered.incrementAndGet() }
        SzLogging.registerCallback(SzLogLevel.CRITICAL, callback).use { fixture.emitCritical() }
        assertEquals(1, delivered.get())
        return WeakReference(callback)
    }

    private fun selfUnregisteringCallback(fixture: LoggingFixture): WeakReference<SzLogCallback> {
        val delivered = AtomicInteger()
        val handle = AtomicReference<SzLogRegistration?>()
        val callback: SzLogCallback = {
            if (DATABASE_FAILURE in it.message) {
                delivered.incrementAndGet()
                handle.get()!!.unregister()
            }
        }
        // CRITICAL: the inactive native registration it leaves lowers nothing.
        handle.set(SzLogging.registerCallback(SzLogLevel.CRITICAL, callback))
        fixture.emitCritical()
        fixture.emitCritical()
        assertFalse(handle.get()!!.isRegistered)
        assertEquals(1, delivered.get())
        return WeakReference(callback)
    }

    private fun replacedDefaultCallback(fixture: LoggingFixture): WeakReference<SzLogCallback> {
        val delivered = AtomicInteger()
        val callback: SzLogCallback = { if (DATABASE_FAILURE in it.message) delivered.incrementAndGet() }
        SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.CRITICAL), callback)
        fixture.emitCritical()
        SzLogging.setDefaultOutput(SzLogOutput.Null)
        assertEquals(1, delivered.get())
        return WeakReference(callback)
    }

    /** Whether [reference] is cleared within a few garbage collections. */
    private fun collected(reference: WeakReference<*>): Boolean {
        repeat(50) {
            if (reference.get() == null) return true
            System.gc()
            Thread.sleep(20)
        }
        return reference.get() == null
    }

    @Test
    fun `test_levels parse and print their canonical names`() {
        for (level in SzLogLevel.entries) {
            assertEquals(level, SzLogLevel.parse(level.name))
            assertEquals(level, SzLogLevel.parse(" ${level.name.lowercase()}\n"))
        }
        assertEquals(listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "CRITICAL", "OFF"), SzLogLevel.entries.map { it.name })
        assertEquals(SzLogLevel.WARN, SzLogLevel.parse("Warning"))
        assertTrue(SzLogLevel.TRACE < SzLogLevel.DEBUG && SzLogLevel.CRITICAL < SzLogLevel.OFF)
        assertEquals((0..6).toList(), SzLogLevel.entries.map { it.ordinal })
        val error = assertFailsWith<SzBadInputException> { SzLogLevel.parse("LOUD") }
        assertTrue(error.message.contains("LOUD"), error.message)
    }

    @Test
    fun `test_formats parse and print their canonical names`() {
        for (format in SzLogFormat.entries) assertEquals(format, SzLogFormat.parse(format.name.lowercase()))
        assertEquals(listOf("LEGACY", "JSONL", "BARE", "DEFAULT"), SzLogFormat.entries.map { it.name })
        assertEquals(SzLogFormat.JSONL, SzLogFormat.parse(" json "))
        assertEquals((0..3).toList(), SzLogFormat.entries.map { it.ordinal })
        assertEquals(listOf("STDERR", "STDOUT", "FILE", "NULL"), SzLogOutputType.entries.map { it.name })
        val error = assertFailsWith<SzBadInputException> { SzLogFormat.parse("XML") }
        assertTrue(error.message.contains("XML"), error.message)
    }

    @Test
    fun `test_valueTypes options, outputs and records`() {
        val options = SzLogCallbackOptions(SzLogLevel.WARN)
        assertEquals(SzLogFormat.BARE, options.format)
        assertEquals(SzLogCallbackOptions(SzLogLevel.WARN, SzLogFormat.JSONL), options.copy(format = SzLogFormat.JSONL))

        assertEquals(SzLogOutputType.STDERR, SzLogOutput.Stderr.outputType)
        assertEquals(null, SzLogOutput.Stderr.path)
        assertEquals(SzLogOutputType.STDOUT, SzLogOutput.Stdout.outputType)
        assertEquals(null, SzLogOutput.Stdout.path)
        assertEquals(SzLogOutputType.NULL, SzLogOutput.Null.outputType)
        assertEquals(null, SzLogOutput.Null.path)
        assertEquals(SzLogOutputType.FILE, SzLogOutput.File("/x/y.log").outputType)
        assertEquals("/x/y.log", SzLogOutput.File("/x/y.log").path)

        val record = SzLogRecord(SzLogLevel.INFO, "a:b:82eb15f5", "hello")
        assertEquals("a:b", record.module)
        assertEquals("82eb15f5", record.threadHash)
        assertEquals(SzLogRecord(SzLogLevel.INFO, "a:b:82eb15f5", "hello"), record)
        val bare = SzLogRecord(SzLogLevel.INFO, "solo", "")
        assertEquals("solo", bare.module)
        assertEquals("", bare.threadHash)
    }

    @Test
    fun `test_logging needs no active environment, and the environment uses it`() {
        LoggingFixture().use { fixture ->
            assertNull(SzCoreEnvironment.getActiveInstance(), "no environment is active")
            val collector = LogCollector()
            // Registered before the engine starts and unregistered after destroy (4.5.0 usage rule).
            val registration = SzLogging.registerCallback(SzLogLevel.TRACE, collector)
            fixture.emitTrace("standalone-before")

            val repository = TestRepository()
            try {
                val environment =
                    SzCoreEnvironment(instanceName = "standalone", settings = repository.settings, verboseLogging = true)
                environment.use {
                    // The engine logs to the callback configured outside the environment.
                    environment.getEngine().getStats()
                    // Only the level changes while the engine runs: it is safe at any time.
                    SzLogging.setDefaultLogLevel(SzLogLevel.WARN)
                    assertEquals(SzLogLevel.TRACE, SzLogging.getEffectiveLogLevel(), "kept for the callback")
                }
            } finally {
                repository.remove()
            }

            fixture.emitTrace("standalone-after")
            assertTrue(registration.isRegistered)
            registration.close()
            assertEquals(SzLogLevel.WARN, SzLogging.getEffectiveLogLevel())

            for (marker in listOf("standalone-before", "standalone-after")) {
                assertEquals(1, collector.matching(marker).size, "$marker: ${collector.records}")
            }
            assertTrue(collector.records.any { it.message.startsWith("Sz_stats(") }, collector.records.toString())
        }
    }

    @Test
    fun `test_registerCallback receives native messages in the bare format`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            val registration = SzLogging.registerCallback(SzLogLevel.TRACE, collector)
            fixture.emitTrace("register-bare")
            registration.unregister()

            val records = collector.matching("register-bare")
            assertEquals(1, records.size, collector.records.toString())
            val record = records.single()
            assertEquals(SzLogLevel.TRACE, record.level)
            assertTrue(record.module.isNotEmpty(), record.rawModule)
            // 4.5.0 appends `:threadHash` to the module; newer runtimes may not.
            assertEquals(listOf(record.module, record.threadHash).filter { it.isNotEmpty() }.joinToString(":"), record.rawModule)
            assertTrue(record.message.startsWith("SzConfigMgr_init([register-bare]"), "bare has no prefix: ${record.message}")
        }
    }

    @Test
    fun `test_SzLogging is static for Java callers and the interface defaults are JVM defaults`() {
        val functions = SzLogging::class.java.declaredMethods.filter { Modifier.isPublic(it.modifiers) }
        val expected =
            setOf(
                "registerCallback",
                "setDefaultCallback",
                "setDefaultOutput",
                "setDefaultFormat",
                "setDefaultLogLevel",
                "getEffectiveLogLevel",
            )
        assertEquals(expected, functions.map { it.name }.toSet())
        for (function in functions) assertTrue(Modifier.isStatic(function.modifiers), "${function.name} is static")
        assertTrue(SzLogRegistration::class.java.getMethod("close").isDefault)
        assertTrue(SzEnvironment::class.java.getMethod("close").isDefault)
        assertFailsWith<ClassNotFoundException> { Class.forName("io.github.brianmacy.sz.SzLogRegistration\$DefaultImpls") }
    }

    @Test
    fun `test_callbackFormats legacy, JSONL and default`() {
        LoggingFixture().use { fixture ->
            val legacy = LogCollector()
            val jsonl = LogCollector()
            val raw = LogCollector()
            val registrations =
                listOf(
                    SzLogging.registerCallback(SzLogCallbackOptions(SzLogLevel.TRACE, SzLogFormat.LEGACY), legacy),
                    SzLogging.registerCallback(SzLogCallbackOptions(SzLogLevel.TRACE, SzLogFormat.JSONL), jsonl),
                    SzLogging.registerCallback(SzLogCallbackOptions(SzLogLevel.TRACE, SzLogFormat.DEFAULT), raw),
                )
            fixture.emitTrace("formats")
            registrations.forEach { it.close() }

            val legacyRecord = legacy.matching("formats").single()
            assertTrue("[${legacyRecord.module}" in legacyRecord.message, legacyRecord.message)
            assertFalse(legacyRecord.message.startsWith("SzConfigMgr_init"), legacyRecord.message)
            val jsonRecord = jsonl.matching("formats").single()
            val json = parseJson(jsonRecord.message)
            assertEquals("trace", json.getValue("severity").jsonPrimitive.content, jsonRecord.message)
            assertTrue("formats" in json.getValue("message").jsonPrimitive.content, jsonRecord.message)
            assertEquals(1, raw.matching("formats").size)
        }
    }

    @Test
    fun `test_minLevel filters lower-severity messages`() {
        LoggingFixture().use { fixture ->
            val debug = LogCollector()
            val trace = LogCollector()
            SzLogging.registerCallback(SzLogLevel.DEBUG, debug).use {
                SzLogging.registerCallback(SzLogLevel.TRACE, trace).use {
                    fixture.emitTrace("filtered")
                }
            }
            assertEquals(1, trace.matching("filtered").size)
            assertTrue(debug.matching("filtered").isEmpty())
            assertTrue(debug.records.none { it.level < SzLogLevel.DEBUG }, debug.records.toString())
        }
    }

    @Test
    fun `test_unregister stops delivery, is idempotent and runs on close`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            val registration = SzLogging.registerCallback(SzLogLevel.TRACE, collector)
            assertTrue(registration.isRegistered)
            fixture.emitTrace("unregister-1")
            registration.unregister()
            assertFalse(registration.isRegistered)
            registration.unregister()
            registration.leak()
            fixture.emitTrace("unregister-2")
            assertEquals(1, collector.matching("unregister-1").size)
            assertTrue(collector.matching("unregister-2").isEmpty())

            // A second TRACE sink keeps native logging TRACE while the scoped one is closed.
            val released = LogCollector()
            SzLogging.registerCallback(SzLogLevel.TRACE, collector).use {
                SzLogging.registerCallback(SzLogLevel.TRACE, released).use { scoped ->
                    fixture.emitTrace("released-1")
                    assertTrue(scoped.isRegistered)
                }
                fixture.emitTrace("released-2")
            }
            assertEquals(1, released.matching("released-1").size)
            assertTrue(released.matching("released-2").isEmpty())
            assertEquals(1, collector.matching("released-2").size)
        }
    }

    @Test
    fun `test_leak keeps a released callback registered`() {
        LoggingFixture().use { fixture ->
            val armed = AtomicBoolean(true)
            val delivered = AtomicInteger()
            // Stays registered for the rest of the process. CRITICAL lowers nothing (the native
            // default is ERROR), and it counts only while this test runs.
            val registration =
                SzLogging.registerCallback(SzLogLevel.CRITICAL) { record ->
                    if (armed.get() && DATABASE_FAILURE in record.message) delivered.incrementAndGet()
                }
            registration.leak()
            assertTrue(registration.isRegistered)
            registration.unregister()
            assertTrue(registration.isRegistered, "a leaked registration cannot be unregistered")
            registration.close()
            fixture.emitCritical()
            armed.set(false)
            assertEquals(1, delivered.get())
        }
    }

    @Test
    fun `test_insideCallback refuses sink changes, SDK calls, and defers unregistration`() {
        LoggingFixture().use { fixture ->
            val outcomes = Collections.synchronizedList(mutableListOf<String>())
            val handle = AtomicReference<SzLogRegistration?>()
            val environment = AtomicReference<SzCoreEnvironment?>()
            val path = fixture.directory.resolve("x.log").path

            fun attempt(
                name: String,
                body: () -> Unit,
            ) {
                outcomes +=
                    try {
                        body()
                        "$name:ok"
                    } catch (e: SzException) {
                        "$name:${e::class.simpleName}:${e.message.substringBefore(' ')}"
                    }
            }
            val invocations = AtomicInteger()
            // ERROR, the native default: a registration released inside its callback stays
            // registered natively for the process, so a lower level would stay in effect.
            val registration =
                SzLogging.registerCallback(SzLogLevel.ERROR) { record ->
                    if (DATABASE_FAILURE !in record.message) return@registerCallback
                    invocations.incrementAndGet()
                    attempt("register") { SzLogging.registerCallback(SzLogLevel.ERROR) { } }
                    attempt("defaultCallback") { SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.ERROR)) { } }
                    attempt("output") { SzLogging.setDefaultOutput(SzLogOutput.File(path)) }
                    attempt("format") { SzLogging.setDefaultFormat(SzLogFormat.JSONL) }
                    attempt("level") { SzLogging.setDefaultLogLevel(SzLogLevel.ERROR) }
                    attempt("effective") { SzLogging.getEffectiveLogLevel() }
                    attempt("sdk") { environment.get()!!.getProduct() }
                    handle.get()!!.unregister()
                }
            handle.set(registration)
            fixture.emitCritical { environment.set(it) }
            assertFalse(registration.isRegistered)
            registration.unregister()
            val later = LogCollector()
            SzLogging.registerCallback(SzLogLevel.ERROR, later).use { fixture.emitCritical() }
            val refused = "${SzConfigurationException::class.simpleName}:Cannot"
            assertEquals(
                listOf(
                    "register:$refused",
                    "defaultCallback:$refused",
                    "output:$refused",
                    "format:$refused",
                    "level:ok",
                    "effective:ok",
                    "sdk:SzException:Re-entrant",
                ),
                outcomes.toList(),
            )
            assertFalse(File(path).exists())
            // The registration that unregistered itself received nothing more.
            assertEquals(1, invocations.get())
            assertEquals(1, later.matching(DATABASE_FAILURE).size)
        }
    }

    @Test
    fun `test_releasedCallbacks are freed once idle, also when unregistered inside a callback`() {
        LoggingFixture().use { fixture ->
            // Control: a leaked registration keeps its callback reachable for the process.
            val leaked = leakedCallback()
            val unregistered = unregisteredCallback(fixture)
            val selfUnregistered = selfUnregisteringCallback(fixture)
            val replacedDefault = replacedDefaultCallback(fixture)
            // sz-rust-sdk drops each forwarder (and its JNI global reference to the Kotlin sink)
            // once deactivated and idle; the in-callback one right after its invocation returns.
            assertTrue(collected(unregistered), "unregistered outside a callback")
            assertTrue(collected(selfUnregistered), "unregistered inside its own callback")
            assertTrue(collected(replacedDefault), "a replaced default callback")
            System.gc()
            assertNotNull(leaked.get(), "a leaked callback stays registered")
        }
    }

    @Test
    fun `test_callbackException goes to the thread's uncaught-exception handler`() {
        LoggingFixture().use { fixture ->
            val uncaught = Collections.synchronizedList(mutableListOf<Pair<Thread, Throwable>>())
            val delivered = AtomicInteger()
            SzLogging
                .registerCallback(SzLogLevel.TRACE) { record ->
                    if ("throwing" in record.message) {
                        delivered.incrementAndGet()
                        throw IllegalStateException("callback failed: ${record.message}")
                    }
                }.use {
                    val emitter =
                        thread(start = false) { fixture.emitTrace("throwing") }.apply {
                            setUncaughtExceptionHandler { thread, error -> uncaught += thread to error }
                        }
                    emitter.start()
                    emitter.join()
                    assertEquals(1, delivered.get())
                    val (thread, error) = uncaught.single()
                    assertSame(emitter, thread)
                    assertTrue(error is IllegalStateException && "throwing" in error.message!!, error.toString())
                }
        }
    }

    @Test
    fun `test_setDefaultCallback replaces the default sink until the output changes`() {
        LoggingFixture().use { fixture ->
            val bare = LogCollector()
            SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.TRACE), bare)
            fixture.emitTrace("default-bare")
            val legacy = LogCollector()
            SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.TRACE, SzLogFormat.LEGACY), legacy)
            fixture.emitTrace("default-legacy")
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            fixture.emitTrace("default-replaced")

            val bareRecord = bare.matching("default-bare").single()
            assertTrue(bareRecord.message.startsWith("SzConfigMgr_init([default-bare]"), bareRecord.message)
            val legacyRecord = legacy.matching("default-legacy").single()
            assertTrue("[${legacyRecord.module}" in legacyRecord.message, legacyRecord.message)
            assertFalse(legacyRecord.message.startsWith("SzConfigMgr_init"), legacyRecord.message)
            assertTrue(bare.matching("default-legacy").isEmpty())
            assertTrue(legacy.matching("default-replaced").isEmpty())
        }
    }

    @Test
    fun `test_defaultOutputFile writes the format set, and an output change truncates`() {
        LoggingFixture().use { fixture ->
            val file = fixture.directory.resolve("missing/nested/sz.log")
            SzLogging.setDefaultOutput(SzLogOutput.File(file.path))
            assertTrue(file.isFile, "parent directories are created")
            SzLogging.setDefaultFormat(SzLogFormat.JSONL)
            SzLogging.setDefaultLogLevel(SzLogLevel.TRACE)
            fixture.emitTrace("file-jsonl")
            SzLogging.setDefaultOutput(SzLogOutput.Null) // flushes and closes

            val line = file.readLines().first { "file-jsonl" in it }
            assertEquals("trace", parseJson(line).getValue("severity").jsonPrimitive.content, line)

            // Setting the output again truncates the file. (Senzing 4.5.0 also resets the format
            // to legacy; newer runtimes keep it, so set it.)
            SzLogging.setDefaultOutput(SzLogOutput.File(file.path))
            SzLogging.setDefaultFormat(SzLogFormat.LEGACY)
            fixture.emitTrace("file-legacy")
            SzLogging.setDefaultOutput(SzLogOutput.Stdout)
            SzLogging.setDefaultOutput(SzLogOutput.Stderr)
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            val text = file.readText()
            assertFalse("file-jsonl" in text, text)
            val legacy = text.lines().first { "file-legacy" in it }
            assertFalse(legacy.startsWith("{"), legacy)
        }
    }

    @Test
    fun `test_defaultOutputFile rejects unusable paths before native`() {
        LoggingFixture().use { fixture ->
            assertFailsWith<SzBadInputException> { SzLogging.setDefaultOutput(SzLogOutput.File("")) }
            assertFailsWith<SzBadInputException> { SzLogging.setDefaultOutput(SzLogOutput.File("a\u0000b.log")) }
            val error = assertFailsWith<SzBadInputException> { SzLogging.setDefaultOutput(SzLogOutput.File(fixture.unopenablePath("bad"))) }
            assertTrue(error.message.contains("bad.log"), error.message)
            assertFailsWith<SzBadInputException> { SzLogging.setDefaultOutput(SzLogOutput.File(fixture.directory.path)) }
        }
    }

    @Test
    fun `test_effectiveLogLevel follows the default level and registered callbacks`() {
        LoggingFixture().use { fixture ->
            SzLogging.setDefaultLogLevel(SzLogLevel.WARN)
            assertEquals(SzLogLevel.WARN, SzLogging.getEffectiveLogLevel())
            SzLogging.setDefaultLogLevel(SzLogLevel.OFF)
            // At most ERROR: test_leak's, test_insideCallback's and test_releasedCallbacks'
            // callbacks stay registered natively, at CRITICAL and ERROR.
            assertTrue(SzLogging.getEffectiveLogLevel() >= SzLogLevel.ERROR, SzLogging.getEffectiveLogLevel().name)

            SzLogging.registerCallback(SzLogLevel.DEBUG) { }.use {
                assertEquals(SzLogLevel.DEBUG, SzLogging.getEffectiveLogLevel(), "lowered to the callback's level")
                SzLogging.setDefaultLogLevel(SzLogLevel.ERROR)
                assertEquals(SzLogLevel.DEBUG, SzLogging.getEffectiveLogLevel(), "kept for the callback")
            }
            SzLogging.setDefaultLogLevel(SzLogLevel.ERROR)
            assertEquals(SzLogLevel.ERROR, SzLogging.getEffectiveLogLevel())
        }
    }

    @Test
    fun `test_verboseLogging delivers engine trace messages to a callback`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            SzLogging.registerCallback(SzLogLevel.TRACE, collector).use {
                SzCoreEnvironment(instanceName = "logging-verbose", verboseLogging = true).use { environment ->
                    // No repository in the settings: initialization fails, after logging.
                    assertFailsWith<SzException> { environment.getEngine() }
                }
            }
            val trace = collector.records.filter { it.level == SzLogLevel.TRACE && "Sz_init(" in it.message }
            assertEquals(1, trace.size, collector.records.toString())
            assertTrue("logging-verbose" in trace.single().message, trace.single().message)
        }
    }

    @Test
    fun `test_nativeBoundary drops invalid levels and inactive deliveries`() {
        val collector = LogCollector()
        val sink = LogSink(collector)
        sink.deliver(SzLogLevel.OFF.ordinal, "m:h", "boundary")
        sink.deliver(99, "m:h", "boundary")
        sink.deliver(-1, "m:h", "boundary")
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "boundary")
        sink.active.set(false)
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "boundary")
        assertEquals(listOf(SzLogRecord(SzLogLevel.INFO, "m:h", "boundary")), collector.records)
    }

    private companion object {
        /** The CRITICAL message of [LoggingFixture.emitCritical]. */
        const val DATABASE_FAILURE = "unable to open database file"
    }
}
