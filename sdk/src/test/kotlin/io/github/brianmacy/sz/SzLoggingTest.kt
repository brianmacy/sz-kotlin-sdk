package io.github.brianmacy.sz

import io.github.brianmacy.sz.core.CoreLogCapture
import io.github.brianmacy.sz.core.LogRecordBuffer
import io.github.brianmacy.sz.core.LogSink
import io.github.brianmacy.sz.core.SzCoreEnvironment
import io.github.brianmacy.sz.core.registerLogSink
import io.github.brianmacy.sz.internal.Native
import io.github.brianmacy.sz.internal.NativeLogSink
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
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import kotlin.test.fail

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
        assertEquals(listOf("STDERR", "STDOUT", "FILE", "NULL", "CALLBACK", "FILE_APPEND"), SzLogOutputType.entries.map { it.name })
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
        assertEquals(SzLogOutputType.CALLBACK, SzLogOutput.Callback.outputType)
        assertEquals(null, SzLogOutput.Callback.path)
        assertEquals(SzLogOutputType.FILE, SzLogOutput.File("/x/y.log").outputType)
        assertEquals("/x/y.log", SzLogOutput.File("/x/y.log").path)
        assertFalse(SzLogOutput.File("/x/y.log").append)
        assertEquals(SzLogOutput.File("/x/y.log", append = true), SzLogOutput.appendFile("/x/y.log"))
        assertEquals(SzLogOutputType.FILE_APPEND, SzLogOutput.appendFile("/x/y.log").outputType)
        assertEquals("/x/y.log", SzLogOutput.appendFile("/x/y.log").path)

        val record = SzLogRecord(SzLogLevel.INFO, "a:b:82eb15f5", "hello")
        assertEquals("a:b", record.module)
        assertEquals("82eb15f5", record.threadHash)
        assertEquals(SzLogRecord(SzLogLevel.INFO, "a:b:82eb15f5", "hello"), record)
        assertNull(record.timestampNs)
        assertNull(record.timestamp)
        assertNull(record.threadId)
        assertNull(record.session)
        val bare = SzLogRecord(SzLogLevel.INFO, "solo", "")
        assertEquals("solo", bare.module)
        assertEquals("", bare.threadHash)

        val stamped = SzLogRecord(SzLogLevel.INFO, "m:h", "x", 1_763_568_000_123_456_789L, 42L, "repo")
        assertEquals(Instant.ofEpochSecond(1_763_568_000L, 123_456_789L), stamped.timestamp)
        assertEquals(42L, stamped.threadId)
        assertEquals("repo", stamped.session)
        // Before the epoch: whole seconds round down, the nanoseconds stay positive.
        assertEquals(Instant.ofEpochSecond(-2L, 999_999_999L), stamped.copy(timestampNs = -1_000_000_001L).timestamp)
    }

    @Test
    fun `test_logging needs no active environment, and outlives one`() {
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
                "registerThreadLocalCallback",
                "captureThreadLogs",
                "setDefaultCallback",
                "setDefaultOutput",
                "getDefaultOutput",
                "setDefaultFormat",
                "getDefaultFormat",
                "setDefaultLogLevel",
                "getDefaultLogLevel",
                "getEffectiveLogLevel",
            )
        assertEquals(expected, functions.map { it.name }.toSet())
        for (function in functions) assertTrue(Modifier.isStatic(function.modifiers), "${function.name} is static")
        assertTrue(SzLogRegistration::class.java.getMethod("close").isDefault)
        assertTrue(SzLogCapture::class.java.getMethod("close").isDefault)
        val appendFile = SzLogOutput::class.java.getMethod("appendFile", String::class.java)
        assertTrue(Modifier.isStatic(appendFile.modifiers))
        assertEquals(SzLogOutput.File("a.log", append = true), appendFile.invoke(null, "a.log"))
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
            assertEquals(SzLogLevel.CRITICAL, registration.getLevel())
            registration.leak()
            assertTrue(registration.isRegistered)
            registration.unregister()
            assertTrue(registration.isRegistered, "a leaked registration cannot be unregistered")
            assertFailsWith<SzBadInputException> { registration.getLevel() }
            registration.close()
            fixture.emitCritical()
            armed.set(false)
            assertEquals(1, delivered.get())
        }
    }

    @Test
    fun `test_insideCallback allows sink changes and unregistration, and refuses SDK calls`() {
        LoggingFixture().use { fixture ->
            val outcomes = Collections.synchronizedList(mutableListOf<String>())
            val handle = AtomicReference<SzLogRegistration?>()
            val environment = AtomicReference<SzCoreEnvironment?>()
            val file = fixture.directory.resolve("inside/x.log")
            val nested = LogCollector()
            val nestedRegistration = AtomicReference<SzLogRegistration?>()

            fun attempt(
                name: String,
                body: () -> Any?,
            ) {
                outcomes +=
                    try {
                        "$name:${body()}"
                    } catch (e: SzException) {
                        "$name:${e::class.simpleName}:${e.message.substringBefore(' ')}"
                    }
            }
            val invocations = AtomicInteger()
            val registration =
                SzLogging.registerCallback(SzLogLevel.ERROR) { record ->
                    if ("inside-callback" !in record.message) return@registerCallback
                    invocations.incrementAndGet()
                    val own = handle.get()!!
                    attempt("register") { SzLogging.registerCallback(SzLogLevel.ERROR, nested).also(nestedRegistration::set).isRegistered }
                    attempt("output") { SzLogging.setDefaultOutput(SzLogOutput.File(file.path)).let { SzLogging.getDefaultOutput() } }
                    attempt("format") { SzLogging.setDefaultFormat(SzLogFormat.JSONL).let { SzLogging.getDefaultFormat() } }
                    attempt("level") { SzLogging.setDefaultLogLevel(SzLogLevel.WARN).let { SzLogging.getDefaultLogLevel() } }
                    attempt("defaultCallback") { SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.ERROR)) { } }
                    attempt("effective") { SzLogging.getEffectiveLogLevel() }
                    attempt("ownLevel") { own.setLevel(SzLogLevel.CRITICAL).let { own.getLevel() } }
                    attempt("sdk") { environment.get()!!.getProduct() }
                    own.unregister()
                    attempt("afterUnregister") { own.isRegistered }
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
            assertFailsWith<SzBadInputException> { registration.setLevel(SzLogLevel.ERROR) }
            assertEquals(SzLogOutput.Callback, SzLogging.getDefaultOutput(), "the default callback set inside took effect")
            assertEquals(
                listOf(
                    "register:true",
                    "output:${SzLogOutput.File(file.path)}",
                    "format:JSONL",
                    "level:WARN",
                    "defaultCallback:kotlin.Unit",
                    "effective:ERROR",
                    "ownLevel:CRITICAL",
                    "sdk:SzException:Re-entrant",
                    "afterUnregister:false",
                ),
                outcomes.toList(),
            )
            assertTrue(file.isFile, "the output set inside the callback was opened")
            fixture.emitError("inside-callback-later")
            // The registration that unregistered itself received nothing more; the one it
            // registered inside its callback did.
            assertEquals(1, invocations.get())
            assertEquals(1, nested.matching("inside-callback-later").size, nested.records.toString())
            nestedRegistration.get()!!.close()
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
            // At most CRITICAL: test_leak's callback stays registered natively at CRITICAL.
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
    fun `test_nativeBoundary drops invalid levels and inactive deliveries, and reads the present bits`() {
        val collector = LogCollector()
        val sink = LogSink(collector)
        val all = NativeLogSink.HAS_TIMESTAMP or NativeLogSink.HAS_THREAD_ID
        sink.deliver(SzLogLevel.OFF.ordinal, "m:h", "boundary", 5L, 7L, null, all)
        sink.deliver(99, "m:h", "boundary", 5L, 7L, null, all)
        sink.deliver(-1, "m:h", "boundary", 5L, 7L, null, all)
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "boundary", 5L, 7L, "repo", all)
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "none", 5L, 7L, null, 0)
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "time", 5L, 7L, null, NativeLogSink.HAS_TIMESTAMP)
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "thread", 5L, 7L, null, NativeLogSink.HAS_THREAD_ID)
        sink.active.set(false)
        sink.deliver(SzLogLevel.INFO.ordinal, "m:h", "boundary", 5L, 7L, null, all)
        assertEquals(
            listOf(
                SzLogRecord(SzLogLevel.INFO, "m:h", "boundary", 5L, 7L, "repo"),
                SzLogRecord(SzLogLevel.INFO, "m:h", "none"),
                SzLogRecord(SzLogLevel.INFO, "m:h", "time", timestampNs = 5L),
                SzLogRecord(SzLogLevel.INFO, "m:h", "thread", threadId = 7L),
            ),
            collector.records,
        )
    }

    @Test
    fun `test_records carry a UTC timestamp, the OS thread id and the session`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            val before = Instant.now()
            SzLogging.registerCallback(SzLogLevel.TRACE, collector).use {
                fixture.emitError("record-main")
                thread { fixture.emitError("record-other") }.join()
                val repository = TestRepository()
                try {
                    repository.makeEnvironment("logging-session").use { environment ->
                        environment.getEngine().addRecord("TEST", "SESSION-1", """{"NAME_FULL":"Robert Smith"}""")
                    }
                } finally {
                    repository.remove()
                }
            }
            val after = Instant.now()
            val main = collector.matching("record-main").single()
            val other = collector.matching("record-other").single()
            for (record in listOf(main, other)) {
                val timestamp = assertNotNull(record.timestamp, record.toString())
                assertTrue(!timestamp.isBefore(before.minus(SKEW)) && !timestamp.isAfter(after.plus(SKEW)), "$timestamp")
                assertNotNull(record.threadId, record.toString())
                assertNull(record.session, "the logging API's own line is process-level: $record")
            }
            assertTrue(main.threadId != other.threadId, "$main / $other")
            assertTrue(collector.records.all { it.timestampNs != null && it.threadId != null })
            val sessions = collector.records.mapNotNull { it.session }.toSet()
            // TestRepository's own bootstrap session logs too.
            assertTrue("logging-session" in sessions, "lines logged inside the session's calls: $sessions")
        }
    }

    @Test
    fun `test_registerThreadLocalCallback hears only the registering thread`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            SzLogging.registerThreadLocalCallback(SzLogCallbackOptions(SzLogLevel.ERROR, SzLogFormat.BARE), collector).use {
                assertEquals(SzLogLevel.ERROR, it.getLevel())
                fixture.emitError("tl-mine")
                thread { fixture.emitError("tl-other") }.join()
            }
            SzLogging.registerThreadLocalCallback(SzLogLevel.TRACE) { }.use {
                assertEquals(SzLogLevel.TRACE, SzLogging.getEffectiveLogLevel(), "lowered process-wide")
            }
            assertEquals(SzLogLevel.ERROR, SzLogging.getEffectiveLogLevel())
            assertEquals(1, collector.matching("tl-mine").size, collector.records.toString())
            assertTrue(collector.matching("tl-other").isEmpty(), collector.records.toString())
            val threadIds = collector.records.mapNotNull { it.threadId }.toSet()
            assertEquals(1, threadIds.size, collector.records.toString())
        }
    }

    @Test
    fun `test_captureThreadLogs collects this thread's records until finish`() {
        LoggingFixture().use { fixture ->
            val capture = SzLogging.captureThreadLogs(SzLogLevel.ERROR)
            fixture.emitError("capture-mine")
            thread { fixture.emitError("capture-other") }.join()
            val records = capture.finish()
            fixture.emitError("capture-after")
            assertEquals(
                listOf(1, 0, 0),
                listOf("capture-mine", "capture-other", "capture-after").map { m ->
                    records.count {
                        m in
                            it.message
                    }
                },
            )
            assertTrue(capture.finish().isEmpty(), "a second finish returns nothing")
            capture.close()

            SzLogging.captureThreadLogs(SzLogCallbackOptions(SzLogLevel.ERROR, SzLogFormat.JSONL)).use { scoped ->
                fixture.emitError("capture-jsonl")
                val json = parseJson(scoped.finish().single { "capture-jsonl" in it.message }.message)
                assertEquals("error", json.getValue("severity").jsonPrimitive.content)
            }
            // close() without finish ends the capture.
            val discarded = SzLogging.captureThreadLogs(SzLogLevel.ERROR)
            discarded.close()
            fixture.emitError("capture-closed")
            assertTrue(discarded.finish().isEmpty())
        }
    }

    @Test
    fun `test_registrationLevel changes in place and moves the effective level`() {
        LoggingFixture().use { fixture ->
            val collector = LogCollector()
            val registration = SzLogging.registerCallback(SzLogLevel.ERROR, collector)
            assertEquals(SzLogLevel.ERROR, registration.getLevel())
            registration.setLevel(SzLogLevel.DEBUG)
            assertEquals(SzLogLevel.DEBUG, registration.getLevel())
            assertEquals(SzLogLevel.DEBUG, SzLogging.getEffectiveLogLevel())
            registration.setLevel(SzLogLevel.CRITICAL)
            fixture.emitError("level-critical")
            registration.setLevel(SzLogLevel.ERROR)
            fixture.emitError("level-error")
            registration.unregister()
            assertTrue(collector.matching("level-critical").isEmpty(), collector.records.toString())
            assertEquals(1, collector.matching("level-error").size, collector.records.toString())
            assertFailsWith<SzBadInputException> { registration.setLevel(SzLogLevel.ERROR) }
            assertFailsWith<SzBadInputException> { registration.getLevel() }
        }
    }

    @Test
    fun `test_defaultGetters read back the setters`() {
        LoggingFixture().use { fixture ->
            assertEquals(SzLogOutput.Null, SzLogging.getDefaultOutput())
            SzLogging.setDefaultOutput(SzLogOutput.Stdout)
            assertEquals(SzLogOutput.Stdout, SzLogging.getDefaultOutput())
            SzLogging.setDefaultOutput(SzLogOutput.Stderr)
            assertEquals(SzLogOutput.Stderr, SzLogging.getDefaultOutput())
            val file = fixture.directory.resolve("getters.log").path
            SzLogging.setDefaultOutput(SzLogOutput.File(file))
            assertEquals(SzLogOutput.File(file), SzLogging.getDefaultOutput())
            SzLogging.setDefaultOutput(SzLogOutput.appendFile(file))
            assertEquals(SzLogOutput.appendFile(file), SzLogging.getDefaultOutput())
            SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.WARN, SzLogFormat.JSONL)) { }
            assertEquals(SzLogOutput.Callback, SzLogging.getDefaultOutput())
            assertEquals(SzLogLevel.WARN, SzLogging.getDefaultLogLevel(), "setDefaultCallback sets the level")
            assertEquals(SzLogFormat.JSONL, SzLogging.getDefaultFormat(), "and the format")
            val error = assertFailsWith<SzBadInputException> { SzLogging.setDefaultOutput(SzLogOutput.Callback) }
            assertTrue("Callback" in error.message, error.message)
            assertEquals(SzLogOutput.Callback, SzLogging.getDefaultOutput(), "kept")
            SzLogging.setDefaultOutput(SzLogOutput.Null)

            for (format in SzLogFormat.entries) {
                SzLogging.setDefaultFormat(format)
                assertEquals(format, SzLogging.getDefaultFormat())
            }
            for (level in SzLogLevel.entries) {
                SzLogging.setDefaultLogLevel(level)
                assertEquals(level, SzLogging.getDefaultLogLevel())
            }
        }
    }

    @Test
    fun `test_appendFile keeps the file's content, File truncates it`() {
        LoggingFixture().use { fixture ->
            val file = fixture.directory.resolve("append/sz.log").apply { parentFile.mkdirs() }
            file.writeText("previous run\n")
            SzLogging.setDefaultOutput(SzLogOutput.appendFile(file.path))
            fixture.emitError("appended")
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            val appended = file.readText()
            assertTrue(appended.startsWith("previous run\n"), appended)
            assertTrue("appended" in appended, appended)

            SzLogging.setDefaultOutput(SzLogOutput.File(file.path))
            fixture.emitError("truncated")
            SzLogging.setDefaultOutput(SzLogOutput.Null)
            val truncated = file.readText()
            assertFalse("previous run" in truncated || "appended" in truncated, truncated)
            assertTrue("truncated" in truncated, truncated)
        }
    }

    /**
     * A callback, referenced weakly by the test, that counts deliveries naming [marker] in
     * [calls] and then runs [onDelivery].
     */
    private class Probe(
        private val marker: String,
        private val calls: AtomicInteger,
        private val onDelivery: () -> Unit,
    ) : (SzLogRecord) -> Unit {
        override fun invoke(record: SzLogRecord) {
            if (marker !in record.message) return
            calls.incrementAndGet()
            onDelivery()
        }
    }

    /** Registers a [Probe], keeping only a weak reference to it. */
    private fun registerProbe(
        marker: String,
        calls: AtomicInteger,
        onDelivery: () -> Unit = {},
    ): Pair<SzLogRegistration, WeakReference<Probe>> {
        val probe = Probe(marker, calls, onDelivery)
        return SzLogging.registerCallback(SzLogLevel.ERROR, probe) to WeakReference(probe)
    }

    /** Fails unless [reference]'s object is garbage-collected. */
    private fun assertCollected(
        reference: WeakReference<*>,
        what: String,
    ) {
        repeat(100) {
            if (reference.get() == null) return
            System.gc()
            Thread.sleep(10)
        }
        fail("$what is still reachable")
    }

    @Test
    fun `test_unregister outside a callback releases the callback before it returns`() {
        LoggingFixture().use { fixture ->
            val calls = AtomicInteger()
            val (registration, probe) = registerProbe("release-outside", calls)
            fixture.emitError("release-outside")
            assertEquals(1, calls.get())
            registration.unregister()
            // The registration object is still referenced here; the callback is not.
            assertFalse(registration.isRegistered)
            assertCollected(probe, "the unregistered callback")
        }
    }

    @Test
    fun `test_unregister outside a callback waits for an invocation in flight on another thread`() {
        LoggingFixture().use { fixture ->
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val invocationDone = AtomicBoolean()
            val calls = AtomicInteger()
            val (registration, _) =
                registerProbe("wait-x", calls) {
                    entered.countDown()
                    proceed.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    invocationDone.set(true)
                }
            val x = thread { fixture.emitError("wait-x") }
            try {
                assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "the probe is in flight on X")
                val returnedAfterInvocation = AtomicReference<Boolean?>()
                val y =
                    thread {
                        registration.unregister()
                        returnedAfterInvocation.set(invocationDone.get())
                    }
                y.join(BLOCKED_MILLIS)
                assertTrue(y.isAlive, "unregister on Y waits for X's invocation")
                proceed.countDown()
                y.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                assertFalse(y.isAlive, "unregister returns once X's invocation does")
                assertEquals(true, returnedAfterInvocation.get())
            } finally {
                proceed.countDown()
                x.join()
            }
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `test_captureFinish called concurrently returns every record to one caller`() {
        LoggingFixture().use { fixture ->
            // A capture whose callback, on thread X, records "before", blocks, then records
            // "after": a finish that does not wait for X would split the two.
            val buffer = LogRecordBuffer()
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val registration =
                registerLogSink(SzLogCallbackOptions(SzLogLevel.ERROR), threadLocal = false) { record ->
                    if ("finish-race" in record.message) {
                        buffer(record.copy(message = "before"))
                        entered.countDown()
                        proceed.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        buffer(record.copy(message = "after"))
                    }
                }
            val capture = CoreLogCapture(registration, buffer)
            val x = thread { fixture.emitError("finish-race") }
            val results = Collections.synchronizedList(mutableListOf<List<String>>())
            try {
                assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "the capture is in flight on X")
                val first = thread { results += capture.finish().map { it.message } }
                // The first finish is inside its unregister, waiting for X.
                while (registration.isRegistered) Thread.sleep(1)
                val second = thread { results += capture.finish().map { it.message } }
                second.join(BLOCKED_MILLIS)
                proceed.countDown()
                for (finisher in listOf(first, second)) {
                    finisher.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                    assertFalse(finisher.isAlive)
                }
            } finally {
                proceed.countDown()
                x.join()
            }
            assertEquals(setOf(listOf("before", "after"), emptyList()), results.toSet(), results.toString())
        }
    }

    @Test
    fun `test_unregister inside its own callback releases it when the call returns`() {
        LoggingFixture().use { fixture ->
            val own = AtomicReference<SzLogRegistration?>()
            val calls = AtomicInteger()
            val (registration, probe) = registerProbe("self-unregister", calls) { own.get()!!.unregister() }
            own.set(registration)
            fixture.emitError("self-unregister")
            fixture.emitError("self-unregister")
            assertFalse(registration.isRegistered)
            assertEquals(1, calls.get(), "not called after its unregister")
            assertCollected(probe, "the callback that unregistered itself")
        }
    }

    @Test
    fun `test_defaultCallback replaced inside itself is released when the call returns`() {
        LoggingFixture().use { fixture ->
            val calls = AtomicInteger()
            val probe = setDefaultProbe("default-self", calls)
            fixture.emitError("default-self")
            fixture.emitError("default-self")
            assertEquals(1, calls.get())
            assertEquals(SzLogOutput.Null, SzLogging.getDefaultOutput())
            assertCollected(probe, "the replaced default callback")
        }
    }

    /** Sets a default callback that replaces itself with the null output on [marker]. */
    private fun setDefaultProbe(
        marker: String,
        calls: AtomicInteger,
    ): WeakReference<Probe> {
        val probe = Probe(marker, calls) { SzLogging.setDefaultOutput(SzLogOutput.Null) }
        SzLogging.setDefaultCallback(SzLogCallbackOptions(SzLogLevel.ERROR), probe)
        return WeakReference(probe)
    }

    @Test
    fun `test_unregister inside another callback releases on the thread that finishes the last call`() {
        LoggingFixture().use { fixture ->
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val calls = AtomicInteger()
            val (blocked, probe) =
                registerProbe("release-x", calls) {
                    entered.countDown()
                    proceed.await(WAIT_SECONDS, TimeUnit.SECONDS)
                }
            val unregisteredInside = AtomicBoolean()
            val remover =
                SzLogging.registerCallback(SzLogLevel.ERROR) { record ->
                    if ("release-y" in record.message) {
                        blocked.unregister() // inside a callback: returns without waiting
                        unregisteredInside.set(!blocked.isRegistered)
                    }
                }
            remover.use {
                // X: blocked inside the probe's invocation.
                val x = thread { fixture.emitError("release-x") }
                assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "the probe is in flight")
                // Y: unregisters the probe from inside another callback while X's call runs.
                val y = thread { fixture.emitError("release-y") }
                y.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                assertFalse(y.isAlive, "unregister inside a callback does not wait for X")
                assertTrue(unregisteredInside.get())
                assertTrue(x.isAlive, "X is still inside the probe")
                proceed.countDown()
                x.join()
            }
            fixture.emitError("release-x")
            assertEquals(1, calls.get(), "not called after its unregister")
            // Native released it when X's invocation returned, on X.
            assertCollected(probe, "the callback unregistered while in flight on another thread")
        }
    }

    private companion object {
        /** The CRITICAL message of [LoggingFixture.emitCritical]. */
        const val DATABASE_FAILURE = "unable to open database file"

        /** The start of the ERROR message of [LoggingFixture.emitError]. */
        const val SINK_FAILURE = "Failed to create file log sink"

        /** How long a test waits for another thread. */
        const val WAIT_SECONDS = 10L

        /** How long a thread that should stay blocked is watched. */
        const val BLOCKED_MILLIS = 300L

        /** Allowed clock difference between the JVM and native timestamps. */
        val SKEW: Duration = Duration.ofSeconds(5)
    }
}
