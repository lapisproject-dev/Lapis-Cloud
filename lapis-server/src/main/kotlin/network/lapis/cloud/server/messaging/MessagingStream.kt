package network.lapis.cloud.server.messaging

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal val MESSAGING_HEARTBEAT: Duration = 25.seconds

/**
 * V1.9.382 -- the loop of one open stream; pure and testable (no Ktor). A signal sends `changed`; every [heartbeat] the loop first asks
 * [stillAllowed] (session alive, member ACTIVE, switch on) and ends if not, otherwise sends `ping`. [send] writes only
 * [MessagingEventFrames.DATA] as data. Always releases the stream.
 */
internal suspend fun runMessagingStream(
    hub: MessagingEventHub,
    stream: MessagingEventHub.Stream,
    send: suspend (event: String) -> Unit,
    stillAllowed: suspend () -> Boolean,
    heartbeat: Duration = MESSAGING_HEARTBEAT,
    preamble: suspend () -> Unit = {},
) {
    stream.started = true
    try {
        preamble()
        coroutineScope {
            // The heartbeat timer runs across signals: a busy chat must not postpone the "still allowed" check.
            var tick = async(start = CoroutineStart.UNDISPATCHED) { delay(heartbeat) }
            try {
                while (true) {
                    val outcome =
                        select<Step> {
                            stream.signals.onReceiveCatching { if (it.isClosed) Step.END else Step.SIGNAL }
                            stream.closed.onAwait { Step.END }
                            tick.onAwait { Step.TICK }
                        }
                    when (outcome) {
                        Step.END -> return@coroutineScope
                        Step.SIGNAL -> send(MessagingEventFrames.EVENT_CHANGED)
                        Step.TICK -> {
                            if (!stillAllowed()) return@coroutineScope
                            send(MessagingEventFrames.EVENT_PING)
                            tick = async(start = CoroutineStart.UNDISPATCHED) { delay(heartbeat) }
                        }
                    }
                }
            } finally {
                tick.cancel()
            }
        }
    } finally {
        hub.release(stream)
    }
}

private enum class Step { SIGNAL, TICK, END }
