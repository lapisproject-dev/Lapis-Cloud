package network.lapis.cloud.server.ops

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private val logger = KotlinLogging.logger {}

/**
 * V1.9.390 -- the one rule for what a background loop may survive. A `VirtualMachineError` (OutOfMemoryError, InternalError,
 * UnknownError) means the JVM itself is in doubt: it is rethrown so the loop ends (and, for a real OOM, `-XX:+ExitOnOutOfMemoryError`
 * terminates the process so the restart policy takes over). A `StackOverflowError` is a per-call defect and stays survivable, as does
 * every other [Error] (for example `ExceptionInInitializerError`, `NoClassDefFoundError`): those are logged and the work goes on.
 */
internal fun Throwable.isFatalForBackgroundWork(): Boolean = this is VirtualMachineError && this !is StackOverflowError

/**
 * Last-resort handler for coroutines that end with an uncaught throwable. Logs only the poller name and the exception CLASS name:
 * messages and stack traces can carry personal data. It never terminates the process (a test JVM must survive); in production the
 * JVM flag does that for real out-of-memory errors.
 */
internal fun pollerExceptionHandler(name: String): CoroutineExceptionHandler =
    CoroutineExceptionHandler { _, t ->
        logger.error { "$name: background coroutine ended (${t::class.simpleName})" }
    }

/** The one way to create a background scope: supervisor job, IO dispatcher, a name for diagnostics and the handler above. */
internal fun pollerScope(name: String): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName(name) + pollerExceptionHandler(name))
