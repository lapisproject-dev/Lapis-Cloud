package network.lapis.cloud.server.messaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Collections
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/** V1.9.382 -- the loop of one stream (real time, short heartbeat). */
class MessagingStreamTest :
    FunSpec({
        test("pings on every heartbeat, a signal gives exactly one changed frame, and the stream is released at the end") {
            val hub = MessagingEventHub()
            val member = Uuid.random()
            val stream = (hub.tryOpen(memberId = member, sessionTokenHash = "h") as MessagingEventHub.OpenResult.Opened).stream
            val sent = Collections.synchronizedList(mutableListOf<String>())
            runBlocking {
                val job =
                    launch {
                        runMessagingStream(
                            hub = hub,
                            stream = stream,
                            send = { sent += it },
                            stillAllowed = { true },
                            heartbeat = 60.milliseconds,
                        )
                    }
                delay(150)
                hub.notifyMembers(listOf(member))
                delay(30)
                hub.closeAll()
                job.join()
            }
            (sent.count { it == MessagingEventFrames.EVENT_PING } >= 2) shouldBe true
            sent.count { it == MessagingEventFrames.EVENT_CHANGED } shouldBe 1
            hub.totalOpen() shouldBe 0
        }

        test("a refusing stillAllowed ends the stream at the next heartbeat without a ping") {
            val hub = MessagingEventHub()
            val stream = (hub.tryOpen(memberId = Uuid.random(), sessionTokenHash = "h") as MessagingEventHub.OpenResult.Opened).stream
            val sent = Collections.synchronizedList(mutableListOf<String>())
            runBlocking {
                runMessagingStream(
                    hub = hub,
                    stream = stream,
                    send = { sent += it },
                    stillAllowed = { false },
                    heartbeat = 40.milliseconds,
                )
            }
            sent.size shouldBe 0
            hub.totalOpen() shouldBe 0
            stream.closed.isCompleted shouldBe true
        }

        test("a busy chat does not postpone the still-allowed check") {
            val hub = MessagingEventHub()
            val member = Uuid.random()
            val stream = (hub.tryOpen(memberId = member, sessionTokenHash = "h") as MessagingEventHub.OpenResult.Opened).stream
            var checks = 0
            runBlocking {
                val ticker =
                    launch {
                        repeat(30) {
                            hub.notifyMembers(listOf(member))
                            delay(10)
                        }
                    }
                runMessagingStream(hub = hub, stream = stream, send = { }, stillAllowed = { (++checks < 2) }, heartbeat = 80.milliseconds)
                ticker.cancel()
            }
            (checks >= 2) shouldBe true
        }
    })
