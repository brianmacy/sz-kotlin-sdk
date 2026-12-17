package io.github.brianmacy.sz

import io.github.brianmacy.sz.core.LogSink
import io.github.brianmacy.sz.core.SzCoreEnvironment
import io.github.brianmacy.sz.internal.Native
import io.github.brianmacy.sz.testsupport.SenzingRuntime
import io.github.brianmacy.sz.testsupport.TestRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [SzLogging] against the real native `libSzLogging` (no mocks).
 *
 * Logging is process-wide, so each test silences the default output on entry and restores the
 * native defaults (stderr, legacy format, ERROR) on exit.
 *
 * A deterministic native message without an engine (as in sz-rust-sdk's tests): native
 * `SzLogging_setDefaultOutput` with a file it cannot open logs `Failed to create file log sink
 * for '<path>'` at ERROR on the calling thread and keeps the previous output. The SDK rejects
 * such a path before native, so [LoggingFixture.emitError] calls the native method directly; the
 * path names each test's marker.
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

        /** Makes native log an ERROR naming [marker] on the calling thread. */
        fun emitError(marker: String) {
            assertFailsWith<SzBadInputException> {
                Native.logSetDefaultOutput(SzLogOutputType.FILE.ordinal, unopenablePath(marker))
            }
        }

        /**
         * Makes native log `Exception: unable to open database file` at CRITICAL: the session
         * cannot open a repository in a directory that does not exist, so the environment is not
         * created.
         */
        fun emitCritical() {
            val settings = SenzingRuntime.current.settings("sqlite3://na:na@${unopenablePath("db")}/G2C.db")
            assertFailsWith<SzDatabaseException> {
                SzCoreEnvironment(instanceName = "sz-logging-critical", settings = settings)
            }
        }
    }

    private fun parseJson(text: String) = Json.parseToJsonElement(text).jsonObject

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
    fun `test_logging needs no environment, before, during and after one`() {
        LoggingFixture().use { fixture ->
            assertNull(SzCoreEnvironment.getActiveInstance(), "no environment is active")
            val collector = LogCollector()
            // Registered before the environment exists, unregistered after it is destroyed.
            val registration = SzLogging.registerCallback(SzLogLevel.TRACE, collector)
            fixture.emitError("standalone-before")

            val repository = TestRepository()
            val environment = repository.makeEnvironment()
            repository.remove()
            fixture.emitError("standalone-during")
            // Registered during the environment's life, outliving it.
            val during = LogCollector()
            val duringRegistration = SzLogging.registerCallback(SzLogLevel.TRACE, during)
            environment.destroy()

            fixture.emitError("standalone-after")
            SzLogging.setDefaultLogLevel(SzLogLevel.WARN)
            assertEquals(SzLogLevel.TRACE, SzLogging.getEffectiveLogLevel(), "kept for the callbacks")
            assertTrue(registration.isRegistered && duringRegistration.isRegistered)
            duringRegistration.close()
            registration.close()
            assertEquals(SzLogLevel.WARN, SzLogging.getEffectiveLogLevel())

            for (marker in listOf("standalone-before", "standalone-during", "standalone-after")) {
                assertEquals(1, collector.matching(marker).size, "$marker: ${collector.records}")
            }
            assertEquals(1, during.matching("standalone-after").size, during.records.toString())
        }
    }

    @Test
    fun `test_registerCallback receives native messages in the bare format`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            val registration = SzLogging.registerCallback(SzLogLevel.TRACE, collector)
            fixture.emitError("register-bare")
            registration.unregister()

            val records = collector.matching("register-bare")
            assertEquals(1, records.size, collector.records.toString())
            val record = records.single()
            assertEquals(SzLogLevel.ERROR, record.level)
            assertTrue(record.module.isNotEmpty(), record.rawModule)
            // 4.5.0 appends `:threadHash` to the module; newer runtimes may not.
            assertEquals(listOf(record.module, record.threadHash).filter { it.isNotEmpty() }.joinToString(":"), record.rawModule)
            assertTrue(record.message.startsWith(SINK_FAILURE), "bare has no prefix: ${record.message}")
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
            fixture.emitError("formats")
            registrations.forEach { it.close() }

            val legacyRecord = legacy.matching("formats").single()
            assertTrue("[${legacyRecord.module}" in legacyRecord.message, legacyRecord.message)
            assertFalse(legacyRecord.message.startsWith(SINK_FAILURE), legacyRecord.message)
            val jsonRecord = jsonl.matching("formats").single()
            val json = parseJson(jsonRecord.message)
            assertEquals("error", json.getValue("severity").jsonPrimitive.content, jsonRecord.message)
            assertTrue("formats" in json.getValue("message").jsonPrimitive.content, jsonRecord.message)
            assertEquals(1, raw.matching("formats").size)
        }
    }

    @Test
    fun `test_minLevel filters lower-severity messages`() {
        LoggingFixture().use { fixture ->
            val critical = LogCollector()
            val error = LogCollector()
            SzLogging.registerCallback(SzLogLevel.CRITICAL, critical).use {
                SzLogging.registerCallback(SzLogLevel.ERROR, error).use {
                    fixture.emitError("filtered")
                }
            }
            assertEquals(1, error.matching("filtered").size)
            assertTrue(critical.matching("filtered").isEmpty())
            assertTrue(critical.records.none { it.level < SzLogLevel.CRITICAL }, critical.records.toString())
        }
    }

    @Test
    fun `test_unregister stops delivery, is idempotent and runs on close`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            val registration = SzLogging.registerCallback(SzLogLevel.TRACE, collector)
            assertTrue(registration.isRegistered)
            fixture.emitError("unregister-1")
            registration.unregister()
            assertFalse(registration.isRegistered)
            registration.unregister()
            registration.leak()
            fixture.emitError("unregister-2")
            assertEquals(1, collector.matching("unregister-1").size)
            assertTrue(collector.matching("unregister-2").isEmpty())

            // A second TRACE sink keeps native logging TRACE while the scoped one is closed.
            val released = LogCollector()
            SzLogging.registerCallback(SzLogLevel.TRACE, collector).use {
                SzLogging.registerCallback(SzLogLevel.TRACE, released).use { scoped ->
                    fixture.emitError("released-1")
                    assertTrue(scoped.isRegistered)
                }
                fixture.emitError("released-2")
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
                    if ("inside-callback" !in record.message) return@registerCallback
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
            val repository = TestRepository()
            try {
                repository.makeEnvironment().use { active ->
                    environment.set(active)
                    // Logged inside an SDK call on the active environment.
                    active.state.execute { fixture.emitError("inside-callback") }
                }
            } finally {
                repository.remove()
            }
            assertFalse(registration.isRegistered)
            registration.unregister()
            val later = LogCollector()
            SzLogging.registerCallback(SzLogLevel.ERROR, later).use { fixture.emitError("inside-callback-later") }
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
            assertEquals(1, later.matching("inside-callback-later").size)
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
                        thread(start = false) { fixture.emitError("throwing") }.apply {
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
            fixture.emitError("default-bare")
            val legacy = LogCollector()
            SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.TRACE, SzLogFormat.LEGACY), legacy)
            fixture.emitError("default-legacy")
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            fixture.emitError("default-replaced")

            val bareRecord = bare.matching("default-bare").single()
            assertTrue(bareRecord.message.startsWith(SINK_FAILURE), bareRecord.message)
            val legacyRecord = legacy.matching("default-legacy").single()
            assertTrue("[${legacyRecord.module}" in legacyRecord.message, legacyRecord.message)
            assertFalse(legacyRecord.message.startsWith(SINK_FAILURE), legacyRecord.message)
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
            fixture.emitError("file-jsonl")
            SzLogging.setDefaultOutput(SzLogOutput.Null) // flushes and closes

            val line = file.readLines().first { "file-jsonl" in it }
            assertEquals("error", parseJson(line).getValue("severity").jsonPrimitive.content, line)

            // Setting the output again truncates the file. (Senzing 4.5.0 also resets the format
            // to legacy; newer runtimes keep it, so set it.)
            SzLogging.setDefaultOutput(SzLogOutput.File(file.path))
            SzLogging.setDefaultFormat(SzLogFormat.LEGACY)
            fixture.emitError("file-legacy")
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
            // At most ERROR: test_leak's and test_insideCallback's callbacks stay registered
            // natively, at CRITICAL and ERROR.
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
    fun `test_a TRACE callback registered before creation receives the init trace`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            SzLogging.registerCallback(SzLogLevel.TRACE, collector).use {
                val repository = TestRepository()
                try {
                    SzCoreEnvironment(instanceName = "logging-trace", settings = repository.settings).close()
                } finally {
                    repository.remove()
                }
            }
            // TestRepository's own bootstrap environment logs its init too; match this one by name.
            val trace = collector.records.filter { it.level == SzLogLevel.TRACE && "SzEnvironment_init([logging-trace])" in it.message }
            assertEquals(1, trace.size, collector.records.toString())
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

        /** The start of the ERROR message of [LoggingFixture.emitError]. */
        const val SINK_FAILURE = "Failed to create file log sink"
    }
}
