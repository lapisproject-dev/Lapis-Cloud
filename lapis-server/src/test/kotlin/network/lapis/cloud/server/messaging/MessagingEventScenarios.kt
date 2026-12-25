package network.lapis.cloud.server.messaging

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.dsgvo.GroupChatPersonalData
import network.lapis.cloud.server.groupchat.GroupChatFixture
import network.lapis.cloud.server.groupchat.GroupChatRateLimiter
import network.lapis.cloud.server.groupchat.GroupChatStore
import network.lapis.cloud.server.groupchat.GroupChatSwitch
import network.lapis.cloud.server.groupchat.asMember
import network.lapis.cloud.server.groupchat.plusMicro
import network.lapis.cloud.server.groupchat.shouldBeUnavailable
import network.lapis.cloud.server.rpc.DirectMessageService
import network.lapis.cloud.server.rpc.ServiceCaller
import network.lapis.cloud.server.rpc.insertDirectMessage
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val EVENTS = "/api/messaging/events"
private val SHORT = 150.milliseconds

/** Reads the frames (blocks separated by an empty line) of an open stream. */
private class Frames(
    private val channel: ByteReadChannel,
) {
    val all = mutableListOf<String>()

    // Real time: inside testApplication a plain withTimeout runs on the virtual test clock and would fire at once.
    suspend fun next(timeoutMs: Long = 3000): String? =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(timeoutMs) {
                val lines = mutableListOf<String>()
                while (true) {
                    val line = channel.readUTF8Line() ?: return@withTimeoutOrNull lines.joinToString("\n").ifEmpty { null }
                    if (line.isEmpty()) break
                    lines += line
                }
                lines.joinToString("\n")
            }
        }?.also { all += it }

    /** The next frame that is not a ping, or `null` if none arrives within [timeoutMs]. */
    suspend fun nextChange(timeoutMs: Long = 1200): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val frame = next(deadline - System.currentTimeMillis()) ?: return null
            if (!frame.contains("event: ping")) return frame
        }
        return null
    }
}

/**
 * V1.9.382 -- the live signal end to end (route, trigger, recipients) on H2 and on a real PostgreSQL. A route-only test application: the module
 * wiring (compression exclusion) is covered by [MessagingEventModuleTest].
 */
abstract class MessagingEventScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db, checkDeadlocks = true)
        val fx = GroupChatFixture()
        val hub = MessagingEventHub(maxStreamsPerMember = 5, maxStreamsTotal = 200)

        beforeSpec { db.activate() }
        afterSpec {
            MessagingEventTrigger.hub = null
            transaction { SessionTable.deleteWhere { memberId inList fx.members.memberIds } }
            fx.cleanUp()
            db.deactivate()
        }
        beforeTest {
            fx.setEnabled(true)
            MessagingEventTrigger.hub = hub
        }
        afterTest { hub.closeAll() }

        fun token(member: Uuid): String = SessionStore.createSession(member).rawToken

        // Never started: its sweeps are only the ones a test calls, and until then every stream checks for itself (the fallback).
        fun revalidator(
            heartbeat: Duration = SHORT,
            verdict: (Set<String>) -> MessagingStreamRevalidator.Verdict = ::loadVerdict,
        ) = MessagingStreamRevalidator(hub = hub, interval = heartbeat, verdict = verdict)

        fun scenario(
            heartbeat: Duration = SHORT,
            sweeper: MessagingStreamRevalidator = revalidator(heartbeat),
            body: suspend ApplicationTestBuilder.(ServiceCaller) -> Unit,
        ) {
            testApplication {
                val caller = ServiceCaller(this)
                application {
                    routing {
                        registerMessagingEventRoutes(hub = hub, heartbeat = heartbeat, revalidator = sweeper)
                        get("/test/run") {
                            try {
                                caller.result = caller.block(call)
                            } catch (t: Throwable) {
                                caller.error = t
                            }
                            call.respondText("ok")
                        }
                    }
                }
                body(caller)
            }
        }

        suspend fun ApplicationTestBuilder.status(
            token: String?,
            vararg extra: Pair<String, String>,
        ): HttpStatusCode =
            client
                .get(EVENTS) {
                    if (token != null) header(HttpHeaders.Cookie, "lapis_session=$token")
                    extra.forEach { (k, v) -> header(k, v) }
                }.status

        suspend fun <T> ApplicationTestBuilder.stream(
            token: String,
            body: suspend (HttpResponse, Frames) -> T,
        ): T =
            client.prepareGet(EVENTS) { header(HttpHeaders.Cookie, "lapis_session=$token") }.execute { response ->
                val frames = Frames(response.bodyAsChannel())
                body(response, frames)
            }

        val limiter = GroupChatRateLimiter()

        /** Deterministic "the stream ended": the loop releases it from the hub. */
        suspend fun awaitNoStream(member: Uuid) {
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) { while (hub.openCount(member) > 0) delay(20) }
            }
        }

        // V1.9.392: with a 60 s heartbeat no stream checks for itself during the test; only the sweep can end it.
        fun sweepEnds(
            what: String,
            change: (member: Uuid, token: String) -> Unit,
        ) {
            test("the sweep cuts off $what without waiting for a ping") {
                val member = fx.member()
                val raw = token(member)
                val sweeper = revalidator(heartbeat = 60.seconds)
                scenario(heartbeat = 60.seconds, sweeper = sweeper) {
                    stream(raw) { _, f ->
                        f.next()
                        sweeper.sweepOnce()
                        hub.openCount(member) shouldBe 1
                        change(member, raw)
                        hub.openCount(member) shouldBe 1
                        sweeper.sweepOnce()
                        awaitNoStream(member)
                        f.next(30_000) shouldBe null
                    }
                }
            }
        }

        fun updateSession(
            token: String,
            body: SessionTable.(UpdateStatement) -> Unit,
        ) {
            transaction { SessionTable.update({ SessionTable.tokenHash eq SessionTokens.hash(token) }, body = body) }
        }

        sweepEnds("a withdrawn member") { member, _ -> fx.setStatus(member = member, status = MemberStatus.WITHDRAWN) }

        sweepEnds("an expired session") { _, raw ->
            val past = DbClock.nowLocalDateTime().toInstant(TimeZone.UTC) - 24.hours
            updateSession(raw) { it[expiresAt] = past.toLocalDateTime(TimeZone.UTC) }
        }

        sweepEnds("a session deleted by the data protection erasure") { member, _ ->
            transaction { SessionTable.deleteWhere { memberId eq member } }
        }

        test("three tabs of one session cost one check per sweep") {
            val member = fx.member()
            val raw = token(member)
            val calls = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
            val sweeper =
                revalidator(heartbeat = 60.seconds) {
                    calls += it
                    loadVerdict(it)
                }
            scenario(heartbeat = 60.seconds, sweeper = sweeper) {
                stream(raw) { _, a ->
                    a.next()
                    stream(raw) { _, b ->
                        b.next()
                        stream(raw) { _, c ->
                            c.next()
                            sweeper.sweepOnce()
                            calls.toList() shouldBe listOf(setOf(SessionTokens.hash(raw)))
                            hub.openCount(member) shouldBe 3
                        }
                    }
                }
            }
        }

        test("refusals: no cookie, bearer only, switch off, other statuses, cross-site") {
            val member = fx.member()
            val raw = token(member)
            scenario {
                status(null) shouldBe HttpStatusCode.Unauthorized
                client.get(EVENTS) { header(HttpHeaders.Authorization, "Bearer $raw") }.status shouldBe HttpStatusCode.Unauthorized
                status("not-a-session") shouldBe HttpStatusCode.Unauthorized
                status(raw, "Sec-Fetch-Site" to "cross-site") shouldBe HttpStatusCode.Forbidden
                status(raw, "Sec-Fetch-Site" to "same-site") shouldBe HttpStatusCode.Forbidden
                fx.setEnabled(false)
                status(raw) shouldBe HttpStatusCode.NotFound
                fx.setEnabled(true)
                MemberStatus.entries.filter { it != MemberStatus.ACTIVE }.forEach { s ->
                    val other = fx.member(status = s)
                    status(token(other)) shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("an open stream: event-stream, retry first, no-store, only the constant frame data, and no write of last_used_at") {
            val member = fx.member()
            val raw = token(member)
            val before =
                transaction { SessionTable.selectAll().where { SessionTable.memberId eq member }.single()[SessionTable.lastUsedAt] }
            scenario {
                stream(raw) { response, frames ->
                    response.status shouldBe HttpStatusCode.OK
                    response.headers[HttpHeaders.ContentType] shouldContain "text/event-stream"
                    response.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    response.headers[HttpHeaders.ContentEncoding] shouldBe null
                    frames.next() shouldBe "retry: 10000"
                    repeat(3) { frames.next() shouldBe "event: ping\ndata: {}" }
                }
            }
            val after = transaction { SessionTable.selectAll().where { SessionTable.memberId eq member }.single()[SessionTable.lastUsedAt] }
            after shouldBe before
        }

        test("the sixth stream is a 429 with an empty body") {
            val member = fx.member()
            val raw = token(member)
            scenario {
                val open = (1..5).map { hub.tryOpen(memberId = member, sessionTokenHash = "x$it") }
                client.get(EVENTS) { header(HttpHeaders.Cookie, "lapis_session=$raw") }.also {
                    it.status shouldBe HttpStatusCode.TooManyRequests
                    it.bodyAsText() shouldBe ""
                }
                open.forEach { (it as MessagingEventHub.OpenResult.Opened).stream.let(hub::release) }
            }
        }

        test("a direct message signals the recipient and the sender, nobody else") {
            val a = fx.member()
            val b = fx.member()
            val c = fx.member()
            val tb = token(b)
            val tc = token(c)
            scenario {
                stream(tb) { _, fb ->
                    fb.next()
                    stream(tc) { _, fc ->
                        fc.next()
                        transaction {
                            insertDirectMessage(
                                senderId = a,
                                recipientId = b,
                                body = "hallo",
                                sentAt = DbClock.nowLocalDateTime(),
                            )
                        }
                        fb.nextChange() shouldBe "event: changed\ndata: {}"
                        fc.nextChange(500) shouldBe null
                    }
                }
            }
        }

        test("a group message signals the members, not an outsider; a tampered send signals nobody") {
            val owner = fx.member()
            val m = fx.member()
            val outsider = fx.member()
            val to = token(owner)
            val tm = token(m)
            val tx = token(outsider)
            scenario { caller ->
                val groupId = caller.asMember(who = owner, limiter = GroupChatRateLimiter()) { it.createGroup("Signal") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                val invitation =
                    caller
                        .asMember(who = owner, limiter = limiter) {
                            it.inviteToGroup(groupId = groupId, inviteeId = m.toString())
                        }.getOrThrow()
                caller.asMember(who = m, limiter = limiter) { it.acceptGroupInvitation(invitation.id) }.getOrThrow()
                stream(tm) { _, fm ->
                    fm.next()
                    stream(tx) { _, fx2 ->
                        fx2.next()
                        stream(to) { _, fo ->
                            fo.next()
                            caller
                                .asMember(
                                    who = owner,
                                    limiter = GroupChatRateLimiter(),
                                ) { it.sendGroupMessage(groupId = groupId, body = "Hallo") }
                                .getOrThrow()
                            fm.nextChange() shouldBe "event: changed\ndata: {}"
                            fo.nextChange() shouldBe "event: changed\ndata: {}"
                            fx2.nextChange(500) shouldBe null
                            // tamper: an outsider writes into a foreign group
                            caller
                                .asMember(
                                    who = outsider,
                                    limiter = GroupChatRateLimiter(),
                                ) { it.sendGroupMessage(groupId = groupId, body = "Boese") }
                                .shouldBeUnavailable()
                            fm.nextChange(500) shouldBe null
                            fo.nextChange(300) shouldBe null
                            fx2.nextChange(300) shouldBe null
                        }
                    }
                }
            }
        }

        test("a report signals only the leadership, not the members and not the sender") {
            val owner = fx.member()
            val sender = fx.member()
            val reporter = fx.member()
            val to = token(owner)
            val ts = token(sender)
            val tr = token(reporter)
            scenario { caller ->
                val groupId = caller.asMember(who = owner, limiter = GroupChatRateLimiter()) { it.createGroup("Meldung") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                for (who in listOf(sender, reporter)) {
                    val inv =
                        caller
                            .asMember(
                                who = owner,
                                limiter = limiter,
                            ) { it.inviteToGroup(groupId = groupId, inviteeId = who.toString()) }
                            .getOrThrow()
                    caller.asMember(who = who, limiter = limiter) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                }
                val message =
                    caller
                        .asMember(who = sender, limiter = GroupChatRateLimiter()) {
                            it.sendGroupMessage(groupId = groupId, body = "Text")
                        }.getOrThrow()
                stream(to) { _, fo ->
                    fo.next()
                    stream(ts) { _, fs ->
                        fs.next()
                        stream(tr) { _, fr ->
                            fr.next()
                            caller
                                .asMember(who = reporter, limiter = GroupChatRateLimiter()) {
                                    it.reportGroupMessage(groupId = groupId, messageId = message.id, reason = ChatGroupReportReason.SPAM)
                                }.getOrThrow()
                            fo.nextChange() shouldBe "event: changed\ndata: {}"
                            fs.nextChange(500) shouldBe null
                            fr.nextChange(300) shouldBe null
                        }
                    }
                }
            }
        }

        // The sweeper of this scenario never ran, so the "withdrawn member" part is the fallback check of each stream.
        test("logout ends the stream; switching the feature off ends every stream; a withdrawn member is cut off at the next ping") {
            val a = fx.member()
            val b = fx.member()
            val admin = fx.member(role = AccountRole.ADMIN)
            val ta = token(a)
            val tb = token(b)
            val tAdmin = token(admin)
            scenario {
                stream(ta) { _, f ->
                    f.next()
                    SessionStore.revoke(ta)
                    f.nextChange(2000) shouldBe null
                }
                stream(tb) { _, f ->
                    f.next()
                    fx.setStatus(member = b, status = MemberStatus.WITHDRAWN)
                    f.nextChange(2000) shouldBe null
                    awaitNoStream(b)
                }
                fx.setStatus(member = b, status = MemberStatus.ACTIVE)
                stream(tAdmin) { _, f ->
                    f.next()
                    transaction {
                        GroupChatSwitch.setInTx(
                            enabled = false,
                            actor = CurrentMember(memberId = admin, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                            now = DbClock.nowLocalDateTime(),
                        )
                        MessagingEventTrigger.onSwitchOffInTx()
                    }
                    f.nextChange(2000) shouldBe null
                }
            }
        }

        test("every frame the stream wrote is a constant frame without payload") {
            val a = fx.member()
            val b = fx.member()
            val tb = token(b)
            scenario {
                stream(tb) { _, f ->
                    f.next()
                    transaction {
                        insertDirectMessage(
                            senderId = a,
                            recipientId = b,
                            body = "geheimer Text",
                            sentAt = DbClock.nowLocalDateTime(),
                        )
                    }
                    f.nextChange()
                    f.next()
                    f.all.forEach { frame ->
                        frame.lines().filter { it.startsWith("data:") }.forEach { it shouldBe "data: {}" }
                        frame shouldNotContain "geheimer"
                        Regex("[0-9a-f]{8}-[0-9a-f]{4}-").containsMatchIn(frame) shouldBe false
                    }
                }
            }
        }

        test("markGroupRead signals the caller only when the read pointer moved; leaving signals the remaining members") {
            val owner = fx.member()
            val m = fx.member()
            val to = token(owner)
            val tm = token(m)
            scenario { caller ->
                val groupId = caller.asMember(who = owner, limiter = GroupChatRateLimiter()) { it.createGroup("Gelesen") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                val inv =
                    caller
                        .asMember(
                            who = owner,
                            limiter = limiter,
                        ) { it.inviteToGroup(groupId = groupId, inviteeId = m.toString()) }
                        .getOrThrow()
                caller.asMember(who = m, limiter = limiter) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                val message =
                    caller
                        .asMember(who = owner, limiter = GroupChatRateLimiter()) { it.sendGroupMessage(groupId = groupId, body = "Hi") }
                        .getOrThrow()
                stream(tm) { _, fm ->
                    fm.next()
                    stream(to) { _, fo ->
                        fo.next()
                        caller
                            .asMember(
                                who = m,
                                limiter = limiter,
                            ) { it.markGroupRead(groupId = groupId, upToMessageId = message.id) }
                            .getOrThrow()
                        fm.nextChange() shouldBe "event: changed\ndata: {}"
                        // the pointer does not move: no signal, so a view that reacts to signals cannot loop
                        caller
                            .asMember(
                                who = m,
                                limiter = limiter,
                            ) { it.markGroupRead(groupId = groupId, upToMessageId = message.id) }
                            .getOrThrow()
                        fm.nextChange(500) shouldBe null
                        fo.nextChange(300) shouldBe null
                        caller.asMember(who = m, limiter = limiter) { it.leaveGroup(groupId) }.getOrThrow()
                        fo.nextChange() shouldBe "event: changed\ndata: {}"
                    }
                }
            }
        }

        // Signal recipients of every other writer, checked on the hub streams directly (the signal is sent after the commit).
        fun open(member: Uuid): MessagingEventHub.Stream =
            (hub.tryOpen(memberId = member, sessionTokenHash = "t-$member") as MessagingEventHub.OpenResult.Opened).stream

        fun MessagingEventHub.Stream.drain(): Boolean {
            var any = false
            while (signals.tryReceive().isSuccess) any = true
            return any
        }

        test("roster, role, ownership, moderation and dissolution signal exactly the people whose view changes") {
            val owner = fx.member()
            val mod = fx.member()
            val plain = fx.member()
            val invitee = fx.member()
            val outsider = fx.member()
            scenario { caller ->
                fun lim() = GroupChatRateLimiter()
                val groupId = caller.asMember(who = owner, limiter = lim()) { it.createGroup("Signale") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                for (who in listOf(mod, plain)) {
                    val inv =
                        caller
                            .asMember(
                                who = owner,
                                limiter = lim(),
                            ) { it.inviteToGroup(groupId = groupId, inviteeId = who.toString()) }
                            .getOrThrow()
                    caller.asMember(who = who, limiter = lim()) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                }
                caller
                    .asMember(who = owner, limiter = lim()) {
                        it.setGroupMemberRole(groupId = groupId, memberId = mod.toString(), role = ChatGroupRole.MODERATOR)
                    }.getOrThrow()
                val o = open(owner)
                val m = open(mod)
                val p = open(plain)
                val i = open(invitee)
                val x = open(outsider)
                val all = listOf(o, m, p, i, x)

                fun expect(
                    what: String,
                    vararg signalled: MessagingEventHub.Stream,
                ) {
                    val got = all.filter { it.drain() }.toSet()
                    withClue(what) { got shouldBe signalled.toSet() }
                }
                all.forEach { it.drain() }

                // invitation: the invitee and the leadership; not a plain member, not an outsider
                val inv =
                    caller
                        .asMember(
                            who = owner,
                            limiter = lim(),
                        ) { it.inviteToGroup(groupId = groupId, inviteeId = invitee.toString()) }
                        .getOrThrow()
                expect("invite", i, o, m)
                caller.asMember(who = mod, limiter = lim()) { it.withdrawGroupInvitation(inv.id) }.getOrThrow()
                expect("withdraw", i, o, m)
                val again =
                    caller
                        .asMember(who = owner, limiter = lim()) {
                            it.inviteToGroup(groupId = groupId, inviteeId = invitee.toString())
                        }.getOrThrow()
                expect("invite again", i, o, m)
                caller.asMember(who = invitee, limiter = lim()) { it.declineGroupInvitation(again.id) }.getOrThrow()
                expect("decline", i, o, m)
                val third =
                    caller
                        .asMember(who = owner, limiter = lim()) {
                            it.inviteToGroup(groupId = groupId, inviteeId = invitee.toString())
                        }.getOrThrow()
                expect("invite third", i, o, m)
                caller.asMember(who = invitee, limiter = lim()) { it.acceptGroupInvitation(third.id) }.getOrThrow()
                expect("accept", o, m, p, i)

                // role change and mute
                caller
                    .asMember(who = owner, limiter = lim()) {
                        it.setGroupMemberRole(groupId = groupId, memberId = plain.toString(), role = ChatGroupRole.MODERATOR)
                    }.getOrThrow()
                expect("role", o, m, p, i)
                caller.asMember(who = plain, limiter = lim()) { it.setGroupMuted(groupId = groupId, muted = true) }.getOrThrow()
                expect("mute", p)

                // retraction and hiding
                val own =
                    caller
                        .asMember(
                            who = invitee,
                            limiter = lim(),
                        ) { it.sendGroupMessage(groupId = groupId, body = "Eigener Text") }
                        .getOrThrow()
                expect("send", o, m, p, i)
                caller
                    .asMember(
                        who = invitee,
                        limiter = lim(),
                    ) { it.retractOwnGroupMessage(groupId = groupId, messageId = own.id) }
                    .getOrThrow()
                expect("retract", o, m, p, i)
                val foreign =
                    caller
                        .asMember(
                            who = invitee,
                            limiter = lim(),
                        ) { it.sendGroupMessage(groupId = groupId, body = "Zu verbergen") }
                        .getOrThrow()
                expect("send two", o, m, p, i)
                caller.asMember(who = mod, limiter = lim()) { it.hideGroupMessage(groupId = groupId, messageId = foreign.id) }.getOrThrow()
                expect("hide", o, m, p, i)

                // ownership transfer, then removal of the member (he is told, the outsider is not)
                caller
                    .asMember(
                        who = owner,
                        limiter = lim(),
                    ) { it.transferGroupOwnership(groupId = groupId, memberId = mod.toString()) }
                    .getOrThrow()
                expect("transfer", o, m, p, i)
                caller
                    .asMember(
                        who = mod,
                        limiter = lim(),
                    ) { it.removeGroupMember(groupId = groupId, memberId = invitee.toString()) }
                    .getOrThrow()
                expect("remove", o, m, p, i)

                // dissolution reaches everybody who was in the group
                caller.asMember(who = mod, limiter = lim()) { it.dissolveGroup(groupId) }.getOrThrow()
                expect("dissolve", o, m, p)
                all.forEach { hub.release(it) }
            }
        }

        test("an escalated report ruling by the board signals the leadership of the group, but not the reported sender") {
            val owner = fx.member()
            val mod = fx.member()
            val plain = fx.member()
            val board = fx.member(role = AccountRole.BOARD)
            scenario { caller ->
                fun lim() = GroupChatRateLimiter()
                val groupId = caller.asMember(who = owner, limiter = lim()) { it.createGroup("Vorstand prueft") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                for (who in listOf(mod, plain)) {
                    val inv =
                        caller
                            .asMember(
                                who = owner,
                                limiter = lim(),
                            ) { it.inviteToGroup(groupId = groupId, inviteeId = who.toString()) }
                            .getOrThrow()
                    caller.asMember(who = who, limiter = lim()) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                }
                caller
                    .asMember(who = owner, limiter = lim()) {
                        it.setGroupMemberRole(groupId = groupId, memberId = mod.toString(), role = ChatGroupRole.MODERATOR)
                    }.getOrThrow()
                val text =
                    caller
                        .asMember(
                            who = mod,
                            limiter = lim(),
                        ) { it.sendGroupMessage(groupId = groupId, body = "Gemeldet") }
                        .getOrThrow()
                caller
                    .asMember(who = plain, limiter = lim()) {
                        it.reportGroupMessage(groupId = groupId, messageId = text.id, reason = ChatGroupReportReason.SPAM)
                    }.getOrThrow()
                val report = caller.asMember(who = board, limiter = lim()) { it.listEscalatedGroupReports() }.getOrThrow().single()
                val streams = listOf(owner, mod, plain, board).associateWith { open(it) }
                streams.values.forEach { it.drain() }
                caller.asMember(who = board, limiter = lim()) { it.resolveEscalatedGroupReport(report.id) }.getOrThrow()
                streams.filterValues { it.drain() }.keys shouldBe setOf(owner)
                streams.values.forEach { hub.release(it) }
            }
        }

        test("reporting and closing a report about a moderator's message never signals that moderator") {
            val owner = fx.member()
            val mod = fx.member()
            val reporter = fx.member()
            scenario { caller ->
                fun lim() = GroupChatRateLimiter()
                val groupId = caller.asMember(who = owner, limiter = lim()) { it.createGroup("Sender bleibt still") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                for (who in listOf(mod, reporter)) {
                    val inv =
                        caller
                            .asMember(
                                who = owner,
                                limiter = lim(),
                            ) { it.inviteToGroup(groupId = groupId, inviteeId = who.toString()) }
                            .getOrThrow()
                    caller.asMember(who = who, limiter = lim()) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                }
                caller
                    .asMember(who = owner, limiter = lim()) {
                        it.setGroupMemberRole(groupId = groupId, memberId = mod.toString(), role = ChatGroupRole.MODERATOR)
                    }.getOrThrow()
                val text =
                    caller
                        .asMember(
                            who = mod,
                            limiter = lim(),
                        ) { it.sendGroupMessage(groupId = groupId, body = "Text") }
                        .getOrThrow()
                val streams = listOf(owner, mod, reporter).associateWith { open(it) }
                streams.values.forEach { it.drain() }
                caller
                    .asMember(who = reporter, limiter = lim()) {
                        it.reportGroupMessage(groupId = groupId, messageId = text.id, reason = ChatGroupReportReason.SPAM)
                    }.getOrThrow()
                streams.filterValues { it.drain() }.keys shouldBe setOf(owner)
                streams.values.forEach { hub.release(it) }
            }
        }

        test("erasing a member signals the remaining members of every group he leaves, nobody else") {
            val owner = fx.member()
            val leaver = fx.member()
            val outsider = fx.member()
            scenario { caller ->
                fun lim() = GroupChatRateLimiter()
                val groupId = caller.asMember(who = owner, limiter = lim()) { it.createGroup("DSGVO") }.getOrThrow().id
                fx.groups += Uuid.parse(groupId)
                val inv =
                    caller
                        .asMember(
                            who = owner,
                            limiter = lim(),
                        ) { it.inviteToGroup(groupId = groupId, inviteeId = leaver.toString()) }
                        .getOrThrow()
                caller.asMember(who = leaver, limiter = lim()) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                val streams = listOf(owner, outsider).associateWith { open(it) }
                streams.values.forEach { it.drain() }
                transaction { GroupChatPersonalData.eraseMember(memberId = leaver, mode = ErasureMode.ANONYMIZE) }
                streams.filterValues { it.drain() }.keys shouldBe setOf(owner)
                streams.values.forEach { hub.release(it) }
            }
        }

        test("revoking all sessions of a member ends his streams except the one of the kept session") {
            val member = fx.member()
            val kept = SessionStore.createSession(member).rawToken
            val dropped = SessionStore.createSession(member).rawToken
            val keptStream =
                (
                    hub.tryOpen(
                        memberId = member,
                        sessionTokenHash = SessionTokens.hash(kept),
                    ) as MessagingEventHub.OpenResult.Opened
                ).stream
            val droppedStream =
                (
                    hub.tryOpen(
                        memberId = member,
                        sessionTokenHash = SessionTokens.hash(dropped),
                    ) as MessagingEventHub.OpenResult.Opened
                ).stream
            SessionStore.revokeAllForMember(memberId = member, exceptRawToken = kept)
            droppedStream.closed.isCompleted shouldBe true
            keptStream.closed.isCompleted shouldBe false
            hub.release(keptStream)
            hub.release(droppedStream)
        }

        test("trigger: a rollback signals nobody; a commit signals after the commit, not before") {
            val m = Uuid.random()
            val opened = (hub.tryOpen(memberId = m, sessionTokenHash = "h") as MessagingEventHub.OpenResult.Opened).stream
            runCatching {
                transaction {
                    MessagingEventTrigger.onMembersChangedInTx(listOf(m))
                    error("boom")
                }
            }
            runBlocking { delay(50) }
            opened.signals.tryReceive().isSuccess shouldBe false
            transaction {
                MessagingEventTrigger.onMembersChangedInTx(listOf(m, m))
                opened.signals.tryReceive().isSuccess shouldBe false
            }
            opened.signals.tryReceive().isSuccess shouldBe true
            opened.signals.tryReceive().isSuccess shouldBe false
            hub.release(opened)
        }

        test("unreadGroupTotal: sums over groups, caps at 99, skips blocked senders and own messages, 0 when switched off") {
            val owner = fx.member()
            val other = fx.member()
            val blocked = fx.member()
            scenario { caller ->
                val g1 = caller.asMember(who = owner, limiter = GroupChatRateLimiter()) { it.createGroup("Eins") }.getOrThrow().id
                val g2 = caller.asMember(who = owner, limiter = GroupChatRateLimiter()) { it.createGroup("Zwei") }.getOrThrow().id
                fx.groups += listOf(Uuid.parse(g1), Uuid.parse(g2))
                for (who in listOf(other, blocked)) {
                    for (g in listOf(g1, g2)) {
                        val inv =
                            caller
                                .asMember(
                                    who = owner,
                                    limiter = limiter,
                                ) { it.inviteToGroup(groupId = g, inviteeId = who.toString()) }
                                .getOrThrow()
                        caller.asMember(who = who, limiter = limiter) { it.acceptGroupInvitation(inv.id) }.getOrThrow()
                    }
                }
                caller.asMember(who = other, limiter = limiter) { it.unreadGroupTotal() }.getOrThrow() shouldBe 0
                var t = DbClock.nowLocalDateTime()

                fun post(
                    group: String,
                    who: Uuid,
                    n: Int,
                ) = transaction {
                    repeat(n) {
                        t = t.plusMicro()
                        GroupChatStore.insertText(groupId = Uuid.parse(group), senderId = who, body = "x", now = t)
                    }
                }
                post(g1, owner, 2)
                post(g2, owner, 3)
                post(g1, other, 4)
                caller.asMember(who = other, limiter = limiter) { it.unreadGroupTotal() }.getOrThrow() shouldBe 5
                caller.asMember(who = owner, limiter = limiter) { it.unreadGroupTotal() }.getOrThrow() shouldBe 4
                transaction {
                    network.lapis.cloud.server.messaging.DirectMessageBlockStore
                        .block(blocker = owner, blocked = other, now = DbClock.nowLocalDateTime())
                }
                caller.asMember(who = owner, limiter = limiter) { it.unreadGroupTotal() }.getOrThrow() shouldBe 0
                post(g1, blocked, GroupChatRules.UNREAD_CAP + 20)
                post(g2, blocked, GroupChatRules.UNREAD_CAP + 20)
                caller.asMember(who = other, limiter = limiter) { it.unreadGroupTotal() }.getOrThrow() shouldBe GroupChatRules.UNREAD_CAP
                fx.setEnabled(false)
                caller.asMember(who = other, limiter = limiter) { it.unreadGroupTotal() }.getOrThrow() shouldBe 0
                fx.setEnabled(true)
                fx.setStatus(member = other, status = MemberStatus.WITHDRAWN)
                caller.asMember(who = other, limiter = limiter) { it.unreadGroupTotal() }.isFailure shouldBe true
            }
        }

        test("blocking and unblocking a sender signals the blocker only; a no-op block or a refused unblock signals nobody") {
            val blocker = fx.member()
            val blocked = fx.member()
            val bystander = fx.member()
            val sBlocker = open(blocker)
            val sBlocked = open(blocked)
            val sBystander = open(bystander)
            val dm = DirectMessageRateLimiter()
            scenario { caller ->
                suspend fun <T> asMember(
                    who: Uuid,
                    action: suspend (DirectMessageService) -> T,
                ): Result<T> = caller.call(caller = who) { action(DirectMessageService(call = it, rateLimiter = dm)) }

                fun drainAll() {
                    sBlocker.drain()
                    sBlocked.drain()
                    sBystander.drain()
                }
                drainAll()
                asMember(blocker) { it.blockMessageSender("garbage") }.isSuccess shouldBe true
                asMember(blocker) { it.blockMessageSender(Uuid.random().toString()) }.isSuccess shouldBe true
                withClue("a no-op block is no signal") { sBlocker.drain() shouldBe false }

                asMember(blocker) { it.blockMessageSender(blocked.toString()) }.isSuccess shouldBe true
                withClue("the blocker's unread counter and list are refreshed") { sBlocker.drain() shouldBe true }
                withClue("the blocked person learns nothing") { sBlocked.drain() shouldBe false }
                withClue("a bystander learns nothing") { sBystander.drain() shouldBe false }

                val blockId = asMember(blocker) { it.listMessageBlocks() }.getOrThrow().single().blockId
                asMember(bystander) { it.unblockMessageSender(blockId) }.isFailure shouldBe true
                withClue("a refused unblock is no signal") {
                    sBlocker.drain() shouldBe false
                    sBystander.drain() shouldBe false
                }
                asMember(blocker) { it.unblockMessageSender(blockId) }.isSuccess shouldBe true
                withClue("lifting the block refreshes the blocker") { sBlocker.drain() shouldBe true }
                sBlocked.drain() shouldBe false
                sBystander.drain() shouldBe false
            }
            listOf(sBlocker, sBlocked, sBystander).forEach(hub::release)
        }
    })
