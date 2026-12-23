package network.lapis.cloud.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.promise
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

class StreamDestinationsLoadStateTest {
    private fun test(block: suspend () -> Unit): Promise<Unit> = CoroutineScope(SupervisorJob()).promise { block() }

    @Test
    fun conflict_withStreamingDisabled_meansUnavailable() =
        test {
            assertEquals(StreamLoadState.UNAVAILABLE, streamDestinationsLoadState(ConflictException("x")) { false })
        }

    @Test
    fun conflict_withStreamingEnabled_isRateLimitError_withRetry() =
        test {
            assertEquals(StreamLoadState.ERROR, streamDestinationsLoadState(ConflictException("Too many requests")) { true })
        }

    @Test
    fun conflict_whenProbeFails_isTransientError() =
        test {
            assertEquals(
                StreamLoadState.ERROR,
                streamDestinationsLoadState(ConflictException("x")) { throw RuntimeException("net") },
            )
        }

    @Test
    fun everythingElse_isAnError_withoutProbing() =
        test {
            assertEquals(StreamLoadState.ERROR, streamDestinationsLoadState(ForbiddenException()) { error("must not probe") })
            assertEquals(StreamLoadState.ERROR, streamDestinationsLoadState(RuntimeException("boom")) { error("must not probe") })
        }
}
