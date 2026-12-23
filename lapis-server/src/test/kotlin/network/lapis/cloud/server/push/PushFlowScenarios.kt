package network.lapis.cloud.server.push

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.db.generated.PushOutboxTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.messaging.DirectMessageBlockStore
import network.lapis.cloud.server.rpc.insertDirectMessage
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.PushDeviceLimitReachedException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * V1.9.379 -- session binding, device store, after-commit trigger and outbox delivery, on H2 and on PostgreSQL. No push service is ever
 * contacted: the senders use [FakePushHttp].
 */
abstract class PushFlowScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db, checkDeadlocks = true)
        val fx = PushFixture()
        val vapid = TestVapid()
        val http = FakePushHttp()
        var offset: Duration = Duration.ZERO
        val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime().plusPush(offset) }

        beforeSpec { db.activate() }
        afterSpec {
            fx.cleanUp()
            db.deactivate()
        }
        beforeTest {
            offset = Duration.ZERO
            http.requests.clear()
            http.status = 201
            http.failure = null
            http.onPost = {}
            fx.setPushEnabled(true)
        }
        afterTest {
            PushTrigger.sink = null
            transaction {
                fx.members.memberIds.forEach { PushDeviceStore.deleteForMemberInTx(it) }
            }
        }

        fun poller() =
            PushOutboxPoller(
                secretBox = fx.box,
                webPush =
                    WebPushSender(
                        vapid = vapid.keys,
                        subject = "mailto:admin@example.org",
                        http = http,
                        networkCheck = ALLOWING_NETWORK_CHECK,
                    ),
                fcm = null,
                clock = clock,
            )

        fun outbox(memberId: Uuid): List<ResultRow> =
            transaction {
                val ids = PushDeviceTable.selectAll().where { PushDeviceTable.memberId eq memberId }.map { it[PushDeviceTable.id] }
                PushOutboxTable.selectAll().where { PushOutboxTable.deviceId inList ids }.toList()
            }

        fun device(id: Uuid): ResultRow? = transaction { PushDeviceTable.selectAll().where { PushDeviceTable.id eq id }.singleOrNull() }

        /** Sends one committed message and runs the persister exactly as the after-commit hand-off would. */
        fun send(
            sender: Uuid,
            recipient: Uuid,
            via: PushOutboxPoller,
        ) {
            val events = mutableListOf<PushEvent>()
            PushTrigger.sink = PushTriggerSink { events += it }
            transaction { insertDirectMessage(senderId = sender, recipientId = recipient, body = "hallo") }
            PushTrigger.sink = null
            via.persist(events)
        }

        // ---- trigger -----------------------------------------------------------------------------------------------------------------

        test("the trigger hands over only after the commit, once per pair, and nothing after a rollback") {
            val a = fx.member()
            val b = fx.member()
            val batches = mutableListOf<List<PushEvent>>()
            PushTrigger.sink = PushTriggerSink { batches += it }
            transaction {
                insertDirectMessage(senderId = a, recipientId = b, body = "eins")
                insertDirectMessage(senderId = a, recipientId = b, body = "zwei")
                batches.shouldBeEmpty()
            }
            batches shouldContainExactly listOf(listOf(PushEvent.Direct(senderId = a, recipientId = b)))
            batches.clear()
            shouldThrow<IllegalStateException> {
                transaction {
                    maxAttempts = 1
                    insertDirectMessage(senderId = a, recipientId = b, body = "drei")
                    error("rollback")
                }
            }
            batches.shouldBeEmpty()
            transaction { insertDirectMessage(senderId = b, recipientId = a, body = "vier") }
            batches shouldContainExactly listOf(listOf(PushEvent.Direct(senderId = b, recipientId = a)))
        }

        test("a retried transaction hands over once") {
            val a = fx.member()
            val b = fx.member()
            val batches = mutableListOf<List<PushEvent>>()
            PushTrigger.sink = PushTriggerSink { batches += it }
            var attempts = 0
            transaction {
                maxAttempts = 2
                minRetryDelay = 0
                maxRetryDelay = 0
                insertDirectMessage(senderId = a, recipientId = b, body = "retry")
                if (attempts++ == 0) throw java.sql.SQLException("transient", "40001")
            }
            attempts shouldBe 2
            batches shouldContainExactly listOf(listOf(PushEvent.Direct(senderId = a, recipientId = b)))
        }

        test("a sink that throws leaves the message sent; without a sink nothing happens") {
            val a = fx.member()
            val b = fx.member()
            PushTrigger.sink = PushTriggerSink { error("boom") }
            transaction { insertDirectMessage(senderId = a, recipientId = b, body = "trotzdem") }.body shouldBe "trotzdem"
            PushTrigger.sink = null
            transaction { insertDirectMessage(senderId = a, recipientId = b, body = "ohne") }.body shouldBe "ohne"
        }

        test("one row per enabled device; none for switched off, blocked, inactive, anonymized or disabled") {
            val a = fx.member()
            val b = fx.member()
            val first = fx.device(memberId = b)
            fx.device(memberId = b)
            fx.device(memberId = a)
            val poller = poller()
            send(sender = a, recipient = b, via = poller)
            outbox(b) shouldHaveSize 2
            outbox(a).shouldBeEmpty()

            fun persisted(recipient: Uuid): Int {
                transaction { PushDeviceStore.deleteAllOutboxInTx() }
                poller.persist(listOf(PushEvent.Direct(senderId = a, recipientId = recipient)))
                return outbox(recipient).size
            }

            fx.setPushEnabled(false)
            persisted(b) shouldBe 0
            fx.setPushEnabled(true)

            transaction { PushDeviceTable.update({ PushDeviceTable.id eq first }) { it[disabledAt] = DbClock.nowLocalDateTime() } }
            persisted(b) shouldBe 1

            val blocker = fx.member()
            fx.device(memberId = blocker)
            transaction { DirectMessageBlockStore.block(blocker = blocker, blocked = a, now = DbClock.nowLocalDateTime()) }
            persisted(blocker) shouldBe 0
            val blockedByA = fx.member()
            fx.device(memberId = blockedByA)
            transaction { DirectMessageBlockStore.block(blocker = a, blocked = blockedByA, now = DbClock.nowLocalDateTime()) }
            persisted(blockedByA) shouldBe 0

            val left = fx.member()
            fx.device(memberId = left)
            transaction { MemberTable.update({ MemberTable.id eq left }) { it[status] = MemberStatus.WITHDRAWN } }
            persisted(left) shouldBe 0
            val anonymized = fx.member()
            fx.device(memberId = anonymized)
            transaction { MemberTable.update({ MemberTable.id eq anonymized }) { it[anonymizedAt] = DbClock.nowLocalDateTime() } }
            persisted(anonymized) shouldBe 0
        }

        // ---- delivery ----------------------------------------------------------------------------------------------------------------

        test("messages coalesce into one row, success deletes it, the next one is throttled for five minutes") {
            val a = fx.member()
            val b = fx.member()
            val id = fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            send(a, b, poller)
            outbox(b) shouldHaveSize 1
            poller.tick().claimed shouldBe 1
            http.requests shouldHaveSize 1
            outbox(b).shouldBeEmpty()
            device(id)!![PushDeviceTable.lastSuccessAt].shouldNotBeNull()

            send(a, b, poller)
            poller.tick().claimed shouldBe 0
            offset = 5.minutes + 1.seconds
            poller.tick().claimed shouldBe 1
            http.requests shouldHaveSize 2
        }

        test("a message arriving while the row is being sent re-arms it") {
            val a = fx.member()
            val b = fx.member()
            fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            http.onPost = { poller.persist(listOf(PushEvent.Direct(senderId = a, recipientId = b))) }
            poller.tick().claimed shouldBe 1
            val row = outbox(b).single()
            row[PushOutboxTable.status] shouldBe "QUEUED"
            row[PushOutboxTable.rearm] shouldBe false
            row[PushOutboxTable.attempts] shouldBe 0
            (row[PushOutboxTable.nextAttemptAt] > clock().plusPush(4.minutes)) shouldBe true
        }

        test("a permanent failure keeps a re-armed row queued and drops a plain one") {
            val a = fx.member()
            val b = fx.member()
            val id = fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            http.status = 400
            http.onPost = { poller.persist(listOf(PushEvent.Direct(senderId = a, recipientId = b))) }
            poller.tick().claimed shouldBe 1
            val row = outbox(b).single()
            row[PushOutboxTable.status] shouldBe "QUEUED"
            row[PushOutboxTable.rearm] shouldBe false
            device(id)!![PushDeviceTable.failureCount] shouldBe 1
            http.onPost = {}
            offset = 6.minutes
            poller.tick().claimed shouldBe 1
            outbox(b).shouldBeEmpty()
            device(id)!![PushDeviceTable.failureCount] shouldBe 2
        }

        test("deleting a device waits for a concurrent enqueue and then removes its outbox row (no foreign-key failure)") {
            val b = fx.member()
            val id = fx.device(memberId = b)
            val enqueued = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val enqueuer =
                kotlin.concurrent.thread {
                    transaction {
                        PushDeviceStore.enqueueForMemberInTx(memberId = b, now = DbClock.nowLocalDateTime())
                        enqueued.countDown()
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
            enqueued.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
            val deleter = kotlin.concurrent.thread { transaction { PushDeviceStore.deleteDevicesInTx(listOf(id)) } }
            Thread.sleep(300)
            release.countDown()
            enqueuer.join(15_000)
            deleter.join(15_000)
            device(id).shouldBeNull()
            outbox(b).shouldBeEmpty()
        }

        test("deleting a device waits for a finisher that wrote its outbox row first (one lock order, no deadlock)") {
            val b = fx.member()
            val id = fx.device(memberId = b)
            transaction { PushDeviceStore.enqueueForMemberInTx(memberId = b, now = DbClock.nowLocalDateTime()) }
            val wroteOutbox = java.util.concurrent.CountDownLatch(1)
            val deleterStarted = java.util.concurrent.CountDownLatch(1)
            val failure =
                java.util.concurrent.atomic
                    .AtomicReference<Throwable?>()
            val finisher =
                kotlin.concurrent.thread {
                    runCatching {
                        transaction {
                            PushOutboxTable.update({ PushOutboxTable.deviceId eq id }) { it[attempts] = 1 }
                            wroteOutbox.countDown()
                            deleterStarted.await(10, java.util.concurrent.TimeUnit.SECONDS)
                            Thread.sleep(1_500)
                            PushDeviceTable.update({ PushDeviceTable.id eq id }) { it[failureCount] = 1 }
                        }
                    }.onFailure { failure.set(it) }
                }
            wroteOutbox.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
            val deleter =
                kotlin.concurrent.thread {
                    runCatching {
                        deleterStarted.countDown()
                        transaction { PushDeviceStore.deleteDevicesInTx(listOf(id)) }
                    }.onFailure { failure.set(it) }
                }
            finisher.join(20_000)
            deleter.join(20_000)
            failure.get().shouldBeNull()
            device(id).shouldBeNull()
            outbox(b).shouldBeEmpty()
        }

        test("transient failures back off 1, 5, 30, 30 minutes; the fifth drops the row and disables the device") {
            val a = fx.member()
            val b = fx.member()
            val id = fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            http.status = 503
            var waited = Duration.ZERO
            for ((index, backoff) in listOf(1.minutes, 5.minutes, 30.minutes, 30.minutes).withIndex()) {
                poller.tick().claimed shouldBe 1
                outbox(b).single()[PushOutboxTable.attempts] shouldBe index + 1
                offset = waited + backoff - 10.seconds
                poller.tick().claimed shouldBe 0
                waited += backoff + 1.seconds
                offset = waited
            }
            poller.tick().claimed shouldBe 1
            outbox(b).shouldBeEmpty()
            device(id)!![PushDeviceTable.failureCount] shouldBe 5
            device(id)!![PushDeviceTable.disabledAt].shouldNotBeNull()
        }

        test("rows older than a day are dropped, a gone device is deleted, a permanent error only counts") {
            val a = fx.member()
            val b = fx.member()
            val id = fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            // backdated instead of moving the clock: a day later the login session would be over as well
            transaction {
                PushOutboxTable.update({ PushOutboxTable.deviceId eq id }) {
                    it[createdAt] = DbClock.nowLocalDateTime().minusPush(24.hours + 1.seconds)
                }
            }
            poller.tick().claimed shouldBe 0
            outbox(b).shouldBeEmpty()

            send(a, b, poller)
            http.status = 400
            poller.tick()
            outbox(b).shouldBeEmpty()
            device(id)!![PushDeviceTable.failureCount] shouldBe 1

            send(a, b, poller)
            http.status = 410
            poller.tick()
            device(id).shouldBeNull()
            outbox(b).shouldBeEmpty()
        }

        test("a network exception is transient and its message is never needed") {
            val a = fx.member()
            val b = fx.member()
            fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            http.failure = java.io.IOException("connect to https://fcm.googleapis.com/secret failed")
            poller.tick()
            outbox(b).single()[PushOutboxTable.attempts] shouldBe 1
        }

        test("a row stuck in SENDING is reaped") {
            val a = fx.member()
            val b = fx.member()
            fx.device(memberId = b)
            val poller = poller()
            send(a, b, poller)
            transaction { PushDeviceStore.claimInTx(now = clock(), limit = 10) } shouldHaveSize 1
            poller.tick().claimed shouldBe 0
            offset = 2.minutes + 1.seconds
            poller.tick().claimed shouldBe 1
            outbox(b).shouldBeEmpty()
        }

        test("the switch off empties the outbox; a dead session removes the device instead of sending") {
            val a = fx.member()
            val b = fx.member()
            val session = fx.sessionId(b)
            val id = fx.device(memberId = b, sessionId = session)
            val poller = poller()
            send(a, b, poller)
            fx.setPushEnabled(false)
            poller.tick().claimed shouldBe 0
            outbox(b).shouldBeEmpty()
            fx.setPushEnabled(true)

            send(a, b, poller)
            transaction { SessionTable.update({ SessionTable.id eq session }) { it[revokedAt] = DbClock.nowLocalDateTime() } }
            poller.tick()
            http.requests.shouldBeEmpty()
            device(id).shouldBeNull()
        }

        test("stale devices are purged: sixty days without a success") {
            val b = fx.member()
            val old = fx.device(memberId = b)
            val fresh = fx.device(memberId = b)
            transaction {
                val longAgo = DbClock.nowLocalDateTime().minusPush(61.days)
                PushDeviceTable.update({ PushDeviceTable.id eq old }) { it[createdAt] = longAgo }
                PushDeviceTable.update({ PushDeviceTable.id eq fresh }) {
                    it[createdAt] = longAgo
                    it[lastSuccessAt] = DbClock.nowLocalDateTime()
                }
            }
            poller().tick()
            device(old).shouldBeNull()
            device(fresh).shouldNotBeNull()
        }

        test("two concurrent ticks send every row exactly once") {
            val a = fx.member()
            val recipients = (1..12).map { fx.member() }
            recipients.forEach { fx.device(memberId = it) }
            val first = poller()
            val second = poller()
            first.persist(recipients.map { PushEvent.Direct(senderId = a, recipientId = it) })
            http.onPost = { delay(20) }
            val claimed = coroutineScope { listOf(async { first.tick() }, async { second.tick() }).awaitAll() }
            claimed.sumOf { it.claimed } shouldBe 12
            http.requests shouldHaveSize 12
            http.requests.map { it.url }.toSet() shouldHaveSize 12
        }

        test("an insert conflict does not poison the transaction") {
            val b = fx.member()
            fx.device(memberId = b)
            transaction {
                val now = DbClock.nowLocalDateTime()
                PushDeviceStore.enqueueForMemberInTx(memberId = b, now = now)
                PushDeviceStore.enqueueForMemberInTx(memberId = b, now = now)
                PushOutboxTable.selectAll().count()
            }
            outbox(b) shouldHaveSize 1
        }

        // ---- device store and session binding ----------------------------------------------------------------------------------------

        test("at most ten devices; the same endpoint refreshes, and moves to whoever registers it") {
            val a = fx.member()
            val b = fx.member()
            val session = fx.sessionId(a)
            val endpoint = testEndpoint()
            val id = fx.device(memberId = a, sessionId = session, endpoint = endpoint)
            repeat(9) { fx.device(memberId = a, sessionId = session) }
            shouldThrow<PushDeviceLimitReachedException> { fx.device(memberId = a, sessionId = session) }
            fx.deviceCount(a) shouldBe 10
            fx.device(memberId = a, sessionId = session, endpoint = endpoint) shouldBe id
            val moved = fx.device(memberId = b, endpoint = endpoint)
            moved shouldNotBe id
            fx.deviceCount(a) shouldBe 9
            fx.deviceCount(b) shouldBe 1
            val stored = device(moved)!!
            (stored[PushDeviceTable.tokenSealed].contains("fcm.googleapis.com")) shouldBe false
            fx.box.open(sealed = stored[PushDeviceTable.tokenSealed], aad = PushDeviceStore.tokenAad(moved)) shouldBe endpoint
        }

        test("a device of an ended session is not listed and does not count against the limit") {
            val a = fx.member()
            val ended = fx.sessionId(a)
            val live = fx.sessionId(a)
            repeat(10) { fx.device(memberId = a, sessionId = ended) }
            transaction {
                SessionTable.update({ SessionTable.id eq ended }) { it[expiresAt] = DbClock.nowLocalDateTime().minusPush(1.days) }
            }
            transaction { PushDeviceStore.listOwn(memberId = a, currentSessionId = live) }.shouldBeEmpty()
            transaction { PushDeviceStore.hasDevices(memberId = a) } shouldBe false
            fx.device(memberId = a, sessionId = live)
            fx.deviceCount(a) shouldBe 1
        }

        test("revoke, revokeAllForMember and purgeExpired take the devices of their sessions with them") {
            val a = fx.member()
            val logout = fx.token(a)
            val kept = fx.token(a)
            val other = fx.token(a)
            val idOf = { token: String -> SessionStore.sessionIdOf(token)!! }
            val logoutDevice = fx.device(memberId = a, sessionId = idOf(logout))
            val keptDevice = fx.device(memberId = a, sessionId = idOf(kept))
            val otherDevice = fx.device(memberId = a, sessionId = idOf(other))
            send(fx.member(), a, poller())

            SessionStore.revoke(logout)
            device(logoutDevice).shouldBeNull()
            device(otherDevice).shouldNotBeNull()

            SessionStore.revokeAllForMember(memberId = a, exceptRawToken = kept) shouldBe 1
            device(otherDevice).shouldBeNull()
            device(keptDevice).shouldNotBeNull()

            val session = idOf(kept)
            transaction {
                SessionTable.update({ SessionTable.id eq session }) { it[expiresAt] = DbClock.nowLocalDateTime().minusPush(1.days) }
            }
            SessionStore.purgeExpired()
            device(keptDevice).shouldBeNull()
        }
    })
