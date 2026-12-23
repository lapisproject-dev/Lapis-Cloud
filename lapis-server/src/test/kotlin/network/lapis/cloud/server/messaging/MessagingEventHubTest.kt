package network.lapis.cloud.server.messaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.uuid.Uuid

private fun MessagingEventHub.open(
    member: Uuid,
    hash: String = "h-${Uuid.random()}",
): MessagingEventHub.Stream = (tryOpen(memberId = member, sessionTokenHash = hash) as MessagingEventHub.OpenResult.Opened).stream

/** V1.9.382 -- the in-process registry of the live-signal streams. */
class MessagingEventHubTest :
    FunSpec({
        test("the sixth stream of a member is refused; after a release it is possible again") {
            val hub = MessagingEventHub()
            val member = Uuid.random()
            val open = (1..5).map { hub.open(member = member) }
            hub.tryOpen(memberId = member, sessionTokenHash = "x") shouldBe MessagingEventHub.OpenResult.PerMemberLimit
            hub.totalOpen() shouldBe 5
            hub.release(open.first())
            hub.tryOpen(memberId = member, sessionTokenHash = "y").shouldBeInstanceOf<MessagingEventHub.OpenResult.Opened>()
        }

        test("the global cap refuses with GlobalLimit and gives the slot back") {
            val hub = MessagingEventHub(maxStreamsPerMember = 5, maxStreamsTotal = 2)
            hub.open(member = Uuid.random())
            hub.open(member = Uuid.random())
            hub.tryOpen(memberId = Uuid.random(), sessionTokenHash = "z") shouldBe MessagingEventHub.OpenResult.GlobalLimit
            hub.totalOpen() shouldBe 2
        }

        test("notifyMembers reaches only the named members and conflates signals") {
            val hub = MessagingEventHub()
            val a = Uuid.random()
            val b = Uuid.random()
            val sa = hub.open(member = a)
            val sb = hub.open(member = b)
            hub.notifyMembers(listOf(a))
            hub.notifyMembers(listOf(a))
            hub.notifyMembers(listOf(a))
            sa.signals.tryReceive().isSuccess shouldBe true
            sa.signals.tryReceive().isSuccess shouldBe false
            sb.signals.tryReceive().isSuccess shouldBe false
            hub.notifyMembers(listOf(Uuid.random()))
        }

        test("closeSession, closeMember (with exception) and closeAll complete the right streams") {
            val hub = MessagingEventHub()
            val a = Uuid.random()
            val b = Uuid.random()
            val a1 = hub.open(member = a, hash = "s1")
            val a2 = hub.open(member = a, hash = "s2")
            val b1 = hub.open(member = b, hash = "s3")
            hub.closeSession("s1")
            a1.closed.isCompleted shouldBe true
            a2.closed.isCompleted shouldBe false
            hub.closeMember(memberId = a, exceptSessionTokenHash = "s2")
            a2.closed.isCompleted shouldBe false
            hub.closeMember(memberId = a)
            a2.closed.isCompleted shouldBe true
            b1.closed.isCompleted shouldBe false
            hub.closeAll()
            b1.closed.isCompleted shouldBe true
        }

        test("release is idempotent and safe in parallel") {
            val hub = MessagingEventHub()
            val member = Uuid.random()
            val stream = hub.open(member = member)
            runBlocking { (1..100).map { async(kotlinx.coroutines.Dispatchers.Default) { hub.release(stream) } }.awaitAll() }
            hub.totalOpen() shouldBe 0
            hub.openCount(member) shouldBe 0
        }
    })
