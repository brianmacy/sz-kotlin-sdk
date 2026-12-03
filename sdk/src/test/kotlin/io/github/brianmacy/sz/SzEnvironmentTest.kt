package io.github.brianmacy.sz

import io.github.brianmacy.sz.core.SzCoreEnvironment
import io.github.brianmacy.sz.core.SzCoreLogging
import io.github.brianmacy.sz.internal.SettingsTiers
import io.github.brianmacy.sz.testsupport.TestRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SzEnvironmentTest {
    /** Runs [body] with a fresh repository, removed afterwards. */
    private fun withRepository(body: (TestRepository) -> Unit) {
        val repository = TestRepository()
        try {
            body(repository)
        } finally {
            repository.remove()
        }
    }

    @Test
    fun `test_builder sets every property and normalizes blanks`() =
        withRepository { repository ->
            SzCoreEnvironment
                .newBuilder()
                .instanceName("  builder-test  ")
                .settings(repository.settings)
                .verboseLogging(false)
                .configId(repository.defaultConfigId)
                .build()
                .use { environment ->
                    assertEquals("builder-test", environment.instanceName)
                    assertEquals(repository.settings, environment.settings)
                    assertFalse(environment.verboseLogging)
                    assertEquals(repository.defaultConfigId, environment.configId)
                    assertEquals(repository.defaultConfigId, environment.getActiveConfigId())
                }

            // v5 needs a repository (and the process's runtime settings) to create an
            // environment, so the default settings are checked by the split alone.
            SzCoreEnvironment(instanceName = " ", settings = repository.settings).use { defaults ->
                assertEquals(SzCoreEnvironment.DEFAULT_INSTANCE_NAME, defaults.instanceName)
                assertFalse(defaults.verboseLogging)
                assertNull(defaults.configId)
            }
            assertEquals(SettingsTiers("{}", "{}"), SettingsTiers.split(SzCoreEnvironment.DEFAULT_SETTINGS))
            // The repository's environment fixed the process's runtime settings, which the
            // defaults (no runtime groups) differ from.
            val refused = assertFailsWith<SzConfigurationException> { SzCoreEnvironment() }
            assertEquals(9814L, refused.errorCode, refused.toString())
            assertNull(SzCoreEnvironment.getActiveInstance())
        }

    @Test
    fun `test_configId option starts the engine with that configuration`() =
        withRepository { repository ->
            val otherConfigId =
                repository.makeEnvironment().use { environment ->
                    val configManager = environment.getConfigManager()
                    val config = configManager.createConfig(repository.defaultConfigId)
                    config.registerDataSource("CONTACTS")
                    configManager.registerConfig(config.export())
                }
            SzCoreEnvironment(settings = repository.settings, configId = otherConfigId).use { environment ->
                assertEquals(otherConfigId, environment.configId)
                val engine = environment.getEngine()
                assertEquals(otherConfigId, environment.getActiveConfigId())
                // The repository's default is unchanged; only this engine uses the other one.
                assertEquals(repository.defaultConfigId, environment.getConfigManager().getDefaultConfigId())
                engine.addRecord("CONTACTS", "1", person("Ann Lee"))
                environment.getDiagnostic().getRepositoryInfo()
            }
            // An unregistered ID fails the creation (the session does not open) and leaves
            // nothing active.
            assertFailsWith<SzConfigurationException> {
                SzCoreEnvironment(settings = repository.settings, configId = 4242)
            }
            assertNull(SzCoreEnvironment.getActiveInstance())
            SzCoreEnvironment(settings = repository.settings, configId = otherConfigId).use { environment ->
                assertEquals(otherConfigId, environment.getActiveConfigId())
            }
        }

    @Test
    fun `test_only one environment may be active`() =
        withRepository { repository ->
            val first = repository.makeEnvironment()
            assertSame(first, SzCoreEnvironment.getActiveInstance())
            val error = assertFailsWith<SzException> { repository.makeEnvironment() }
            assertEquals(SzException::class, error::class)
            assertNull(error.errorCode)
            first.destroy()
            assertNull(SzCoreEnvironment.getActiveInstance())
            repository.makeEnvironment().use { second ->
                assertSame(second, SzCoreEnvironment.getActiveInstance())
            }
            assertNull(SzCoreEnvironment.getActiveInstance())
        }

    @Test
    fun `test_closing an environment destroys it`() =
        withRepository { repository ->
            val environment = repository.makeEnvironment()
            val engine = environment.use { it.getEngine() }
            assertTrue(environment.isDestroyed)
            assertNull(SzCoreEnvironment.getActiveInstance())
            assertFailsWith<SzEnvironmentDestroyedException> { engine.getStats() }
        }

    @Test
    fun `test_Java static entry points match the companion`() =
        withRepository { repository ->
            // @JvmStatic: Java calls SzCoreEnvironment.newBuilder() and getActiveInstance().
            val type = SzCoreEnvironment::class.java
            val builder = type.getMethod("newBuilder").invoke(null) as SzCoreEnvironment.Builder
            builder.settings(repository.settings).build().use { environment ->
                assertSame(environment, type.getMethod("getActiveInstance").invoke(null))
            }
            assertNull(type.getMethod("getActiveInstance").invoke(null))
        }

    @Test
    fun `test_subsystems are cached and fail after destroy`() {
        EngineFixture().use { fixture ->
            val environment = fixture.environment
            assertSame(environment.getEngine(), environment.getEngine())
            val product = environment.getProduct()
            assertSame(product, environment.getProduct())
            val configManager = environment.getConfigManager()
            assertSame(configManager, environment.getConfigManager())
            val diagnostic = environment.getDiagnostic()
            assertSame(diagnostic, environment.getDiagnostic())
            val config = configManager.createConfig()
            assertFalse(environment.isDestroyed)

            environment.destroy()
            environment.destroy()
            assertTrue(environment.isDestroyed)
            assertFailsWith<SzEnvironmentDestroyedException> { environment.getEngine() }
            assertFailsWith<SzEnvironmentDestroyedException> { environment.getProduct() }
            assertFailsWith<SzEnvironmentDestroyedException> { environment.getConfigManager() }
            assertFailsWith<SzEnvironmentDestroyedException> { environment.getDiagnostic() }
            assertFailsWith<SzEnvironmentDestroyedException> { environment.getActiveConfigId() }
            assertFailsWith<SzEnvironmentDestroyedException> { environment.reinitialize(1) }
            assertFailsWith<SzEnvironmentDestroyedException> { fixture.engine.getStats() }
            assertFailsWith<SzEnvironmentDestroyedException> { product.getVersion() }
            assertFailsWith<SzEnvironmentDestroyedException> { configManager.getDefaultConfigId() }
            assertFailsWith<SzEnvironmentDestroyedException> { diagnostic.getRepositoryInfo() }
            assertFailsWith<SzEnvironmentDestroyedException> { config.export() }
            val destroyed: Throwable = assertFailsWith<SzEnvironmentDestroyedException> { fixture.engine.primeEngine() }
            assertIs<IllegalStateException>(destroyed)
            assertFalse(SzException::class.java.isInstance(destroyed), "an SDK error, not an engine error")
        }
    }

    @Test
    fun `test_logging works before and after destroy`() =
        withRepository { repository ->
            val environment = repository.makeEnvironment()
            assertSame(SzCoreLogging, environment.getLogging())
            environment.destroy()
            val logging = environment.getLogging()
            assertSame(SzCoreLogging, logging)
            logging.setDefaultLogLevel(SzLogLevel.WARN)
            try {
                assertEquals(SzLogLevel.WARN, logging.getEffectiveLogLevel())
            } finally {
                logging.setDefaultLogLevel(SzLogLevel.ERROR)
            }
        }

    @Test
    fun `test_reinitialize switches the active configuration`() {
        EngineFixture().use { fixture ->
            val environment = fixture.environment
            val configManager = environment.getConfigManager()
            assertEquals(fixture.repository.defaultConfigId, environment.getActiveConfigId())

            val config = configManager.createConfig(fixture.repository.defaultConfigId)
            config.registerDataSource("CONTACTS")
            val newConfigId = configManager.registerConfig(config.export())
            environment.getDiagnostic()
            environment.reinitialize(newConfigId)
            assertEquals(newConfigId, environment.getActiveConfigId())
            assertEquals(newConfigId, environment.configId)
            fixture.engine.addRecord("CONTACTS", "1", person("Ann Lee"))

            // A failed reinitialize keeps the previous configuration.
            assertFailsWith<SzConfigurationException> { environment.reinitialize(4242) }
            assertEquals(newConfigId, environment.configId)
            assertEquals(newConfigId, environment.getActiveConfigId())
        }
    }

    @Test
    fun `test_reinitialize checks the ID and keeps the configuration on failure`() =
        withRepository { repository ->
            repository.makeEnvironment().use { environment ->
                assertFailsWith<SzConfigurationException> { environment.reinitialize(4242) }
                assertNull(environment.configId)
                environment.reinitialize(repository.defaultConfigId)
                assertEquals(repository.defaultConfigId, environment.configId)
                assertEquals(repository.defaultConfigId, environment.getActiveConfigId())
                environment.getDiagnostic().getRepositoryInfo()
            }
        }

    @Test
    fun `test_invalid settings fail with the engine's error`() =
        withRepository { repository ->
            // The first environment fixes the process's runtime settings.
            repository.makeEnvironment().close()
            val settings = Json.parseToJsonElement(repository.settings).jsonObject

            // A repository the session cannot open.
            val missing = repository.directory.resolve("missing/G2C.db").path
            val badRepository =
                JsonObject(
                    settings + ("SQL" to JsonObject(mapOf("CONNECTION" to JsonPrimitive("sqlite3://na:na@$missing")))),
                )
            val error = assertFailsWith<SzException> { SzCoreEnvironment(settings = badRepository.toString()) }
            assertNotNull(error.errorCode, error.toString())
            assertNull(SzCoreEnvironment.getActiveInstance())

            // Other runtime settings than the process started with (SENZ9814).
            val otherRuntime = JsonObject(settings + ("PIPELINE" to JsonObject(emptyMap())))
            val mismatch = assertFailsWith<SzConfigurationException> { SzCoreEnvironment(settings = otherRuntime.toString()) }
            assertEquals(9814L, mismatch.errorCode, mismatch.toString())
            assertNull(SzCoreEnvironment.getActiveInstance())

            // Settings that are not a JSON object never reach the engine.
            assertFailsWith<SzBadInputException> { SzCoreEnvironment(settings = "[]") }
            assertFailsWith<SzBadInputException> { SzCoreEnvironment(settings = "{") }
            repository.makeEnvironment().use { environment -> environment.getEngine().getStats() }
        }

    @Test
    fun `test_settings split into runtime and repository groups`() {
        val tiers = SettingsTiers.split("""{"PIPELINE":{"A":"1"},"sql":{"CONNECTION":"c"},"HYBRID":{},"LOGGING":{}}""")
        assertEquals("""{"PIPELINE":{"A":"1"},"LOGGING":{}}""", tiers.runtime)
        assertEquals("""{"sql":{"CONNECTION":"c"},"HYBRID":{}}""", tiers.session)
    }
}
