package io.github.brianmacy.sz.internal

import io.github.brianmacy.sz.SzBadInputException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Splits the environment's settings JSON into the two tiers of the Senzing v5 engine: the
 * runtime groups (`PIPELINE`, `LOGGING`, ...), which start the process's runtime, and the
 * repository groups, which open the environment's session.
 *
 * @property runtime The runtime settings JSON (every group not in [SESSION_GROUPS]).
 * @property session The session settings JSON (the groups in [SESSION_GROUPS]).
 */
internal data class SettingsTiers(
    val runtime: String,
    val session: String,
) {
    companion object {
        /**
         * The groups that belong to a session (a repository); every other group is a runtime
         * group. The engine's own split, as in sz-rust-sdk; group names compare case-insensitively.
         */
        val SESSION_GROUPS: Set<String> = setOf("SQL", "HYBRID", "DATA_ENCRYPTION", "ER", "LDR", "STORE")

        /** Splits [settings]; a document that is not a JSON object throws [SzBadInputException]. */
        fun split(settings: String): SettingsTiers {
            val groups =
                try {
                    Json.parseToJsonElement(settings) as? JsonObject
                } catch (e: SerializationException) {
                    throw SzBadInputException("The settings are not valid JSON: ${e.message}")
                } ?: throw SzBadInputException("The settings must be a JSON object")
            val (session, runtime) = groups.entries.partition { (group, _) -> group.uppercase() in SESSION_GROUPS }
            return SettingsTiers(
                runtime = JsonObject(runtime.associate { it.toPair() }).toString(),
                session = JsonObject(session.associate { it.toPair() }).toString(),
            )
        }
    }
}
