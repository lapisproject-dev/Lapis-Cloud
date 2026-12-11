package network.lapis.cloud.server.encounter

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.server.testing.ApplicationTestBuilder
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.EncounterKnockOutcome
import network.lapis.cloud.shared.domain.EncounterKnockReply
import network.lapis.cloud.shared.domain.EncounterKnockStatus
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterSpaceInput
import network.lapis.cloud.shared.domain.EncounterTablesConfig
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.KnockRequiredException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** V1.9.366 -- knocking at occupied tables: the gate in joinTable, the whole knock chain, spoofing, replay, races, switching (H2). */
class EncounterKnockServiceTest :
    FunSpec({
        val fx = EncounterFixtures()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanUp() }

        fun config(knocking: Boolean?) =
            EncounterSpaceInput(
                title = "Versammlung",
                profile = EncounterProfile.ASSEMBLY,
                tables = EncounterTablesConfig(enabled = true, count = 3, seats = 2),
                knockingEnabled = knocking,
            )

        suspend fun ApplicationTestBuilder.sit(
            w: TableWorld,
            who: Uuid,
            table: Int,
            seat: Int,
        ) = w.rig.asMember(client = client, member = who) { it.joinTable(spaceId = w.spaceId, table = table, seat = seat) }

        suspend fun ApplicationTestBuilder.knockAs(
            w: TableWorld,
            who: Uuid,
            table: Int,
        ) = w.rig.asMember(client = client, member = who) { it.knock(spaceId = w.spaceId, table = table) }

        suspend fun ApplicationTestBuilder.stateOf(
            w: TableWorld,
            who: Uuid,
        ) = w.rig.asMember(client = client, member = who) { it.knockState(w.spaceId) }.getOrThrow()

        suspend fun ApplicationTestBuilder.answerAs(
            w: TableWorld,
            who: Uuid,
            requestId: String,
            accept: Boolean,
        ) = w.rig.asMember(client = client, member = who) { it.answerKnock(spaceId = w.spaceId, requestId = requestId, accept = accept) }

        /** a sits alone at table 0 seat 0; b has knocked and is pending; returns the request id as a sees it. */
        suspend fun ApplicationTestBuilder.aSitsBKnocks(w: TableWorld): String {
            openAndEnter(w = w, w.steward, w.a, w.b)
            sit(w = w, who = w.a, table = 0, seat = 0).getOrThrow()
            knockAs(w = w, who = w.b, table = 0).getOrThrow().outcome shouldBe EncounterKnockOutcome.PENDING
            return stateOf(w = w, who = w.a).incoming.single().requestId
        }

        test("knocking OFF: nothing changes -- an occupied table is joined freely, the knock calls are refused") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = false)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a, w.b)
                sit(w = w, who = w.a, table = 0, seat = 0).getOrThrow()
                sit(w = w, who = w.b, table = 0, seat = 1).getOrThrow()
                knockAs(w = w, who = w.c, table = 0).failure<ForbiddenException>()
                stateOf(w = w, who = w.a).enabled shouldBe false
                w.rig
                    .asMember(client = client, member = w.a) { it.listTables(w.spaceId) }
                    .getOrThrow()
                    .all { !it.knockRequired } shouldBe true
            }
        }

        test("knocking ON: an empty table is free, an occupied one needs a grant -- no seat and no token without it") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a, w.b)
                sit(w = w, who = w.a, table = 0, seat = 0).getOrThrow()
                val tables = w.rig.asMember(client = client, member = w.b) { it.listTables(w.spaceId) }.getOrThrow()
                tables[0].knockRequired shouldBe true
                tables[1].knockRequired shouldBe false
                w.rig
                    .asMember(client = client, member = w.a) { it.listTables(w.spaceId) }
                    .getOrThrow()[0]
                    .knockRequired shouldBe false
                sit(w = w, who = w.b, table = 0, seat = 1).failure<KnockRequiredException>().message shouldBe "Knock required"
                w.rig
                    .asMember(client = client, member = w.b) { it.tableToken(w.spaceId) }
                    .getOrThrow()
                    .token shouldBe null
            }
        }

        test("the whole chain: knock, the table sees initials only, accept, join with the grant, a token, the grant is spent") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                val seen = stateOf(w = w, who = w.a).incoming.single()
                seen.initials.length shouldBe seen.initials.trim().length
                seen.initials.contains("Berta") shouldBe false
                stateOf(w = w, who = w.b).own.status shouldBe EncounterKnockStatus.PENDING
                answerAs(w = w, who = w.a, requestId = requestId, accept = true).getOrThrow() shouldBe EncounterKnockReply.ACCEPTED
                val own = stateOf(w = w, who = w.b).own
                own.status shouldBe EncounterKnockStatus.GRANTED
                own.table shouldBe 0
                val joined = sit(w = w, who = w.b, table = 0, seat = 1).getOrThrow()
                joined.join.token.isNotBlank() shouldBe true
                w.rig
                    .asMember(client = client, member = w.b) { it.tableToken(w.spaceId) }
                    .getOrThrow()
                    .token shouldNotBe null
                stateOf(w = w, who = w.b).own.status shouldBe EncounterKnockStatus.NONE
                // replay: the grant is spent, leaving and joining again needs a new knock
                w.rig.asMember(client = client, member = w.b) { it.leaveTable(w.spaceId) }.getOrThrow()
                sit(w = w, who = w.b, table = 0, seat = 1).failure<KnockRequiredException>().message shouldBe "Knock required"
                w.rig.knockStats
                    .snapshot()
                    .knocksGranted shouldBe 1
            }
        }

        test("a refusal, then a bench seat: knocking again at once still answers COOLDOWN (a seat change does not reset it)") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                answerAs(w = w, who = w.a, requestId = requestId, accept = false).getOrThrow() shouldBe EncounterKnockReply.DECLINED
                w.rig.asMember(client = client, member = w.b) { it.selectSeat(spaceId = w.spaceId, seat = 3) }.getOrThrow()
                knockAs(w = w, who = w.b, table = 0).getOrThrow().outcome shouldBe EncounterKnockOutcome.COOLDOWN
            }
        }

        test("a refusal and a timeout look identical to the knocking person (CLOSED), and the cooldown holds") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                answerAs(w = w, who = w.a, requestId = requestId, accept = false).getOrThrow() shouldBe EncounterKnockReply.DECLINED
                val declined = stateOf(w = w, who = w.b).own
                declined.status shouldBe EncounterKnockStatus.CLOSED
                knockAs(w = w, who = w.b, table = 0).getOrThrow().outcome shouldBe EncounterKnockOutcome.COOLDOWN
                sit(w = w, who = w.b, table = 0, seat = 1).failure<KnockRequiredException>()
                // a second person times out instead
                openAndEnter(w = w, w.c)
                knockAs(w = w, who = w.c, table = 0).getOrThrow().outcome shouldBe EncounterKnockOutcome.PENDING
                w.rig.knockClockOffset = 61.seconds
                val timedOut = stateOf(w = w, who = w.c).own
                timedOut.status shouldBe declined.status
                timedOut.table shouldBe declined.table
            }
        }

        test("spoofing: an absent person cannot knock, a person who sits nowhere or at another table cannot answer, ids are not oracles") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                // c never entered the room
                knockAs(w = w, who = w.c, table = 0).failure<ForbiddenException>()
                // b (the requester) sits nowhere
                answerAs(w = w, who = w.b, requestId = requestId, accept = true).failure<ForbiddenException>()
                // c enters and sits at another table: the request is not for that table
                openAndEnter(w = w, w.c)
                sit(w = w, who = w.c, table = 1, seat = 0).getOrThrow()
                answerAs(w = w, who = w.c, requestId = requestId, accept = true).getOrThrow() shouldBe EncounterKnockReply.GONE
                // unknown and unparsable ids answer the same
                answerAs(w = w, who = w.a, requestId = Uuid.random().toString(), accept = true).getOrThrow() shouldBe
                    EncounterKnockReply.GONE
                answerAs(w = w, who = w.a, requestId = "not-a-uuid", accept = true).getOrThrow() shouldBe EncounterKnockReply.GONE
                // the request is still open and a can still answer it
                stateOf(w = w, who = w.b).own.status shouldBe EncounterKnockStatus.PENDING
                answerAs(w = w, who = w.a, requestId = requestId, accept = true).getOrThrow() shouldBe EncounterKnockReply.ACCEPTED
                answerAs(w = w, who = w.a, requestId = requestId, accept = true).getOrThrow() shouldBe EncounterKnockReply.ALREADY_ANSWERED
            }
        }

        test("an office holder can neither knock nor answer") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                knockAs(w = w, who = w.steward, table = 0).failure<ForbiddenException>()
                answerAs(w = w, who = w.steward, requestId = requestId, accept = true).failure<ForbiddenException>()
            }
        }

        test("a grant for table 0 does not open table 1, and a grant is no seat for a person who was not asked") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                openAndEnter(w = w, w.c)
                sit(w = w, who = w.c, table = 1, seat = 0).getOrThrow()
                answerAs(w = w, who = w.a, requestId = requestId, accept = true).getOrThrow() shouldBe EncounterKnockReply.ACCEPTED
                // table 1 is occupied by c: b's grant is for table 0 only (and is consumed by the failed attempt: fail closed)
                sit(w = w, who = w.b, table = 1, seat = 1).failure<KnockRequiredException>().message shouldBe "Knock required"
                sit(w = w, who = w.b, table = 0, seat = 1).failure<KnockRequiredException>().message shouldBe "Knock required"
            }
        }

        test("race: the table fills up between two accepts -- the second person gets no seat and their grant survives a taken seat") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a, w.b, w.c)
                sit(w = w, who = w.c, table = 1, seat = 0).getOrThrow()
                knockAs(w = w, who = w.a, table = 1).getOrThrow().outcome shouldBe EncounterKnockOutcome.PENDING
                knockAs(w = w, who = w.b, table = 1).getOrThrow().outcome shouldBe EncounterKnockOutcome.PENDING
                val incoming = stateOf(w = w, who = w.c).incoming
                incoming shouldHaveSize 2
                // both are let in while there is one free seat
                incoming.forEach {
                    answerAs(w = w, who = w.c, requestId = it.requestId, accept = true).getOrThrow() shouldBe
                        EncounterKnockReply.ACCEPTED
                }
                sit(w = w, who = w.a, table = 1, seat = 1).getOrThrow()
                // b: the seat is taken (the table is full now) -> Conflict, the grant is NOT used up by a taken seat
                sit(w = w, who = w.b, table = 1, seat = 1).failure<ConflictException>().message shouldBe "Seat taken"
                val own = stateOf(w = w, who = w.b).own
                own.status shouldBe EncounterKnockStatus.GRANTED
                own.tableFull shouldBe true
            }
        }

        test("a table that is full cannot be knocked at, and a late accept closes the request as TABLE_FULL") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a, w.b, w.c)
                sit(w = w, who = w.c, table = 1, seat = 0).getOrThrow()
                knockAs(w = w, who = w.a, table = 1).getOrThrow()
                knockAs(w = w, who = w.b, table = 1).getOrThrow()
                val ids = stateOf(w = w, who = w.c).incoming.map { it.requestId }
                answerAs(w = w, who = w.c, requestId = ids[0], accept = true).getOrThrow() shouldBe EncounterKnockReply.ACCEPTED
                // whoever of the two was granted sits down; the other one is the late accept
                val granted = if (stateOf(w = w, who = w.a).own.status == EncounterKnockStatus.GRANTED) w.a else w.b
                val other = if (granted == w.a) w.b else w.a
                sit(w = w, who = granted, table = 1, seat = 1).getOrThrow()
                answerAs(w = w, who = w.c, requestId = ids[1], accept = true).getOrThrow() shouldBe EncounterKnockReply.TABLE_FULL
                val own = stateOf(w = w, who = other).own
                own.status shouldBe EncounterKnockStatus.CLOSED
                own.tableFull shouldBe true
                // a further knock at the full table says so at once
                val d = fx.createMember(name = "Dora")
                w.rig.asMember(client = client, member = d) { it.enterSpace(spaceId = w.spaceId, consent = null) }.getOrThrow()
                knockAs(w = w, who = d, table = 1).getOrThrow().outcome shouldBe EncounterKnockOutcome.TABLE_BUSY
            }
        }

        test("knocking at an empty table or at the own table is NOT_NEEDED; a table out of range is a BadRequest") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                knockAs(w = w, who = w.a, table = 2).getOrThrow().outcome shouldBe EncounterKnockOutcome.NOT_NEEDED
                sit(w = w, who = w.a, table = 0, seat = 0).getOrThrow()
                knockAs(w = w, who = w.a, table = 0).getOrThrow().outcome shouldBe EncounterKnockOutcome.NOT_NEEDED
                knockAs(w = w, who = w.a, table = 9).failure<BadRequestException>()
            }
        }

        test("withdrawing closes the request and a grant; it is idempotent") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                answerAs(w = w, who = w.a, requestId = requestId, accept = true).getOrThrow()
                w.rig.asMember(client = client, member = w.b) { it.withdrawKnock(w.spaceId) }.getOrThrow()
                w.rig.asMember(client = client, member = w.b) { it.withdrawKnock(w.spaceId) }.getOrThrow()
                stateOf(w = w, who = w.b).own.status shouldBe EncounterKnockStatus.NONE
                sit(w = w, who = w.b, table = 0, seat = 1).failure<KnockRequiredException>().message shouldBe "Knock required"
            }
        }

        test("leaving the table that was knocked at (it empties) closes the request") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                aSitsBKnocks(w)
                w.rig.asMember(client = client, member = w.a) { it.leaveTable(w.spaceId) }.getOrThrow()
                stateOf(w = w, who = w.b).own.status shouldBe EncounterKnockStatus.NONE
                // the table is free again
                sit(w = w, who = w.b, table = 0, seat = 0).getOrThrow()
            }
        }

        test("a person who leaves the room loses their request") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                aSitsBKnocks(w)
                w.rig.asMember(client = client, member = w.b) { it.leaveSpace(w.spaceId) }.getOrThrow()
                stateOf(w = w, who = w.a).incoming shouldBe emptyList()
            }
        }

        test("switching knocking OFF while the room is open drops every request and grant; switching ON leaves everybody seated") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                val requestId = aSitsBKnocks(w)
                answerAs(w = w, who = w.a, requestId = requestId, accept = true).getOrThrow()
                w.rig
                    .asMember(client = client, member = w.board) { it.updateSpace(spaceId = w.spaceId, input = config(knocking = false)) }
                    .getOrThrow()
                    .knockingEnabled shouldBe false
                w.rig.knockState.trackedSessions() shouldBe 0
                // switched on again: the old grant is gone
                w.rig
                    .asMember(client = client, member = w.board) { it.updateSpace(spaceId = w.spaceId, input = config(knocking = true)) }
                    .getOrThrow()
                    .knockingEnabled shouldBe true
                stateOf(w = w, who = w.b).own.status shouldBe EncounterKnockStatus.NONE
                sit(w = w, who = w.b, table = 0, seat = 1).failure<KnockRequiredException>().message shouldBe "Knock required"
                // everybody who sat before stays seated
                w.rig
                    .asMember(client = client, member = w.a) { it.tableToken(w.spaceId) }
                    .getOrThrow()
                    .token shouldNotBe null
            }
        }

        test("closing the room drops the knock state") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                aSitsBKnocks(w)
                w.rig.asMember(client = client, member = w.steward) { it.closeSpace(w.spaceId) }.getOrThrow()
                w.rig.knockState.trackedSessions() shouldBe 0
            }
        }

        test("a guest or a friend gets no new right: the same gate as for sitting down applies") {
            val w = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                sit(w = w, who = w.a, table = 0, seat = 0).getOrThrow()
                val friend = fx.createMember(status = MemberStatus.FRIEND, name = "Freund")
                // a friend never entered (members only): refused exactly like a seat
                knockAs(w = w, who = friend, table = 0).failure<Throwable>()
                sit(w = w, who = friend, table = 0, seat = 1).failure<Throwable>()
            }
        }

        test("validation: ON needs the assembly profile and tables; a SENT ON that does not fit is a BadRequest, a stored one is reset") {
            val rig = EncounterRig()
            val board = fx.createMember(role = AccountRole.BOARD)
            encounterApp {
                rig
                    .asMember(
                        client = client,
                        member = board,
                    ) { it.createSpace(config(true).copy(profile = EncounterProfile.CHURCH_SERVICE)) }
                    .failure<BadRequestException>()
                rig
                    .asMember(
                        client = client,
                        member = board,
                    ) { it.createSpace(config(true).copy(tables = EncounterTablesConfig(enabled = false))) }
                    .failure<BadRequestException>()
                val ok = rig.asMember(client = client, member = board) { it.createSpace(config(true)) }.getOrThrow()
                fx.spaceIds += Uuid.parse(ok.id)
                ok.knockingEnabled shouldBe true
                rig
                    .asMember(
                        client = client,
                        member = board,
                    ) { it.updateSpace(spaceId = ok.id, input = config(true).copy(tables = EncounterTablesConfig(enabled = false))) }
                    .failure<BadRequestException>()
                val reset =
                    rig
                        .asMember(
                            client = client,
                            member = board,
                        ) { it.updateSpace(spaceId = ok.id, input = config(null).copy(tables = EncounterTablesConfig(enabled = false))) }
                        .getOrThrow()
                reset.knockingEnabled shouldBe false
            }
        }

        test("the database refuses knocking_enabled for a room without tables or outside the assembly profile (CHECK of V187)") {
            val board = fx.createMember(role = AccountRole.BOARD)
            val church = fx.createSpace(createdBy = board, profile = EncounterProfile.CHURCH_SERVICE)
            val noTables = fx.createSpace(createdBy = board, profile = EncounterProfile.ASSEMBLY, tablesEnabled = false)
            listOf(church, noTables).forEach { id ->
                shouldThrow<Exception> {
                    transaction { exec("UPDATE encounter_space SET knocking_enabled = TRUE WHERE id = '$id'") }
                }
            }
            val ok = fx.createSpace(createdBy = board, profile = EncounterProfile.ASSEMBLY, tablesEnabled = true)
            transaction { exec("UPDATE encounter_space SET knocking_enabled = TRUE WHERE id = '$ok'") }
        }

        test("the entry notice is the same with and without knocking (no new consent text, no suffix)") {
            val on = fx.tableWorld(rig = EncounterRig(), knockingEnabled = true)
            val off = fx.tableWorld(rig = EncounterRig(), knockingEnabled = false)
            encounterApp {
                val a = on.rig.asMember(client = client, member = on.a) { it.getEntryInfo(on.spaceId) }.getOrThrow()
                val b = off.rig.asMember(client = client, member = off.a) { it.getEntryInfo(off.spaceId) }.getOrThrow()
                a.disclaimer shouldBe b.disclaimer
                a.consentRequired shouldBe b.consentRequired
                a.mapRoomNotice shouldBe b.mapRoomNotice
            }
        }
    })
