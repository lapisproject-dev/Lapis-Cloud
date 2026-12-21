package network.lapis.cloud.server.groupchat

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.ChatGroupInvitationTable
import network.lapis.cloud.server.db.generated.ChatGroupMemberTable
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupReportTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.dsgvo.GroupChatPersonalData
import network.lapis.cloud.server.encounter.NO_PULPIT_RECORDING
import network.lapis.cloud.server.memberfinder.MemberFinderBlockStore
import network.lapis.cloud.server.messaging.DirectMessageBlockStore
import network.lapis.cloud.server.rpc.GroupChatService
import network.lapis.cloud.server.rpc.OrganizationSettingsService
import network.lapis.cloud.server.rpc.ServiceCaller
import network.lapis.cloud.server.rpc.insertDirectMessage
import network.lapis.cloud.server.rpc.withServiceCaller
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.ChatGroupMessagePageDto
import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DirectMessageRecipientUnavailableException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.GroupChatDisabledException
import network.lapis.cloud.shared.rpc.GroupChatFullException
import network.lapis.cloud.shared.rpc.GroupChatMembershipLimitException
import network.lapis.cloud.shared.rpc.GroupChatOwnedLimitException
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.toJavaDuration
import kotlin.uuid.Uuid

private fun LocalDateTime.minus(duration: Duration): LocalDateTime =
    toJavaLocalDateTime().minus(duration.toJavaDuration()).toKotlinLocalDateTime()

/**
 * V1.9.380 -- the group chat service end to end, on H2 (normal `test` task) and on a real PostgreSQL (`postgresTest`): happy path, failures, tamper
 * and no-oracle checks, member statuses, blocking, rate limits, reports, concurrency, DSGVO and retention. Creates its own rows only.
 */
abstract class GroupChatFlowScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db, checkDeadlocks = true)
        val fx = GroupChatFixture()
        val limiter = GroupChatRateLimiter()

        beforeSpec { db.activate() }
        afterSpec {
            fx.cleanUp()
            db.deactivate()
        }
        beforeTest { fx.setEnabled(true) }

        fun fresh() = GroupChatRateLimiter()

        suspend fun <T> ServiceCaller.asMember(
            who: Uuid,
            action: suspend (GroupChatService) -> T,
        ): Result<T> = asMember(who = who, limiter = limiter, action = action)

        suspend fun ServiceCaller.create(
            owner: Uuid,
            name: String = "Testgruppe",
        ): String = asMember(who = owner, limiter = fresh()) { it.createGroup(name) }.getOrThrow().id.also { fx.groups += Uuid.parse(it) }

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
            body: String,
        ) = asMember(who = who, limiter = fresh()) { it.sendGroupMessage(groupId = group, body = body) }.getOrThrow()

        suspend fun ServiceCaller.page(
            who: Uuid,
            group: String,
        ) = asMember(who) { it.listGroupMessages(groupId = group, beforeSentAt = null, beforeId = null, limit = 100) }.getOrThrow()

        fun asCall(
            who: Uuid,
            action: suspend (GroupChatService) -> Any?,
        ): Result<Any?> {
            var out: Result<Any?>? = null
            withServiceCaller { out = asMember(who = who, limiter = limiter, action = action) }
            return checkNotNull(out)
        }

        /** Runs the tasks at the same moment, each in its own call. */
        fun parallel(vararg tasks: () -> Result<Any?>): List<Result<Any?>> {
            val start = CountDownLatch(1)
            val results = arrayOfNulls<Result<Any?>>(tasks.size)
            val threads =
                tasks.mapIndexed { i, task ->
                    thread {
                        start.await()
                        results[i] = task()
                    }
                }
            start.countDown()
            threads.forEach { it.join() }
            return results.map { checkNotNull(it) }
        }

        fun everyMethod(): List<suspend (GroupChatService) -> Any?> {
            val g = Uuid.random().toString()
            val m = Uuid.random().toString()
            val u = Uuid.random().toString()
            return listOf(
                { s -> s.createGroup("Name") },
                { s -> s.listMyGroups() },
                { s -> s.getGroup(g) },
                { s -> s.listGroupMessages(groupId = g, beforeSentAt = null, beforeId = null, limit = 10) },
                { s -> s.sendGroupMessage(groupId = g, body = "x") },
                { s -> s.markGroupRead(groupId = g, upToMessageId = m) },
                { s -> s.retractOwnGroupMessage(groupId = g, messageId = m) },
                { s -> s.inviteToGroup(groupId = g, inviteeId = u) },
                { s -> s.withdrawGroupInvitation(m) },
                { s -> s.listMyGroupInvitations() },
                { s -> s.listGroupPendingInvitations(g) },
                { s -> s.acceptGroupInvitation(m) },
                { s -> s.declineGroupInvitation(m) },
                { s -> s.leaveGroup(g) },
                { s -> s.dissolveGroup(g) },
                { s -> s.setGroupMemberRole(groupId = g, memberId = u, role = ChatGroupRole.MODERATOR) },
                { s -> s.transferGroupOwnership(groupId = g, memberId = u) },
                { s -> s.removeGroupMember(groupId = g, memberId = u) },
                { s -> s.hideGroupMessage(groupId = g, messageId = m) },
                { s -> s.reportGroupMessage(groupId = g, messageId = m, reason = ChatGroupReportReason.SPAM) },
                { s -> s.listGroupReports(g) },
                { s -> s.resolveGroupReport(groupId = g, reportId = m) },
                { s -> s.listEscalatedGroupReports() },
                { s -> s.resolveEscalatedGroupReport(m) },
                { s -> s.setGroupMuted(groupId = g, muted = true) },
            )
        }

        fun groupRow(id: String) = transaction { ChatGroupTable.selectAll().where { ChatGroupTable.id eq Uuid.parse(id) }.single() }

        fun membershipRows(
            group: String,
            member: Uuid,
        ) = transaction {
            ChatGroupMemberTable
                .selectAll()
                .where { (ChatGroupMemberTable.groupId eq Uuid.parse(group)) and (ChatGroupMemberTable.memberId eq member) }
                .toList()
        }

        // ---- A. happy path ---------------------------------------------------------------------------------------------------------

        test("create, invite, accept, send, page with an unstable-looking cursor, read pointer, roles, ownership, mute, leave, dissolve") {
            val a = fx.member()
            val b = fx.member()
            withServiceCaller {
                val group = create(a)
                val summary = asMember(a) { it.listMyGroups() }.getOrThrow().single()
                summary.myRole shouldBe ChatGroupRole.OWNER
                summary.memberCount shouldBe 1
                summary.unreadCount shouldBe 0

                val invitation = asMember(a) { it.inviteToGroup(groupId = group, inviteeId = b.toString()) }.getOrThrow()
                invitation.groupName shouldBe "Testgruppe"
                asMember(b) { it.listMyGroupInvitations() }.getOrThrow().map { it.id } shouldContainExactly listOf(invitation.id)
                asMember(a) { it.listGroupPendingInvitations(group) }.getOrThrow() shouldHaveSize 1
                asMember(b) { it.acceptGroupInvitation(invitation.id) }.getOrThrow().myRole shouldBe ChatGroupRole.MEMBER
                asMember(b) { it.listMyGroupInvitations() }.getOrThrow().shouldBeEmpty()

                // four messages with the SAME instant: the cursor must stay stable (sent_at, then id)
                val same = DbClock.nowLocalDateTime()
                transaction {
                    repeat(
                        4,
                    ) { i -> GroupChatStore.insertText(groupId = Uuid.parse(group), senderId = b, body = "gleich $i", now = same) }
                }
                val seen = mutableListOf<String>()
                var beforeAt: LocalDateTime? = null
                var beforeId: String? = null
                var pages = 0
                do {
                    val p =
                        asMember(
                            a,
                        ) { it.listGroupMessages(groupId = group, beforeSentAt = beforeAt, beforeId = beforeId, limit = 2) }.getOrThrow()
                    seen += p.items.map { it.id }
                    beforeAt = p.nextBeforeSentAt
                    beforeId = p.nextBeforeId
                    pages++
                } while (beforeAt != null)
                pages shouldBe 3
                seen shouldHaveSize 6
                seen.toSet() shouldHaveSize 6
                page(a, group).items.events() shouldContainExactly listOf("JOINED", "CREATED").let { it }.filter { true }

                // unread of the owner: the four texts of b; reading the newest clears them; an older pointer never moves it back
                asMember(a) { it.listMyGroups() }.getOrThrow().single().unreadCount shouldBe 4
                val newest = page(a, group).items.first { it.kind.name == "TEXT" }
                val oldest = page(a, group).items.last { it.kind.name == "TEXT" }
                asMember(a) { it.markGroupRead(groupId = group, upToMessageId = newest.id) }.getOrThrow() shouldBe 0
                asMember(a) { it.markGroupRead(groupId = group, upToMessageId = oldest.id) }.getOrThrow() shouldBe 0
                asMember(a) { it.listMyGroups() }.getOrThrow().single().unreadCount shouldBe 0

                asMember(a) { it.setGroupMemberRole(groupId = group, memberId = b.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                asMember(b) { it.getGroup(group) }.getOrThrow().myRole shouldBe ChatGroupRole.MODERATOR
                asMember(a) { it.transferGroupOwnership(groupId = group, memberId = b.toString()) }.getOrThrow()
                asMember(a) { it.getGroup(group) }.getOrThrow().myRole shouldBe ChatGroupRole.MODERATOR
                asMember(b) { it.getGroup(group) }.getOrThrow().myRole shouldBe ChatGroupRole.OWNER
                asMember(b) { it.setGroupMuted(groupId = group, muted = true) }.getOrThrow()
                asMember(b) { it.listMyGroups() }.getOrThrow().single().muted shouldBe true
                asMember(a) { it.leaveGroup(group) }.getOrThrow()
                asMember(a) { it.getGroup(group) }.shouldBeUnavailable()
                asMember(b) { it.dissolveGroup(group) }.getOrThrow()
                asMember(b) { it.listMyGroups() }.getOrThrow().shouldBeEmpty()
                asMember(b) { it.getGroup(group) }.shouldBeUnavailable()
                groupRow(group)[ChatGroupTable.dissolvedAt] shouldNotBe null
            }
        }

        test("the owner leaving hands over to the longest-serving ACTIVE member; the last one leaving dissolves the group") {
            val a = fx.member()
            val b = fx.member()
            val c = fx.member()
            val withdrawn = fx.member()
            withServiceCaller {
                val group = create(a)
                join(a, group, b)
                join(a, group, withdrawn)
                join(a, group, c)
                fx.setStatus(member = withdrawn, status = MemberStatus.WITHDRAWN)
                // b joined first among the others and is the successor; the withdrawn member (second) would have been next
                asMember(a) { it.leaveGroup(group) }.getOrThrow()
                asMember(b) { it.getGroup(group) }.getOrThrow().myRole shouldBe ChatGroupRole.OWNER
                page(b, group).items.events().take(2) shouldBe listOf("OWNER_TRANSFERRED", "LEFT")
                asMember(b) { it.leaveGroup(group) }.getOrThrow()
                // the next in line is the withdrawn member (not ACTIVE) -> skipped, c takes over
                asMember(c) { it.getGroup(group) }.getOrThrow().myRole shouldBe ChatGroupRole.OWNER
                asMember(c) { it.leaveGroup(group) }.getOrThrow()
                // only a non-ACTIVE member is left: nobody can take over, the group is dissolved
                groupRow(group)[ChatGroupTable.dissolvedAt] shouldNotBe null
                membershipRows(group, withdrawn).single()[ChatGroupMemberTable.leftReason] shouldBe "DISSOLVED"
            }
        }

        // ---- B. failures -----------------------------------------------------------------------------------------------------------

        test("limits: eleventh owned group, hundred members including open invitations, name, text and cursor rules") {
            val owner = fx.member()
            val g = Uuid.random()
            withServiceCaller {
                repeat(GroupChatRules.MAX_OWNED_ACTIVE_GROUPS) { create(owner, "Gruppe $it") }
                asMember(who = owner, limiter = fresh()) { it.createGroup("Elfte") }.shouldFailWith<GroupChatOwnedLimitException>()

                val full = create(fx.member())
                val founder =
                    transaction { ChatGroupMemberTable.selectAll().where { ChatGroupMemberTable.groupId eq Uuid.parse(full) }.single() }
                val ownerId = founder[ChatGroupMemberTable.memberId]
                val now = DbClock.nowLocalDateTime()
                val fillers = List(GroupChatRules.MAX_MEMBERS - 2) { fx.member() }
                transaction {
                    fillers.forEach {
                        GroupChatStore.insertMembership(
                            groupId = Uuid.parse(full),
                            memberId = it,
                            role = ChatGroupRole.MEMBER,
                            now = now,
                        )
                    }
                }
                val invitee = fx.member()
                val last = fx.member()
                asMember(ownerId) { it.inviteToGroup(groupId = full, inviteeId = invitee.toString()) }.getOrThrow()
                // 99 members + 1 open invitation = 100: the next invitation is refused
                asMember(ownerId) { it.inviteToGroup(groupId = full, inviteeId = last.toString()) }.shouldFailWith<GroupChatFullException>()

                val smallOwner = fx.member()
                val own = create(smallOwner)
                listOf("", "   ", "x".repeat(101), "Tab\tName", "Zeile\nZwei").forEach { name ->
                    asMember(who = smallOwner, limiter = fresh()) { it.createGroup(name) }.shouldFailWith<ConflictException>()
                }
                asMember(who = smallOwner, limiter = fresh()) { it.createGroup("x".repeat(100)) }.getOrThrow().also {
                    fx.groups +=
                        Uuid.parse(it.id)
                }
                asMember(
                    who = smallOwner,
                    limiter = fresh(),
                ) { it.sendGroupMessage(groupId = own, body = "") }.shouldFailWith<ConflictException>()
                asMember(
                    who = smallOwner,
                    limiter = fresh(),
                ) { it.sendGroupMessage(groupId = own, body = "y".repeat(GroupChatRules.BODY_MAX + 1)) }.shouldFailWith<ConflictException>()
                asMember(who = smallOwner, limiter = fresh()) {
                    it.sendGroupMessage(groupId = own, body = "y".repeat(GroupChatRules.BODY_MAX))
                }.getOrThrow()
                asMember(smallOwner) {
                    it.listGroupMessages(groupId = own, beforeSentAt = DbClock.nowLocalDateTime(), beforeId = null, limit = 10)
                }.shouldFailWith<ConflictException>()
                asMember(smallOwner) {
                    it.listGroupMessages(groupId = own, beforeSentAt = null, beforeId = Uuid.random().toString(), limit = 10)
                }.shouldFailWith<ConflictException>()
                asMember(
                    smallOwner,
                ) {
                    it.listGroupMessages(groupId = own, beforeSentAt = DbClock.nowLocalDateTime(), beforeId = "kein-uuid", limit = 10)
                }.shouldFailWith<ConflictException>()
                g shouldNotBe null
            }
        }

        test("a person who left, was removed or whose group was dissolved can neither read, write nor report") {
            val a = fx.member()
            val b = fx.member()
            val c = fx.member()
            withServiceCaller {
                val group = create(a)
                join(a, group, b)
                join(a, group, c)
                val text = send(a, group, "Hallo").id
                asMember(b) { it.leaveGroup(group) }.getOrThrow()
                asMember(a) { it.removeGroupMember(groupId = group, memberId = c.toString()) }.getOrThrow()
                listOf(b, c).forEach { gone ->
                    asMember(gone) { it.getGroup(group) }.shouldBeUnavailable()
                    asMember(
                        gone,
                    ) { it.listGroupMessages(groupId = group, beforeSentAt = null, beforeId = null, limit = 10) }.shouldBeUnavailable()
                    asMember(who = gone, limiter = fresh()) { it.sendGroupMessage(groupId = group, body = "x") }.shouldBeUnavailable()
                    asMember(gone) { it.markGroupRead(groupId = group, upToMessageId = text) }.shouldBeUnavailable()
                    asMember(
                        gone,
                    ) {
                        it.reportGroupMessage(
                            groupId = group,
                            messageId = text,
                            reason = ChatGroupReportReason.SPAM,
                        )
                    }.shouldBeUnavailable()
                    asMember(gone) { it.listMyGroups() }.getOrThrow().shouldBeEmpty()
                }
                asMember(a) { it.dissolveGroup(group) }.getOrThrow()
                asMember(a) { it.getGroup(group) }.shouldBeUnavailable()
                asMember(a) { it.leaveGroup(group) }.shouldBeUnavailable()
                asMember(a) { it.inviteToGroup(groupId = group, inviteeId = b.toString()) }.shouldBeUnavailable()
            }
        }

        test("with the instance switch off every method is refused with GroupChatDisabledException and the data stays") {
            val a = fx.member()
            withServiceCaller {
                val real = create(a)
                fx.setEnabled(false)
                everyMethod().forEach { action ->
                    asMember(who = a, limiter = fresh(), action = action).shouldFailWith<GroupChatDisabledException>()
                }
                fx.setEnabled(true)
                asMember(a) { it.getGroup(real) }.getOrThrow().name shouldBe "Testgruppe"
            }
        }

        // ---- C. tamper and no oracle -----------------------------------------------------------------------------------------------

        test("an unknown, a malformed and a foreign group, message and invitation are answered identically") {
            val a = fx.member()
            val outsider = fx.member()
            val b = fx.member()
            withServiceCaller {
                val foreign = create(a)
                join(a, foreign, b)
                val ownGroup = create(outsider, "Eigene")
                val message = send(a, foreign, "geheim").id
                val unknownGroups = listOf(foreign, Uuid.random().toString(), "kein-uuid", "")
                val groupCalls: List<suspend (GroupChatService, String) -> Any?> =
                    listOf(
                        { s, g -> s.getGroup(g) },
                        { s, g -> s.listGroupMessages(groupId = g, beforeSentAt = null, beforeId = null, limit = 5) },
                        { s, g -> s.sendGroupMessage(groupId = g, body = "x") },
                        { s, g -> s.setGroupMuted(groupId = g, muted = true) },
                        { s, g -> s.leaveGroup(g) },
                        { s, g -> s.dissolveGroup(g) },
                        { s, g -> s.listGroupReports(g) },
                        { s, g -> s.listGroupPendingInvitations(g) },
                        { s, g -> s.inviteToGroup(groupId = g, inviteeId = b.toString()) },
                    )
                groupCalls.forEach { call ->
                    val answers =
                        unknownGroups.map { g ->
                            asMember(who = outsider, limiter = fresh()) { s -> call(s, g) }.shouldBeUnavailable().message
                        }
                    answers.toSet() shouldHaveSize 1
                    unknownGroups.filter { it.isNotEmpty() }.forEach { id -> answers.first() shouldNotContain id }
                }
                // a message of another group addressed through a group the caller IS in
                asMember(outsider) { it.markGroupRead(groupId = ownGroup, upToMessageId = message) }.shouldBeUnavailable()
                asMember(outsider) { it.hideGroupMessage(groupId = ownGroup, messageId = message) }.shouldBeUnavailable()
                asMember(outsider) { it.retractOwnGroupMessage(groupId = ownGroup, messageId = message) }.shouldBeUnavailable()
                asMember(who = outsider, limiter = fresh()) {
                    it.reportGroupMessage(groupId = ownGroup, messageId = message, reason = ChatGroupReportReason.OTHER)
                }.shouldBeUnavailable()
                // somebody else's message
                asMember(b) { it.retractOwnGroupMessage(groupId = foreign, messageId = message) }.shouldBeUnavailable()
                val unknownInvitations = listOf(Uuid.random().toString(), "kein-uuid", "")
                val invitation = asMember(a) { it.inviteToGroup(groupId = foreign, inviteeId = outsider.toString()) }.getOrThrow().id
                listOf<suspend (GroupChatService, String) -> Any?>(
                    { s, i -> s.acceptGroupInvitation(i) },
                    { s, i -> s.declineGroupInvitation(i) },
                    { s, i -> s.withdrawGroupInvitation(i) },
                ).forEach { call ->
                    // the real invitation is addressed to the OUTSIDER: for everybody else it must look like an unknown one
                    val answers =
                        (unknownInvitations + invitation).map { i ->
                            asMember(who = b, limiter = fresh()) { s -> call(s, i) }.shouldBeInvitationUnavailable().message
                        }
                    answers.toSet() shouldHaveSize 1
                }
            }
        }

        test("rights inside a group: a member cannot moderate, a moderator cannot touch moderators or the owner") {
            val owner = fx.member()
            val mod = fx.member()
            val other = fx.member()
            val plain = fx.member()
            val guest = fx.member()
            withServiceCaller {
                val group = create(owner)
                join(owner, group, mod)
                join(owner, group, other)
                join(owner, group, plain)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = mod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = other.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                val text = send(owner, group, "Text").id
                asMember(plain) { it.removeGroupMember(groupId = group, memberId = other.toString()) }.shouldFailWith<ForbiddenException>()
                asMember(plain) { it.hideGroupMessage(groupId = group, messageId = text) }.shouldFailWith<ForbiddenException>()
                asMember(who = plain, limiter = fresh()) {
                    it.inviteToGroup(groupId = group, inviteeId = guest.toString())
                }.shouldFailWith<ForbiddenException>()
                asMember(plain) { it.listGroupReports(group) }.shouldFailWith<ForbiddenException>()
                asMember(plain) { it.listGroupPendingInvitations(group) }.shouldFailWith<ForbiddenException>()
                asMember(plain) { it.dissolveGroup(group) }.shouldFailWith<ForbiddenException>()
                asMember(
                    plain,
                ) {
                    it.setGroupMemberRole(
                        groupId = group,
                        memberId = other.toString(),
                        role = ChatGroupRole.MEMBER,
                    )
                }.shouldFailWith<ForbiddenException>()
                asMember(
                    plain,
                ) { it.transferGroupOwnership(groupId = group, memberId = other.toString()) }.shouldFailWith<ForbiddenException>()
                asMember(mod) { it.removeGroupMember(groupId = group, memberId = other.toString()) }.shouldFailWith<ForbiddenException>()
                asMember(mod) { it.removeGroupMember(groupId = group, memberId = owner.toString()) }.shouldFailWith<ForbiddenException>()
                asMember(owner) { it.removeGroupMember(groupId = group, memberId = owner.toString()) }.shouldFailWith<ConflictException>()
                asMember(mod) { it.removeGroupMember(groupId = group, memberId = plain.toString()) }.getOrThrow()
                asMember(plain) { it.getGroup(group) }.shouldBeUnavailable()
                asMember(owner) { it.removeGroupMember(groupId = group, memberId = other.toString()) }.getOrThrow()
                asMember(mod) { it.hideGroupMessage(groupId = group, messageId = text) }.getOrThrow()
                page(owner, group).items.first { it.id == text }.visibility shouldBe ChatGroupMessageVisibility.MODERATED
                page(owner, group).items.first { it.id == text }.body shouldBe null
            }
        }

        test("a new or returning member sees nothing from before the current joining, not even through the read pointer") {
            val a = fx.member()
            val b = fx.member()
            withServiceCaller {
                val group = create(a)
                val old = send(a, group, "alt").id
                join(a, group, b)
                page(b, group).texts().shouldBeEmpty()
                asMember(b) { it.markGroupRead(groupId = group, upToMessageId = old) }.shouldBeUnavailable()
                asMember(who = b, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = old, reason = ChatGroupReportReason.SPAM)
                }.shouldBeUnavailable()
                send(a, group, "mitten drin")
                asMember(b) { it.leaveGroup(group) }.getOrThrow()
                send(a, group, "waehrend b weg ist")
                join(a, group, b)
                page(b, group).texts() shouldBe listOf<String?>()
                send(a, group, "danach")
                page(b, group).texts() shouldBe listOf<String?>("danach")
                membershipRows(group, b) shouldHaveSize 2
            }
        }

        // ---- D. member status ------------------------------------------------------------------------------------------------------

        test("only ACTIVE members may use any method; a member who leaves the organization loses access but keeps the row") {
            val a = fx.member()
            withServiceCaller {
                val group = create(a)
                listOf(
                    MemberStatus.FRIEND,
                    MemberStatus.GUEST,
                    MemberStatus.DONOR,
                    MemberStatus.WITHDRAWN,
                    MemberStatus.APPLICATION,
                ).forEach { status ->
                    val person = fx.member(status = status)
                    everyMethod().forEach { action ->
                        asMember(who = person, limiter = fresh(), action = action).shouldFailWith<ForbiddenException>()
                    }
                    asMember(
                        who = a,
                        limiter = fresh(),
                    ) {
                        it.inviteToGroup(
                            groupId = group,
                            inviteeId = person.toString(),
                        )
                    }.shouldFailWith<DirectMessageRecipientUnavailableException>()
                }
                val b = fx.member()
                join(a, group, b)
                fx.setStatus(member = b, status = MemberStatus.WITHDRAWN)
                asMember(b) { it.getGroup(group) }.shouldFailWith<ForbiddenException>()
                asMember(
                    b,
                ) {
                    it.listGroupMessages(
                        groupId = group,
                        beforeSentAt = null,
                        beforeId = null,
                        limit = 10,
                    )
                }.shouldFailWith<ForbiddenException>()
                membershipRows(group, b).single()[ChatGroupMemberTable.leftAt] shouldBe null
            }
        }

        // ---- E. blocking and invitation eligibility --------------------------------------------------------------------------------

        test("a blocked sender is hidden from the blocker only; invitations respect blocks, discoverability and an existing conversation") {
            val a = fx.member()
            val b = fx.member()
            val c = fx.member()
            withServiceCaller {
                val group = create(a)
                join(a, group, b)
                join(a, group, c)
                send(b, group, "von b")
                transaction { DirectMessageBlockStore.block(blocker = a, blocked = b, now = DbClock.nowLocalDateTime()) }
                val seenByA = page(a, group).items.first { it.senderId == b.toString() }
                seenByA.visibility shouldBe ChatGroupMessageVisibility.BLOCKED_BY_ME
                seenByA.body shouldBe null
                asMember(a) { it.listMyGroups() }.getOrThrow().single().unreadCount shouldBe 0
                page(b, group).items.first { it.senderId == b.toString() }.body shouldBe "von b"
                send(a, group, "von a")
                page(b, group).items.first { it.senderId == a.toString() }.body shouldBe "von a"
                asMember(b) { it.listMyGroups() }.getOrThrow().single().unreadCount shouldBe 1

                val unknown =
                    asMember(who = a, limiter = fresh()) {
                        it.inviteToGroup(groupId = group, inviteeId = Uuid.random().toString())
                    }.shouldFailWith<DirectMessageRecipientUnavailableException>()
                val x = fx.member()
                transaction { DirectMessageBlockStore.block(blocker = x, blocked = a, now = DbClock.nowLocalDateTime()) }
                asMember(
                    who = a,
                    limiter = fresh(),
                ) {
                    it.inviteToGroup(groupId = group, inviteeId = x.toString())
                }.shouldFailWith<DirectMessageRecipientUnavailableException>().message shouldBe
                    unknown.message
                val y = fx.member()
                transaction { DirectMessageBlockStore.block(blocker = a, blocked = y, now = DbClock.nowLocalDateTime()) }
                asMember(
                    who = a,
                    limiter = fresh(),
                ) {
                    it.inviteToGroup(groupId = group, inviteeId = y.toString())
                }.shouldFailWith<DirectMessageRecipientUnavailableException>().message shouldBe
                    unknown.message
                val finder = fx.member()
                transaction {
                    MemberFinderBlockStore.block(
                        blockerMemberId = finder,
                        blockedMemberId = a,
                        now = DbClock.nowLocalDateTime(),
                    )
                }
                asMember(
                    who = a,
                    limiter = fresh(),
                ) {
                    it.inviteToGroup(
                        groupId = group,
                        inviteeId = finder.toString(),
                    )
                }.shouldFailWith<DirectMessageRecipientUnavailableException>()

                val hidden = fx.member(discoverable = false)
                asMember(
                    who = a,
                    limiter = fresh(),
                ) {
                    it.inviteToGroup(
                        groupId = group,
                        inviteeId = hidden.toString(),
                    )
                }.shouldFailWith<DirectMessageRecipientUnavailableException>()
                transaction { insertDirectMessage(senderId = hidden, recipientId = a, body = "wir kennen uns") }
                asMember(who = a, limiter = fresh()) { it.inviteToGroup(groupId = group, inviteeId = hidden.toString()) }.getOrThrow()
            }
        }

        test("a block that appears between the invitation and the acceptance voids the invitation") {
            val a = fx.member()
            val b = fx.member()
            withServiceCaller {
                val group = create(a)
                val invitation = asMember(a) { it.inviteToGroup(groupId = group, inviteeId = b.toString()) }.getOrThrow()
                // the same invitation again is idempotent
                asMember(a) { it.inviteToGroup(groupId = group, inviteeId = b.toString()) }.getOrThrow().id shouldBe invitation.id
                transaction { DirectMessageBlockStore.block(blocker = b, blocked = a, now = DbClock.nowLocalDateTime()) }
                asMember(b) { it.acceptGroupInvitation(invitation.id) }.shouldBeInvitationUnavailable()
                asMember(b) { it.getGroup(group) }.shouldBeUnavailable()
            }
        }

        // ---- F. rate limits --------------------------------------------------------------------------------------------------------

        test("send, invitation, creation and report limits with an injected clock") {
            val a = fx.member()
            val b = fx.member()
            var instant = Instant.parse("2026-12-21T10:00:00Z")
            val timed = GroupChatRateLimiter(now = { instant })
            withServiceCaller {
                val group = create(a)
                repeat(30) { asMember(who = a, limiter = timed) { it.sendGroupMessage(groupId = group, body = "m$it") }.getOrThrow() }
                asMember(
                    who = a,
                    limiter = timed,
                ) { it.sendGroupMessage(groupId = group, body = "zu viel") }.shouldFailWith<RateLimitedException>()
                instant += 11.minutes
                asMember(who = a, limiter = timed) { it.sendGroupMessage(groupId = group, body = "wieder") }.getOrThrow()

                repeat(20) {
                    asMember(
                        who = a,
                        limiter = timed,
                    ) {
                        it.inviteToGroup(
                            groupId = group,
                            inviteeId = Uuid.random().toString(),
                        )
                    }.shouldFailWith<DirectMessageRecipientUnavailableException>()
                }
                asMember(who = a, limiter = timed) {
                    it.inviteToGroup(groupId = group, inviteeId = Uuid.random().toString())
                }.shouldFailWith<RateLimitedException>()

                repeat(10) {
                    asMember(who = b, limiter = timed) { it.createGroup("G$it") }.getOrThrow().also { dto ->
                        fx.groups +=
                            Uuid.parse(dto.id)
                    }
                }
                asMember(who = b, limiter = timed) { it.createGroup("G11") }.shouldFailWith<RateLimitedException>()
                instant += 2.days
                asMember(who = b, limiter = timed) { it.dissolveGroup(fx.groups.last().toString()) }.getOrThrow()
                asMember(who = b, limiter = timed) { it.createGroup("G12") }.getOrThrow().also { dto -> fx.groups += Uuid.parse(dto.id) }
            }
        }

        // ---- G. reports ------------------------------------------------------------------------------------------------------------

        test(
            "reports: moderators see them, members do not; a report against an owner or moderator reaches the board with that message only",
        ) {
            val owner = fx.member()
            val mod = fx.member()
            val x = fx.member()
            val y = fx.member()
            val board = fx.member(role = AccountRole.BOARD)
            val admin = fx.member(role = AccountRole.ADMIN)
            withServiceCaller {
                val group = create(owner, "Vertraulicher Gruppenname")
                join(owner, group, mod)
                join(owner, group, x)
                join(owner, group, y)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = mod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()

                val plain = send(y, group, "Meldung gegen Mitglied").id
                asMember(who = x, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = plain, reason = ChatGroupReportReason.SPAM)
                }.getOrThrow()
                asMember(who = x, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = plain, reason = ChatGroupReportReason.SPAM)
                }.getOrThrow()
                transaction {
                    ChatGroupReportTable
                        .selectAll()
                        .where {
                            ChatGroupReportTable.messageId eq
                                Uuid.parse(
                                    plain,
                                )
                        }.count()
                } shouldBe
                    1L
                asMember(owner) { it.listGroupReports(group) }.getOrThrow().single().body shouldBe "Meldung gegen Mitglied"
                asMember(mod) { it.listGroupReports(group) }.getOrThrow() shouldHaveSize 1
                asMember(x) { it.listGroupReports(group) }.shouldFailWith<ForbiddenException>()
                asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().shouldBeEmpty()

                val ownMessage = send(x, group, "meine").id
                asMember(
                    who = x,
                    limiter = fresh(),
                ) {
                    it.reportGroupMessage(groupId = group, messageId = ownMessage, reason = ChatGroupReportReason.SPAM)
                }.shouldFailWith<ConflictException>()
                val system = page(x, group).items.first { it.kind.name == "SYSTEM" }.id
                asMember(
                    who = x,
                    limiter = fresh(),
                ) {
                    it.reportGroupMessage(
                        groupId = group,
                        messageId = system,
                        reason = ChatGroupReportReason.SPAM,
                    )
                }.shouldFailWith<ConflictException>()

                val modMessage = send(mod, group, "Text des Moderators").id
                asMember(who = x, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = modMessage, reason = ChatGroupReportReason.HARASSMENT)
                }.getOrThrow()
                // the moderator does not see the report against himself, the owner does
                asMember(mod) { it.listGroupReports(group) }.getOrThrow().map { it.messageId } shouldContainExactly listOf(plain)
                val ownerReports = asMember(owner) { it.listGroupReports(group) }.getOrThrow()
                ownerReports shouldHaveSize 2
                ownerReports.single { it.messageId == plain }.escalated shouldBe false
                ownerReports.single { it.messageId == modMessage }.escalated shouldBe true
                val escalated = asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().single()
                escalated.body shouldBe "Text des Moderators"
                escalated.reason shouldBe ChatGroupReportReason.HARASSMENT
                escalated.toString() shouldNotContain "Vertraulicher Gruppenname"
                asMember(admin) { it.listEscalatedGroupReports() }.shouldFailWith<ForbiddenException>()
                asMember(x) { it.listEscalatedGroupReports() }.shouldFailWith<ForbiddenException>()
                asMember(x) { it.resolveEscalatedGroupReport(escalated.id) }.shouldFailWith<ForbiddenException>()
                // the board gets no access to the conversation
                asMember(board) { it.getGroup(group) }.shouldBeUnavailable()
                asMember(
                    board,
                ) { it.listGroupMessages(groupId = group, beforeSentAt = null, beforeId = null, limit = 10) }.shouldBeUnavailable()
                asMember(board) { it.resolveEscalatedGroupReport(escalated.id) }.getOrThrow()
                asMember(board) { it.resolveEscalatedGroupReport(escalated.id) }.shouldBeUnavailable()
                asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().shouldBeEmpty()

                val reportId = asMember(owner) { it.listGroupReports(group) }.getOrThrow().first { it.messageId == plain }.id
                asMember(mod) { it.resolveGroupReport(groupId = group, reportId = reportId) }.getOrThrow()
                asMember(mod) { it.resolveGroupReport(groupId = group, reportId = reportId) }.shouldBeUnavailable()
            }
        }

        test("an escalated report is closed only by the board, not by the owner or a moderator of the group") {
            val owner = fx.member()
            val mod = fx.member()
            val x = fx.member()
            val board = fx.member(role = AccountRole.BOARD)
            withServiceCaller {
                val group = create(owner)
                join(owner, group, mod)
                join(owner, group, x)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = mod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                val modText = send(mod, group, "Text des Moderators").id
                val ownerText = send(owner, group, "Text des Owners").id
                listOf(modText, ownerText).forEach { message ->
                    asMember(who = x, limiter = fresh()) {
                        it.reportGroupMessage(groupId = group, messageId = message, reason = ChatGroupReportReason.HARASSMENT)
                    }.getOrThrow()
                }
                // The owner sees the report against the moderator; neither of them may close an escalated report.
                val ownerView = asMember(owner) { it.listGroupReports(group) }.getOrThrow()
                val againstMod = ownerView.first { it.messageId == modText }.id
                asMember(owner) { it.resolveGroupReport(groupId = group, reportId = againstMod) }.shouldBeUnavailable()
                val againstOwner = asMember(mod) { it.listGroupReports(group) }.getOrThrow().first { it.messageId == ownerText }.id
                asMember(mod) { it.resolveGroupReport(groupId = group, reportId = againstOwner) }.shouldBeUnavailable()
                asMember(board) { it.listEscalatedGroupReports() }.getOrThrow() shouldHaveSize 2
                asMember(board) { it.resolveEscalatedGroupReport(againstMod) }.getOrThrow()
                asMember(board) { it.resolveEscalatedGroupReport(againstOwner) }.getOrThrow()
                asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().shouldBeEmpty()
            }
        }

        test("a board member who is the reported moderator neither sees nor closes the escalated report about their own message") {
            val owner = fx.member()
            val x = fx.member()
            val boardMod = fx.member(role = AccountRole.BOARD)
            val otherBoard = fx.member(role = AccountRole.BOARD)
            withServiceCaller {
                val group = create(owner)
                join(owner, group, boardMod)
                join(owner, group, x)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = boardMod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                val text = send(boardMod, group, "Text des Vorstands-Moderators").id
                asMember(who = x, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = text, reason = ChatGroupReportReason.HARASSMENT)
                }.getOrThrow()
                val reportId = asMember(otherBoard) { it.listEscalatedGroupReports() }.getOrThrow().single().id
                asMember(boardMod) { it.listEscalatedGroupReports() }.getOrThrow().shouldBeEmpty()
                asMember(boardMod) { it.resolveEscalatedGroupReport(reportId) }.shouldBeUnavailable()
                asMember(otherBoard) { it.listEscalatedGroupReports() }.getOrThrow() shouldHaveSize 1
                asMember(otherBoard) { it.resolveEscalatedGroupReport(reportId) }.getOrThrow()
            }
        }

        test("a moderator who joined later sees, hides and resolves nothing from before the current joining") {
            val owner = fx.member()
            val x = fx.member()
            val y = fx.member()
            val late = fx.member()
            withServiceCaller {
                val group = create(owner)
                join(owner, group, x)
                join(owner, group, y)
                val old = send(y, group, "Text vor dem Beitritt").id
                asMember(who = x, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = old, reason = ChatGroupReportReason.SPAM)
                }.getOrThrow()
                join(owner, group, late)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = late.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                val reportId = asMember(owner) { it.listGroupReports(group) }.getOrThrow().single().id
                asMember(late) { it.listGroupReports(group) }.getOrThrow().shouldBeEmpty()
                asMember(late) { it.hideGroupMessage(groupId = group, messageId = old) }.shouldBeUnavailable()
                asMember(late) { it.resolveGroupReport(groupId = group, reportId = reportId) }.shouldBeUnavailable()
                page(owner, group).items.first { it.id == old }.visibility shouldBe ChatGroupMessageVisibility.VISIBLE
                asMember(owner) { it.listGroupReports(group) }.getOrThrow() shouldHaveSize 1
            }
        }

        test("only an administrator switches the group chat; a change is audited once, an unchanged value not at all") {
            val admin = fx.member(role = AccountRole.ADMIN)
            val board = fx.member(role = AccountRole.BOARD)

            fun auditCount() =
                transaction {
                    AuditLogEntryTable
                        .selectAll()
                        .where {
                            (AuditLogEntryTable.entityType eq AuditEntityType.ORGANIZATION_SETTINGS) and
                                (AuditLogEntryTable.actorMemberId eq admin)
                        }.count()
                }

            suspend fun ServiceCaller.update(
                who: Uuid,
                enabled: Boolean,
            ) = call(caller = who) {
                OrganizationSettingsService(call = it, pulpitRecording = NO_PULPIT_RECORDING).updateGroupChatEnabled(enabled)
            }
            withServiceCaller {
                update(board, false).shouldFailWith<ForbiddenException>()
                fx.setEnabled(false)
                val start = auditCount()
                update(admin, true).getOrThrow().groupChatEnabled shouldBe true
                auditCount() shouldBe start + 1
                update(admin, true).getOrThrow().groupChatEnabled shouldBe true
                auditCount() shouldBe start + 1
                update(admin, false).getOrThrow().groupChatEnabled shouldBe false
                auditCount() shouldBe start + 2
            }
        }

        // ---- H. concurrency --------------------------------------------------------------------------------------------------------

        test("two simultaneous acceptances at 99 members: exactly one succeeds") {
            val owner = fx.member()
            val b = fx.member()
            val c = fx.member()
            lateinit var group: String
            lateinit var invitations: List<String>
            withServiceCaller {
                group = create(owner)
                val fillers = List(GroupChatRules.MAX_MEMBERS - 2) { fx.member() }
                val now = DbClock.nowLocalDateTime()
                transaction {
                    fillers.forEach {
                        GroupChatStore.insertMembership(
                            groupId = Uuid.parse(group),
                            memberId = it,
                            role = ChatGroupRole.MEMBER,
                            now = now,
                        )
                    }
                    invitations =
                        listOf(b, c).map { who ->
                            val id =
                                checkNotNull(
                                    GroupChatStore.insertPendingInvitation(
                                        groupId = Uuid.parse(group),
                                        inviterId = owner,
                                        inviteeId = who,
                                        now = now,
                                    ),
                                )
                            id.toString()
                        }
                }
            }
            val results =
                parallel(
                    { asCall(b) { it.acceptGroupInvitation(invitations[0]) } },
                    { asCall(c) { it.acceptGroupInvitation(invitations[1]) } },
                )
            results.count { it.isSuccess } shouldBe 1
            results.single { it.isFailure }.exceptionOrNull().shouldBeInstanceOf<GroupChatFullException>()
            transaction { GroupChatStore.countActiveMembers(Uuid.parse(group)) } shouldBe GroupChatRules.MAX_MEMBERS
        }

        test("the last two members leaving at the same time dissolve the group exactly once, without a deadlock") {
            val a = fx.member()
            val b = fx.member()
            lateinit var group: String
            withServiceCaller {
                group = create(a)
                join(a, group, b)
            }
            val results = parallel({ asCall(a) { it.leaveGroup(group) } }, { asCall(b) { it.leaveGroup(group) } })
            results.forEach { it.isSuccess shouldBe true }
            groupRow(group)[ChatGroupTable.dissolvedAt] shouldNotBe null
            transaction {
                AuditLogEntryTable
                    .selectAll()
                    .where {
                        (AuditLogEntryTable.entityType eq AuditEntityType.CHAT_GROUP) and
                            (AuditLogEntryTable.entityId eq Uuid.parse(group)) and (AuditLogEntryTable.action eq AuditAction.VOID)
                    }.count()
            } shouldBe 1L
        }

        test("a member whose status changes while a send is in flight is refused after the status change commits") {
            val a = fx.member()
            val b = fx.member()
            lateinit var group: String
            withServiceCaller {
                group = create(a)
                join(a, group, b)
            }
            val results =
                parallel(
                    {
                        transaction {
                            MemberTable.selectAll().where { MemberTable.id eq b }.forUpdate()
                            MemberTable.update({ MemberTable.id eq b }) { it[status] = MemberStatus.WITHDRAWN }
                            Thread.sleep(400)
                        }
                        Result.success(Unit)
                    },
                    {
                        Thread.sleep(100)
                        asCall(b) { it.sendGroupMessage(groupId = group, body = "zu spaet") }
                    },
                )
            results[1].exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            transaction { ChatGroupMessageTable.selectAll().where { ChatGroupMessageTable.senderId eq b }.count() } shouldBe 0L
        }

        // ---- V1.9.381: reports freeze the message ------------------------------------------------------------------------------------

        suspend fun ServiceCaller.report(
            who: Uuid,
            group: String,
            message: String,
        ) = asMember(who = who, limiter = fresh()) {
            it.reportGroupMessage(groupId = group, messageId = message, reason = ChatGroupReportReason.SPAM)
        }

        fun asCallReport(
            who: Uuid,
            group: String,
            message: String,
        ): Result<Any?> {
            var out: Result<Any?>? = null
            withServiceCaller {
                out =
                    asMember(who = who, limiter = fresh()) {
                        it.reportGroupMessage(groupId = group, messageId = message, reason = ChatGroupReportReason.SPAM)
                    }
            }
            return checkNotNull(out)
        }

        fun visibilityOf(
            page: ChatGroupMessagePageDto,
            id: String,
        ) = page.items.first { it.id == id }.visibility

        fun openReports(message: String) =
            transaction {
                ChatGroupReportTable
                    .selectAll()
                    .where { (ChatGroupReportTable.messageId eq Uuid.parse(message)) and ChatGroupReportTable.resolvedAt.isNull() }
                    .count()
            }

        test("a reported message cannot be retracted; the refusal is identical to any unavailable one; resolving lifts the freeze") {
            val owner = fx.member()
            val sender = fx.member()
            val x = fx.member()
            withServiceCaller {
                val group = create(owner)
                join(owner, group, sender)
                join(owner, group, x)
                val text = send(sender, group, "gemeldet").id
                report(x, group, text).getOrThrow()
                val frozen = asMember(sender) { it.retractOwnGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                val unknown =
                    asMember(
                        sender,
                    ) { it.retractOwnGroupMessage(groupId = group, messageId = Uuid.random().toString()) }.shouldBeUnavailable()
                val foreignGroup = create(owner, "andere")
                val foreign =
                    asMember(sender) { it.retractOwnGroupMessage(groupId = foreignGroup, messageId = text) }.shouldBeUnavailable()
                frozen.message shouldBe unknown.message
                frozen.message shouldBe foreign.message
                frozen::class shouldBe unknown::class
                visibilityOf(page(sender, group), text) shouldBe ChatGroupMessageVisibility.VISIBLE
                val reportId = asMember(owner) { it.listGroupReports(group) }.getOrThrow().single().id
                asMember(owner) { it.resolveGroupReport(groupId = group, reportId = reportId) }.getOrThrow()
                asMember(sender) { it.retractOwnGroupMessage(groupId = group, messageId = text) }.getOrThrow()
                visibilityOf(page(sender, group), text) shouldBe ChatGroupMessageVisibility.RETRACTED
            }
        }

        test("with two reporters the message stays frozen until the LAST open report is resolved") {
            val owner = fx.member()
            val sender = fx.member()
            val x = fx.member()
            val y = fx.member()
            withServiceCaller {
                val group = create(owner)
                listOf(sender, x, y).forEach { join(owner, group, it) }
                val text = send(sender, group, "doppelt gemeldet").id
                report(x, group, text).getOrThrow()
                report(y, group, text).getOrThrow()
                val reports = asMember(owner) { it.listGroupReports(group) }.getOrThrow()
                reports shouldHaveSize 2
                asMember(owner) { it.resolveGroupReport(groupId = group, reportId = reports[0].id) }.getOrThrow()
                asMember(sender) { it.retractOwnGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                asMember(owner) { it.resolveGroupReport(groupId = group, reportId = reports[1].id) }.getOrThrow()
                asMember(sender) { it.retractOwnGroupMessage(groupId = group, messageId = text) }.getOrThrow()
            }
        }

        test("moderation may hide an ordinarily reported message of somebody else; the report stays open") {
            val owner = fx.member()
            val mod = fx.member()
            val sender = fx.member()
            val x = fx.member()
            withServiceCaller {
                val group = create(owner)
                listOf(mod, sender, x).forEach { join(owner, group, it) }
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = mod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                val first = send(sender, group, "eins").id
                val second = send(sender, group, "zwei").id
                report(x, group, first).getOrThrow()
                report(x, group, second).getOrThrow()
                asMember(owner) { it.hideGroupMessage(groupId = group, messageId = first) }.getOrThrow()
                asMember(mod) { it.hideGroupMessage(groupId = group, messageId = second) }.getOrThrow()
                visibilityOf(page(x, group), first) shouldBe ChatGroupMessageVisibility.MODERATED
                visibilityOf(page(x, group), second) shouldBe ChatGroupMessageVisibility.MODERATED
                asMember(owner) { it.listGroupReports(group) }.getOrThrow().map { it.messageId }.toSet() shouldBe setOf(first, second)
            }
        }

        test("an escalated report freezes the message for owner, moderators and the sender; only the board lifts it") {
            val owner = fx.member()
            val mod = fx.member()
            val otherMod = fx.member()
            val x = fx.member()
            val board = fx.member(role = AccountRole.BOARD)
            withServiceCaller {
                val group = create(owner)
                listOf(mod, otherMod, x).forEach { join(owner, group, it) }
                listOf(mod, otherMod).forEach {
                    asMember(
                        owner,
                    ) { s -> s.setGroupMemberRole(groupId = group, memberId = it.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                }
                val text = send(mod, group, "Moderator gemeldet").id
                report(x, group, text).getOrThrow()
                asMember(owner) { it.hideGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                asMember(otherMod) { it.hideGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                asMember(mod) { it.hideGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                asMember(mod) { it.retractOwnGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                visibilityOf(page(x, group), text) shouldBe ChatGroupMessageVisibility.VISIBLE
                val reportId = asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().single().id
                asMember(board) { it.resolveEscalatedGroupReport(reportId) }.getOrThrow()
                asMember(owner) { it.hideGroupMessage(groupId = group, messageId = text) }.getOrThrow()
                visibilityOf(page(x, group), text) shouldBe ChatGroupMessageVisibility.MODERATED

                // variant: after the board decision the sender may retract
                val second = send(mod, group, "zweiter").id
                report(x, group, second).getOrThrow()
                asMember(mod) { it.retractOwnGroupMessage(groupId = group, messageId = second) }.shouldBeUnavailable()
                val secondReport = asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().single().id
                asMember(board) { it.resolveEscalatedGroupReport(secondReport) }.getOrThrow()
                asMember(mod) { it.retractOwnGroupMessage(groupId = group, messageId = second) }.getOrThrow()
            }
        }

        test("a member reported before becoming a moderator cannot hide the own reported message") {
            val owner = fx.member()
            val sender = fx.member()
            val x = fx.member()
            withServiceCaller {
                val group = create(owner)
                join(owner, group, sender)
                join(owner, group, x)
                val text = send(sender, group, "vor der Befoerderung").id
                report(x, group, text).getOrThrow()
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = sender.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
                asMember(sender) { it.hideGroupMessage(groupId = group, messageId = text) }.shouldBeUnavailable()
                visibilityOf(page(x, group), text) shouldBe ChatGroupMessageVisibility.VISIBLE
            }
        }

        test("a plain member hiding still gets Forbidden; unknown and foreign messages stay unavailable") {
            val owner = fx.member()
            val sender = fx.member()
            val x = fx.member()
            withServiceCaller {
                val group = create(owner)
                join(owner, group, sender)
                join(owner, group, x)
                val text = send(sender, group, "normal").id
                report(x, group, text).getOrThrow()
                asMember(x) { it.hideGroupMessage(groupId = group, messageId = text) }.shouldFailWith<ForbiddenException>()
                asMember(owner) { it.hideGroupMessage(groupId = group, messageId = Uuid.random().toString()) }.shouldBeUnavailable()
                val other = create(owner, "fremd")
                asMember(owner) { it.hideGroupMessage(groupId = other, messageId = text) }.shouldBeUnavailable()
            }
        }

        /** A loser of a race is always refused as unavailable; on H2 (1 s lock timeout) a lock timeout is tolerated, never on PostgreSQL. */
        fun Result<Any?>.isUnavailable() = exceptionOrNull() is GroupChatUnavailableException

        test("race: retraction against a report -- exactly one wins, never both") {
            val owner = fx.member()
            val sender = fx.member()
            val x = fx.member()
            lateinit var group: String
            withServiceCaller {
                group = create(owner)
                join(owner, group, sender)
                join(owner, group, x)
            }
            repeat(10) { i ->
                lateinit var text: String
                withServiceCaller { text = send(sender, group, "rennen $i").id }
                val results =
                    parallel(
                        { asCall(sender) { it.retractOwnGroupMessage(groupId = group, messageId = text) } },
                        { asCallReport(x, group, text) },
                    )
                results.count { it.isSuccess } shouldBe 1
                results.single { it.isFailure }.isUnavailable() shouldBe true
                var visibility: ChatGroupMessageVisibility? = null
                withServiceCaller { visibility = visibilityOf(page(owner, group), text) }
                if (results[0].isSuccess) {
                    visibility shouldBe ChatGroupMessageVisibility.RETRACTED
                    openReports(text) shouldBe 0L
                } else {
                    visibility shouldBe ChatGroupMessageVisibility.VISIBLE
                    openReports(text) shouldBe 1L
                }
            }
        }

        test("race: hiding by the owner against a report of a moderator message -- exactly one wins, never both") {
            val owner = fx.member()
            val mod = fx.member()
            val x = fx.member()
            lateinit var group: String
            withServiceCaller {
                group = create(owner)
                join(owner, group, mod)
                join(owner, group, x)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = mod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
            }
            repeat(10) { i ->
                lateinit var text: String
                withServiceCaller { text = send(mod, group, "rennen $i").id }
                val results =
                    parallel(
                        { asCall(owner) { it.hideGroupMessage(groupId = group, messageId = text) } },
                        { asCallReport(x, group, text) },
                    )
                results.count { it.isSuccess } shouldBe 1
                results.single { it.isFailure }.isUnavailable() shouldBe true
                var visibility: ChatGroupMessageVisibility? = null
                withServiceCaller { visibility = visibilityOf(page(owner, group), text) }
                if (results[0].isSuccess) {
                    visibility shouldBe ChatGroupMessageVisibility.MODERATED
                    openReports(text) shouldBe 0L
                } else {
                    visibility shouldBe ChatGroupMessageVisibility.VISIBLE
                    openReports(text) shouldBe 1L
                }
            }
        }

        test(
            "race: the board resolves while the sender retracts -- only Unavailable as an error, report resolved, a later retraction works",
        ) {
            val owner = fx.member()
            val mod = fx.member()
            val x = fx.member()
            val board = fx.member(role = AccountRole.BOARD)
            lateinit var group: String
            withServiceCaller {
                group = create(owner)
                join(owner, group, mod)
                join(owner, group, x)
                asMember(
                    owner,
                ) { it.setGroupMemberRole(groupId = group, memberId = mod.toString(), role = ChatGroupRole.MODERATOR) }.getOrThrow()
            }
            repeat(5) { i ->
                lateinit var text: String
                lateinit var reportId: String
                withServiceCaller {
                    text = send(mod, group, "board $i").id
                    report(x, group, text).getOrThrow()
                    reportId = asMember(board) { it.listEscalatedGroupReports() }.getOrThrow().first { it.body == "board $i" }.id
                }
                val results =
                    parallel(
                        { asCall(board) { it.resolveEscalatedGroupReport(reportId) } },
                        { asCall(mod) { it.retractOwnGroupMessage(groupId = group, messageId = text) } },
                    )
                results[0].isSuccess shouldBe true
                results[1].let { it.isSuccess || it.isUnavailable() } shouldBe true
                openReports(text) shouldBe 0L
                if (results[1].isFailure) {
                    withServiceCaller { asMember(mod) { it.retractOwnGroupMessage(groupId = group, messageId = text) }.getOrThrow() }
                }
                var visibility: ChatGroupMessageVisibility? = null
                withServiceCaller { visibility = visibilityOf(page(owner, group), text) }
                visibility shouldBe ChatGroupMessageVisibility.RETRACTED
            }
        }

        fun fixtureMemberships(
            who: Uuid,
            count: Int,
        ): List<Uuid> {
            val groups = List(count) { Uuid.random() }
            val now = DbClock.nowLocalDateTime()
            transaction {
                groups.forEach { id ->
                    GroupChatStore.insertGroup(id = id, name = "Fixture", createdBy = who, now = now)
                    GroupChatStore.insertMembership(groupId = id, memberId = who, role = ChatGroupRole.MEMBER, now = now)
                }
            }
            fx.groups += groups
            return groups
        }

        test("membership limit: accept and create are refused at 200, the invitation stays pending, a dissolved group does not count") {
            val owner = fx.member()
            val full = fx.member()
            withServiceCaller {
                val group = create(owner)
                val invitation = asMember(owner) { it.inviteToGroup(groupId = group, inviteeId = full.toString()) }.getOrThrow()
                val groups = fixtureMemberships(full, GroupChatRules.MAX_ACTIVE_MEMBERSHIPS)
                // inviting is not refused (no oracle on the number of memberships)
                asMember(owner) { it.listGroupPendingInvitations(group) }.getOrThrow() shouldHaveSize 1
                asMember(full) { it.acceptGroupInvitation(invitation.id) }.shouldFailWith<GroupChatMembershipLimitException>()
                asMember(full) { it.listMyGroupInvitations() }.getOrThrow().map { it.id } shouldContainExactly listOf(invitation.id)
                asMember(who = full, limiter = fresh()) { it.createGroup("Zu viel") }.shouldFailWith<GroupChatMembershipLimitException>()
                asMember(full) { it.listMyGroups() }.getOrThrow() shouldHaveSize GroupChatRules.MAX_ACTIVE_MEMBERSHIPS
                // a dissolved group does not count
                transaction {
                    ChatGroupTable.update({ ChatGroupTable.id eq groups.first() }) { it[dissolvedAt] = DbClock.nowLocalDateTime() }
                }
                asMember(full) { it.acceptGroupInvitation(invitation.id) }.getOrThrow()
                asMember(full) { it.listMyGroups() }.getOrThrow() shouldHaveSize GroupChatRules.MAX_ACTIVE_MEMBERSHIPS
            }
        }

        test("listMyGroups stays at 200 even with 201 restored memberships") {
            val who = fx.member()
            fixtureMemberships(who, GroupChatRules.MAX_ACTIVE_MEMBERSHIPS + 1)
            withServiceCaller {
                asMember(who) { it.listMyGroups() }.getOrThrow() shouldHaveSize GroupChatRules.MAX_ACTIVE_MEMBERSHIPS
            }
        }

        // ---- I. DSGVO --------------------------------------------------------------------------------------------------------------

        test(
            "export holds own data only; erasure leaves groups (with hand-over), withdraws invitations, deletes reports and keeps or empties messages",
        ) {
            val owner = fx.member(displayName = "Olga Besitzerin")
            val p = fx.member(displayName = "Peter Personenname")
            val q = fx.member(displayName = "Quirin Querkopf")
            withServiceCaller {
                val group = create(owner, "Datenschutzgruppe")
                join(owner, group, p)
                join(owner, group, q)
                send(owner, group, "Text-Olga")
                val pText = send(p, group, "Text-Peter").id
                send(q, group, "Text-Quirin")
                asMember(who = q, limiter = fresh()) {
                    it.reportGroupMessage(groupId = group, messageId = pText, reason = ChatGroupReportReason.OTHER)
                }.getOrThrow()
                val r = fx.member()
                val pending =
                    asMember(who = p, limiter = fresh()) {
                        it.inviteToGroup(groupId = group, inviteeId = r.toString())
                    }.shouldFailWith<ForbiddenException>()
                pending.message shouldNotBe null
                asMember(owner) { it.inviteToGroup(groupId = group, inviteeId = r.toString()) }.getOrThrow()

                val export = transaction { GroupChatPersonalData.exportMember(owner) }.toString()
                export shouldContain "Text-Olga"
                export shouldContain "Datenschutzgruppe"
                listOf("Text-Peter", "Text-Quirin", "Peter Personenname", "Quirin Querkopf").forEach { export shouldNotContain it }

                // standard mode: q leaves, the report q filed is deleted, q's text stays
                transaction { GroupChatPersonalData.eraseMember(memberId = q, mode = ErasureMode.ANONYMIZE) }
                membershipRows(group, q).single()[ChatGroupMemberTable.leftReason] shouldBe "ERASED"
                transaction { ChatGroupReportTable.selectAll().where { ChatGroupReportTable.reporterId eq q }.count() } shouldBe 0L
                page(owner, group).texts() shouldContain "Text-Quirin"
                // the owner is erased: the longest-serving ACTIVE member (p) takes over, the open invitation (sent by the owner) is withdrawn
                transaction { GroupChatPersonalData.eraseMember(memberId = owner, mode = ErasureMode.ANONYMIZE) }
                asMember(p) { it.getGroup(group) }.getOrThrow().myRole shouldBe ChatGroupRole.OWNER
                transaction {
                    ChatGroupInvitationTable.selectAll().where { ChatGroupInvitationTable.pendingGroupId eq Uuid.parse(group) }.count()
                } shouldBe 0L
                // hard-delete mode: p's own texts are emptied, marked ERASED
                transaction { GroupChatPersonalData.eraseMember(memberId = p, mode = ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED) }
                transaction {
                    ChatGroupMessageTable
                        .selectAll()
                        .where { ChatGroupMessageTable.senderId eq p }
                        .map { it[ChatGroupMessageTable.body] to it[ChatGroupMessageTable.redaction] }
                } shouldContainExactly listOf("" to "ERASED")
                groupRow(group)[ChatGroupTable.dissolvedAt] shouldNotBe null
            }
        }

        // ---- L. retention ----------------------------------------------------------------------------------------------------------

        test("a group dissolved 29 days ago stays, one dissolved 31 days ago disappears completely; other groups are untouched") {
            val a = fx.member()
            val b = fx.member()
            withServiceCaller {
                val young = create(a, "jung")
                val old = create(a, "alt")
                val living = create(a, "lebend")
                join(a, old, b)
                val text = send(a, old, "weg damit").id
                asMember(who = b, limiter = fresh()) {
                    it.reportGroupMessage(groupId = old, messageId = text, reason = ChatGroupReportReason.SPAM)
                }.getOrThrow()
                asMember(b) { it.markGroupRead(groupId = old, upToMessageId = text) }.getOrThrow()
                listOf(young, old).forEach { asMember(a) { s -> s.dissolveGroup(it) }.getOrThrow() }
                val now = DbClock.nowLocalDateTime()
                transaction {
                    ChatGroupTable.update({ ChatGroupTable.id eq Uuid.parse(young) }) { it[dissolvedAt] = now.minus(29.days) }
                    ChatGroupTable.update({ ChatGroupTable.id eq Uuid.parse(old) }) { it[dissolvedAt] = now.minus(31.days) }
                }
                GroupChatRetentionPoller().tick()
                transaction { GroupChatStore.findGroup(Uuid.parse(young)) } shouldNotBe null
                transaction { GroupChatStore.findGroup(Uuid.parse(old)) } shouldBe null
                transaction {
                    val id = Uuid.parse(old)
                    ChatGroupMessageTable.selectAll().where { ChatGroupMessageTable.groupId eq id }.count() shouldBe 0L
                    ChatGroupMemberTable.selectAll().where { ChatGroupMemberTable.groupId eq id }.count() shouldBe 0L
                    ChatGroupInvitationTable.selectAll().where { ChatGroupInvitationTable.groupId eq id }.count() shouldBe 0L
                    ChatGroupReportTable.selectAll().where { ChatGroupReportTable.messageId eq Uuid.parse(text) }.count() shouldBe 0L
                }
                transaction { GroupChatStore.findGroup(Uuid.parse(living)) } shouldNotBe null
                asMember(a) { it.getGroup(living) }.getOrThrow().name shouldBe "lebend"
            }
        }
    })
