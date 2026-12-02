package io.github.brianmacy.sz

import io.github.brianmacy.sz.internal.Native
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * An error reported by the Senzing engine, mirroring the C# `SzException` hierarchy:
 *
 * ```
 * SzException
 * ├── SzBadInputException
 * │   ├── SzNotFoundException
 * │   └── SzUnknownDataSourceException
 * ├── SzConfigurationException
 * ├── SzReplaceConflictException
 * ├── SzRetryableException
 * │   ├── SzDatabaseConnectionLostException
 * │   ├── SzDatabaseTransientException
 * │   ├── SzRetryTimeoutExceededException
 * │   ├── SzSessionCapReachedException
 * │   ├── SzDestroyIncompleteException
 * │   └── SzCloseTimedOutException
 * ├── SzUnrecoverableException
 * │   ├── SzDatabaseException
 * │   ├── SzLicenseException
 * │   ├── SzNotInitializedException
 * │   ├── SzUnhandledException
 * │   └── SzSessionFaultedException
 * ├── SzSessionClosedException
 * └── SzCloseInCallException
 * ```
 *
 * A native error code's class is chosen at run time by the Senzing runtime itself: libSz names
 * the error category of each code (`SzError_getCategory`, for example `SzNotFoundError`), and the
 * SDK raises the exception class of that name (`SzNotFoundException`). For a category this SDK
 * has no class for, it walks the category's parents (`SzError_getCategories`) to the nearest one
 * it has, ending at [SzException]. Catch a class to catch its subclasses too:
 *
 * ```kotlin
 * try {
 *     engine.getEntity("CUSTOMERS", "1001")
 * } catch (e: SzNotFoundException) {
 *     // no such record
 * } catch (e: SzRetryableException) {
 *     // retry later
 * }
 * ```
 *
 * Two errors sit outside this tree because the SDK raises them, not the engine:
 * [SzEnvironmentDestroyedException] and [SzJsonException].
 *
 * @property errorCode The native Senzing error code (the number in `SENZnnnn`), if any.
 */
public open class SzException(
    message: String,
    public val errorCode: Long? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /** The error message (never null). */
    override val message: String get() = super.message.orEmpty()

    /** Whether retrying the operation may succeed. */
    public val isRetryable: Boolean get() = this is SzRetryableException

    /** Whether the engine cannot continue. */
    public val isUnrecoverable: Boolean get() = this is SzUnrecoverableException

    override fun toString(): String {
        val name = javaClass.simpleName
        return if (errorCode != null) "$name($errorCode): $message" else "$name: $message"
    }

    public companion object {
        /** The SDK exception class for each error category name. */
        private val factories: Map<String, (String, Long?) -> Exception> =
            mapOf<String, (String, Long?) -> Exception>(
                "SzError" to { message, code -> SzException(message, code) },
                "SzBadInputError" to ::SzBadInputException,
                "SzNotFoundError" to ::SzNotFoundException,
                "SzUnknownDataSourceError" to ::SzUnknownDataSourceException,
                "SzConfigurationError" to ::SzConfigurationException,
                "SzReplaceConflictError" to ::SzReplaceConflictException,
                "SzRetryableError" to ::SzRetryableException,
                "SzDatabaseConnectionLostError" to ::SzDatabaseConnectionLostException,
                "SzDatabaseTransientError" to ::SzDatabaseTransientException,
                "SzRetryTimeoutExceededError" to ::SzRetryTimeoutExceededException,
                "SzUnrecoverableError" to ::SzUnrecoverableException,
                "SzDatabaseError" to ::SzDatabaseException,
                "SzLicenseError" to ::SzLicenseException,
                "SzNotInitializedError" to ::SzNotInitializedException,
                "SzUnhandledError" to ::SzUnhandledException,
                "SzSessionClosedError" to ::SzSessionClosedException,
                "SzSessionCapReachedError" to ::SzSessionCapReachedException,
                "SzCloseInCallError" to ::SzCloseInCallException,
                "SzSessionFaultedError" to ::SzSessionFaultedException,
                "SzDestroyIncompleteError" to ::SzDestroyIncompleteException,
                "SzCloseTimedOutError" to ::SzCloseTimedOutException,
                "SzEnvironmentDestroyedError" to { message, _ -> SzEnvironmentDestroyedException(message) },
            )

        /** The error category names the SDK has an exception class for. */
        public val classNames: Set<String> get() = factories.keys

        /**
         * Creates the exception for an error category name. A name the SDK has no class for
         * takes the class of its nearest ancestor among the runtime's categories
         * ([categoryParents]), else a plain [SzException].
         */
        public fun create(
            className: String,
            errorCode: Long?,
            message: String,
        ): Exception = factories.getValue(knownCategory(className))(message, errorCode)

        /** The error category libSz names for a native error code (`SzError` for unknown codes). */
        public fun classNameForErrorCode(errorCode: Long): String = Native.errorCategory(errorCode)

        /**
         * Every error category of the Senzing runtime with its parent (null for the root,
         * `SzError`), as libSz lists them (`SzError_getCategories`).
         */
        public val categoryParents: Map<String, String?> by lazy { parseCategories(Native.errorCategories()) }

        /** [name], else its nearest ancestor the SDK has a class for, else `SzError`. */
        internal fun knownCategory(name: String): String {
            val seen = mutableSetOf<String>()
            var current: String? = name
            while (current != null && seen.add(current)) {
                if (current in factories) return current
                current = categoryParents[current]
            }
            return ROOT_CATEGORY
        }

        /** Parses `{"categories":[{"name":..,"parent":..}]}` into a name to parent map. */
        internal fun parseCategories(json: String): Map<String, String?> =
            Json
                .parseToJsonElement(json)
                .jsonObject
                .getValue("categories")
                .jsonArray
                .associate { entry ->
                    val category = entry.jsonObject
                    category.getValue("name").jsonPrimitive.content to category["parent"]?.jsonPrimitive?.contentOrNull
                }

        private const val ROOT_CATEGORY = "SzError"

        /** Creates the exception of the error category libSz names for a native error code. */
        public fun forErrorCode(
            errorCode: Long,
            message: String,
        ): SzException = create(classNameForErrorCode(errorCode), errorCode, message) as SzException
    }
}

/** The input was invalid (C# `SzBadInputException`). */
public open class SzBadInputException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** The requested entity or record does not exist (C# `SzNotFoundException`). */
public open class SzNotFoundException(
    message: String,
    errorCode: Long? = null,
) : SzBadInputException(message, errorCode)

/** The data source is not registered (C# `SzUnknownDataSourceException`). */
public open class SzUnknownDataSourceException(
    message: String,
    errorCode: Long? = null,
) : SzBadInputException(message, errorCode)

/** The configuration is missing or invalid (C# `SzConfigurationException`). */
public open class SzConfigurationException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** The default configuration changed concurrently (C# `SzReplaceConflictException`). */
public open class SzReplaceConflictException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** The operation may succeed if retried (C# `SzRetryableException`). */
public open class SzRetryableException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** The database connection was lost (C# `SzDatabaseConnectionLostException`). */
public open class SzDatabaseConnectionLostException(
    message: String,
    errorCode: Long? = null,
) : SzRetryableException(message, errorCode)

/** A transient database error occurred (C# `SzDatabaseTransientException`). */
public open class SzDatabaseTransientException(
    message: String,
    errorCode: Long? = null,
) : SzRetryableException(message, errorCode)

/** A retry timeout was exceeded (C# `SzRetryTimeoutExceededException`). */
public open class SzRetryTimeoutExceededException(
    message: String,
    errorCode: Long? = null,
) : SzRetryableException(message, errorCode)

/** The engine cannot continue (C# `SzUnrecoverableException`). */
public open class SzUnrecoverableException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** A non-transient database error occurred (C# `SzDatabaseException`). */
public open class SzDatabaseException(
    message: String,
    errorCode: Long? = null,
) : SzUnrecoverableException(message, errorCode)

/** The license is invalid or exceeded (C# `SzLicenseException`). */
public open class SzLicenseException(
    message: String,
    errorCode: Long? = null,
) : SzUnrecoverableException(message, errorCode)

/** The engine is not initialized (C# `SzNotInitializedException`). */
public open class SzNotInitializedException(
    message: String,
    errorCode: Long? = null,
) : SzUnrecoverableException(message, errorCode)

/** An unhandled engine error occurred (C# `SzUnhandledException`). */
public open class SzUnhandledException(
    message: String,
    errorCode: Long? = null,
) : SzUnrecoverableException(message, errorCode)

/**
 * The session is closed, closing, or was closed by the environment's destroy (SENZ9818).
 */
public open class SzSessionClosedException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** Too many sessions are open at once (SENZ9819); retry after one closes. */
public open class SzSessionCapReachedException(
    message: String,
    errorCode: Long? = null,
) : SzRetryableException(message, errorCode)

/**
 * A session close or environment destroy was made from inside a call on that session, such as a
 * log callback (SENZ9820); it completes when the outermost call returns.
 */
public open class SzCloseInCallException(
    message: String,
    errorCode: Long? = null,
) : SzException(message, errorCode)

/** The session is faulted and refuses every call until it is closed (SENZ9824). */
public open class SzSessionFaultedException(
    message: String,
    errorCode: Long? = null,
) : SzUnrecoverableException(message, errorCode)

/** The environment destroy did not finish: a call was still in flight; destroy again (SENZ9832). */
public open class SzDestroyIncompleteException(
    message: String,
    errorCode: Long? = null,
) : SzRetryableException(message, errorCode)

/** A session close timed out with a call still in flight (SENZ9833); close again. */
public open class SzCloseTimedOutException(
    message: String,
    errorCode: Long? = null,
) : SzRetryableException(message, errorCode)

/**
 * The [SzEnvironment] was used after [SzEnvironment.destroy] (C# and Java
 * `SzEnvironmentDestroyedException`). Not an engine error, so not an [SzException].
 */
public class SzEnvironmentDestroyedException(
    message: String = "The Senzing environment has already been destroyed.",
) : IllegalStateException(message)

/**
 * A value could not be encoded to, or decoded from, the JSON the engine exchanges (typed
 * records and results). Not an engine error, so not an [SzException].
 */
public class SzJsonException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
