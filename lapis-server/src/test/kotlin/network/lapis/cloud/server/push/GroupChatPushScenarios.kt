package network.lapis.cloud.server.push

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.db.generated.PushOutboxTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.groupchat.GroupChatFixture
import network.lapis.cloud.server.groupchat.GroupChatRateLimiter
import network.lapis.cloud.server.groupchat.GroupChatStore
import network.lapis.cloud.server.groupchat.asMember
import network.lapis.cloud.server.messaging.DirectMessageBlockStore
import network.lapis.cloud.server.rpc.ServiceCaller
import network.lapis.cloud.server.rpc.withServiceCaller
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid

/**
 * V1.9.384 -- push for group chat messages, on H2 and on PostgreSQL: recipient rule, merging, switches, failure isolation, system messages,
 * leak check and the 100-member bound. No push service is contacted: the senders use [FakePushHttp].
 */
abstract class GroupChatPushScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db, checkDeadlocks = true)
        val fx = GroupChatFixture()
        val pf = PushFixture()
        val vapid = TestVapid()
        val http = FakePushHttp()

        beforeSpec { db.activate() }
        afterSpec {
            cleanUpPush(fx)
            fx.cleanUp()
            db.deactivate()
        }
        beforeTest {
            http.requests.clear()
            http.failure = null
            fx.setEnabled(true)
            pf.setPushEnabled(true)
        }
        afterTest {
            PushTrigger.sink = null
            cleanUpPush(fx)
        }

        fun poller() = PushOutboxPoller(secretBox = pf.box, webPush = null, fcm = null)

        fun outbox(memberId: Uuid): List<ResultRow> =
            transaction {
                val ids = PushDeviceTable.selectAll().where { PushDeviceTable.memberId eq memberId }.map { it[PushDeviceTable.id] }
                PushOutboxTable.selectAll().where { PushOutboxTable.deviceId inList ids }.toList()
            }

        fun clearOutbox() = transaction { PushDeviceStore.deleteAllOutboxInTx() }

        fun events(): MutableList<PushEvent> = mutableListOf()

        fun capture(into: MutableList<PushEvent>) {
            PushTrigger.sink = PushTriggerSink { into += it }
        }

        suspend fun <T> ServiceCaller.asMember(
            who: Uuid,
            action: suspend (network.lapis.cloud.server.rpc.GroupChatService) -> T,
        ): Result<T> = asMember(who = who, limiter = GroupChatRateLimiter(), action = action)

        suspend fun ServiceCaller.create(
            owner: Uuid,
            name: String = "Testgruppe",
        ): String = asMember(owner) { it.createGroup(name) }.getOrThrow().id.also { fx.groups += Uuid.parse(it) }

        suspend fun ServiceCaller.join(
            owner: Uuid,
            group: String,
            who: Uuid,
        ) {
            val invitation = asMember(owner) { it.inviteToGroup(groupId = group, inviteeId = who.toString()) }.getOrThrow()
            asMember(who) { it.acceptGroupInvitation(invitation.id) }.getOrThrow()
        }

        suspend fun ServiceCaller.send(
            who: Uuid,
            group: String,
            body: String = "hallo",
        ) = asMember(who) { it.sendGroupMessage(groupId = group, body = body) }.getOrThrow()

        /** Group of sender [a] and recipient [r] (one device); [prep] changes the situation; returns the outbox rows of [r] after a send. */
        fun delivered(prep: suspend ServiceCaller.(a: Uuid, r: Uuid, group: String) -> Unit): Int {
            val a = fx.member()
            val r = fx.member()
            pf.device(memberId = r)
            var rows = -1
            withServiceCaller {
                val group = create(a)
                join(a, group, r)
                prep(a, r, group)
                val seen = events()
                capture(seen)
                send(a, group)
                PushTrigger.sink = null
                poller().persist(seen)
                rows = outbox(r).size
            }
            return rows
        }

        test("T1 happy path: one event after the commit, one row per device of the others, none for the sender") {
            val a = fx.member()
            val b = fx.member()
            val c = fx.member()
            pf.device(memberId = a)
            pf.device(memberId = b)
            pf.device(memberId = b)
            pf.device(memberId = c)
            withServiceCaller {
                val group = create(a)
                join(a, group, b)
                join(a, group, c)
                val seen = events()
                capture(seen)
                send(a, group)
                PushTrigger.sink = null
                seen shouldContainExactly listOf(PushEvent.GroupMessage(groupId = Uuid.parse(group), senderId = a))
                poller().persist(seen)
            }
            outbox(b) shouldHaveSize 2
            outbox(c) shouldHaveSize 1
            outbox(a).shouldBeEmpty()
        }

        test("T2 merging: three messages leave one row per device") {
            val a = fx.member()
            val b = fx.member()
            pf.device(memberId = b)
            pf.device(memberId = b)
            withServiceCaller {
                val group = create(a)
                join(a, group, b)
                repeat(3) {
                    val seen = events()
                    capture(seen)
                    send(a, group, "nachricht $it")
                    PushTrigger.sink = null
                    poller().persist(seen)
                }
            }
            outbox(b) shouldHaveSize 2
        }

        test("T3 not entitled: left, removed, status, anonymized, muted, blocked the sender, dissolved") {
            delivered { _, _, _ -> } shouldBe 1
            delivered { _, r, group -> asMember(r) { it.leaveGroup(group) }.getOrThrow() } shouldBe 0
            delivered {
                a,
                r,
                group,
                ->
                asMember(a) { it.removeGroupMember(groupId = group, memberId = r.toString()) }.getOrThrow()
            } shouldBe
                0
            delivered { _, r, _ -> fx.setStatus(member = r, status = MemberStatus.WITHDRAWN) } shouldBe 0
            delivered { _, r, _ -> fx.setStatus(member = r, status = MemberStatus.REJECTED) } shouldBe 0
            delivered { _, r, _ ->
                transaction { MemberTable.update({ MemberTable.id eq r }) { it[anonymizedAt] = DbClock.nowLocalDateTime() } }
            } shouldBe 0
            delivered { _, r, group -> asMember(r) { it.setGroupMuted(groupId = group, muted = true) }.getOrThrow() } shouldBe 0
            delivered { a, r, _ ->
                transaction { DirectMessageBlockStore.block(blocker = r, blocked = a, now = DbClock.nowLocalDateTime()) }
            } shouldBe 0
            // counter-check: the block is one-way in groups, the blocker of the RECIPIENT does not silence him
            delivered { a, r, _ ->
                transaction { DirectMessageBlockStore.block(blocker = a, blocked = r, now = DbClock.nowLocalDateTime()) }
            } shouldBe 1

            val a = fx.member()
            val r = fx.member()
            pf.device(memberId = r)
            withServiceCaller {
                val group = create(a)
                join(a, group, r)
                val seen = events()
                capture(seen)
                send(a, group)
                PushTrigger.sink = null
                asMember(a) { it.dissolveGroup(group) }.getOrThrow()
                poller().persist(seen)
            }
            outbox(r).shouldBeEmpty()
        }

        test("T4 switches: push off, group chat off between commit and persist, no sink") {
            val a = fx.member()
            val r = fx.member()
            pf.device(memberId = r)
            withServiceCaller {
                val group = create(a)
                join(a, group, r)
                val seen = events()
                capture(seen)
                send(a, group)
                PushTrigger.sink = null
                pf.setPushEnabled(false)
                poller().persist(seen)
                outbox(r).shouldBeEmpty()
                pf.setPushEnabled(true)
                fx.setEnabled(false)
                poller().persist(seen)
                outbox(r).shouldBeEmpty()
                fx.setEnabled(true)
                val none = events()
                PushTrigger.sink = null
                send(a, group, "ohne sink").body shouldBe "ohne sink"
                none.shouldBeEmpty()
                poller().persist(seen)
                outbox(r) shouldHaveSize 1
            }
        }

        test("T5 failure isolation") {
            val a = fx.member()
            val r = fx.member()
            withServiceCaller {
                val group = create(a)
                join(a, group, r)
                PushTrigger.sink = PushTriggerSink { error("boom") }
                send(a, group, "trotzdem").body shouldBe "trotzdem"
                val closed = poller()
                PushTrigger.sink = closed
                closed.stop()
                send(a, group, "nach stop").body shouldBe "nach stop"
                PushTrigger.sink = null
                poller().persist(listOf(PushEvent.GroupMessage(groupId = Uuid.random(), senderId = a)))
                // rollback: no event
                val seen = events()
                capture(seen)
                shouldThrow<IllegalStateException> {
                    transaction {
                        maxAttempts = 1
                        GroupChatStore.insertText(groupId = Uuid.parse(group), senderId = a, body = "x", now = DbClock.nowLocalDateTime())
                        PushTrigger.onGroupMessageInTx(groupId = Uuid.parse(group), senderId = a)
                        error("rollback")
                    }
                }
                seen.shouldBeEmpty()
                // retry: exactly one event
                var attempts = 0
                transaction {
                    maxAttempts = 2
                    minRetryDelay = 0
                    maxRetryDelay = 0
                    PushTrigger.onGroupMessageInTx(groupId = Uuid.parse(group), senderId = a)
                    if (attempts++ == 0) throw java.sql.SQLException("transient", "40001")
                }
                attempts shouldBe 2
                seen shouldHaveSize 1
            }
        }

        test("T6 system messages, retraction and reports never push") {
            val a = fx.member()
            val b = fx.member()
            val c = fx.member()
            val d = fx.member()
            listOf(a, b, c, d).forEach { pf.device(memberId = it) }
            withServiceCaller {
                val seen = events()
                capture(seen)
                val group = create(a)
                join(a, group, b)
                join(a, group, c)
                join(a, group, d)
                seen.shouldBeEmpty()
                PushTrigger.sink = null
                val first = send(b, group, "eins").id
                val second = send(b, group, "zwei").id
                capture(seen)
                asMember(b) { it.retractOwnGroupMessage(groupId = group, messageId = first) }.getOrThrow()
                asMember(c) { it.reportGroupMessage(groupId = group, messageId = second, reason = ChatGroupReportReason.SPAM) }.getOrThrow()
                asMember(a) { it.removeGroupMember(groupId = group, memberId = d.toString()) }.getOrThrow()
                asMember(c) { it.leaveGroup(group) }.getOrThrow()
                asMember(a) { it.dissolveGroup(group) }.getOrThrow()
                seen.shouldBeEmpty()
            }
            listOf(a, b, c, d).forEach { outbox(it).shouldBeEmpty() }
        }

        test("T7 nothing of a group name, text or display name leaves: wire, logs, audit and outbox") {
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val previous = root.level
            val groupMarker = "Geheimgruppe-${Uuid.random()}"
            val textMarker = "Geheimtext-${Uuid.random()}"
            val nameMarker = "Geheimname-${Uuid.random()}"
            val secretPath = "secret-token-${Uuid.random()}"
            try {
                root.addAppender(appender)
                root.level = Level.DEBUG
                val a = fx.member(displayName = nameMarker)
                val b = fx.member()
                pf.device(memberId = b, endpoint = testEndpoint(secretPath))
                val auditBefore = transaction { AuditLogEntryTable.selectAll().map { it[AuditLogEntryTable.id] }.toSet() }
                val web =
                    PushOutboxPoller(
                        secretBox = pf.box,
                        webPush =
                            WebPushSender(
                                vapid = vapid.keys,
                                subject = "mailto:admin@example.org",
                                http = http,
                                networkCheck = ALLOWING_NETWORK_CHECK,
                            ),
                        fcm = null,
                    )
                var group = ""
                withServiceCaller {
                    group = create(a, groupMarker)
                    join(a, group, b)
                    val seen = events()
                    capture(seen)
                    send(a, group, textMarker)
                    PushTrigger.sink = null
                    web.persist(seen)
                }
                val rows = outbox(b)
                rows shouldHaveSize 1
                rows.joinToString { r -> PushOutboxTable.columns.joinToString { r[it].toString() } }.let {
                    it shouldNotContain group
                    it shouldNotContain a.toString()
                }
                kotlinx.coroutines.runBlocking { web.tick() }
                val request = http.requests.single()
                request.body.size shouldBe 0
                (request.headers.toString() + request.url).let { wire ->
                    listOf(groupMarker, textMarker, nameMarker, group, a.toString(), b.toString()).forEach { wire shouldNotContain it }
                }
                val log =
                    appender.list.toList().filter { it.loggerName.startsWith("network.lapis.cloud.server.push") }.joinToString("\n") {
                        it.formattedMessage + " " + (it.throwableProxy?.message ?: "")
                    }
                listOf(
                    groupMarker,
                    textMarker,
                    nameMarker,
                    group,
                    a.toString(),
                    b.toString(),
                    secretPath,
                ).forEach { log shouldNotContain it }
                val audit =
                    transaction {
                        AuditLogEntryTable
                            .selectAll()
                            .filter { it[AuditLogEntryTable.id] !in auditBefore }
                            .joinToString("\n") { r -> AuditLogEntryTable.columns.joinToString { r[it].toString() } }
                    }
                listOf(groupMarker, textMarker, nameMarker).forEach { audit shouldNotContain it }
            } finally {
                root.level = previous
                root.detachAppender(appender)
            }
        }

        test("T8 bound: a full group of 100 yields 99 rows from a bounded read") {
            val a = fx.member()
            val others = (1 until GroupChatRules.MAX_MEMBERS).map { fx.member() }
            others.forEach { pf.device(memberId = it) }
            val group = Uuid.random()
            fx.groups += group
            transaction {
                val now = DbClock.nowLocalDateTime()
                GroupChatStore.insertGroup(id = group, name = "Voll", createdBy = a, now = now)
                GroupChatStore.insertMembership(groupId = group, memberId = a, role = ChatGroupRole.OWNER, now = now)
                others.forEach { GroupChatStore.insertMembership(groupId = group, memberId = it, role = ChatGroupRole.MEMBER, now = now) }
            }
            val ids = transaction { GroupChatStore.pushRecipientIds(groupId = group, senderId = a) }
            ids.size shouldBeLessThanOrEqual GroupChatRules.MAX_MEMBERS
            ids shouldHaveSize 99
            poller().persist(listOf(PushEvent.GroupMessage(groupId = group, senderId = a)))
            others.sumOf { outbox(it).size } shouldBe 99
        }
    })

private fun cleanUpPush(fx: GroupChatFixture) {
    PushTrigger.sink = null
    transaction {
        val ids = fx.members.memberIds
        ids.forEach { PushDeviceStore.deleteForMemberInTx(it) }
        SessionTable.deleteWhere { SessionTable.memberId inList ids }
    }
}
