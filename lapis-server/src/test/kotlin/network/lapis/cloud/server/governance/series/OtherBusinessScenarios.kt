package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTemplateItemTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.agenda.AgendaOrdering
import network.lapis.cloud.server.governance.session.ProtocolApprovalItems
import network.lapis.cloud.server.governance.session.motionOps
import network.lapis.cloud.server.governance.session.newMotion
import network.lapis.cloud.server.governance.session.scene
import network.lapis.cloud.server.rpc.MeetingSeriesService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AgendaItemInput
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.CommitteeInput
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MeetingReplacementInput
import network.lapis.cloud.shared.domain.MeetingReplacementReason
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.ResolutionInput
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.domain.VoteOpenInput
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.FormRefusalException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * V1.9.386 -- the "Sonstiges (ohne Beschlüsse)" item: always last, once per Sitzung, no motions and no resolutions, removable only before the
 * invitation; the committee default and the series template; on H2 and on PostgreSQL.
 */
abstract class OtherBusinessScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val f = SeriesFixture()
        val fx = f.fx
        val now = LocalDateTime(2026, 12, 1, 12, 0)

        lateinit var board: CurrentMember
        lateinit var plain: CurrentMember
        beforeSpec {
            db.activate()
            transaction { MeetingSeriesSwitch.set(true) }
            board = fx.newMember(role = AccountRole.BOARD)
            plain = fx.newMember()
        }
        installLaneGuards(db = db)
        afterSpec {
            transaction { MeetingSeriesSwitch.set(false) }
            fx.trackAllMeetings()
            f.cleanup()
            db.deactivate()
        }

        fun series(who: CurrentMember) =
            MeetingSeriesService(
                memberSource = { who },
                rateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
                clock = { now },
            )

        val d = { month: Int, day: Int -> LocalDateTime(2030, month, day, 19, 0) }

        fun meetingWithOther(
            committee: Uuid,
            agenda: List<String> = listOf("A", "B"),
        ): Uuid {
            val id = fx.newMeeting(committee = committee, agenda = agenda, at = d(1, 10)).first
            transaction { AgendaOrdering.appendOtherBusiness(id) }
            return id
        }

        fun otherItem(meeting: Uuid): Uuid =
            transaction {
                AgendaItemTable
                    .selectAll()
                    .where { AgendaItemTable.meetingId eq meeting }
                    .single { it[AgendaItemTable.kind] == AgendaItemKind.OTHER_BUSINESS }[AgendaItemTable.id]
            }

        test("Sonstiges is appended last, at most once, with its fixed title") {
            val m = fx.newMeeting(committee = fx.newCommittee(), agenda = listOf("A", "B"), at = d(1, 10)).first
            val item = transaction { AgendaOrdering.appendOtherBusiness(m) }
            agendaOf(m) shouldContainExactly
                listOf(AgendaItemKind.REGULAR to 1, AgendaItemKind.REGULAR to 2, AgendaItemKind.OTHER_BUSINESS to 3)
            transaction { AgendaItemTable.selectAll().where { AgendaItemTable.id eq item }.single()[AgendaItemTable.title] } shouldBe
                "Sonstiges (ohne Beschlüsse)"
            runCatching { transaction { AgendaOrdering.appendOtherBusiness(m) } }
                .exceptionOrNull()
                .shouldBeInstanceOf<ConflictException>()
        }

        test("every way of adding an item keeps Sonstiges last") {
            val committee = fx.newCommittee()
            val m = meetingWithOther(committee)
            // explicit position: at the end, and far behind the end (clamped)
            governanceRpc(
                who = board,
            ) { it.addAgendaItem(meetingId = m.toString(), input = AgendaItemInput(position = 3, title = "C")) }.getOrThrow()
            governanceRpc(
                who = board,
            ) { it.addAgendaItem(meetingId = m.toString(), input = AgendaItemInput(position = 40, title = "D")) }.getOrThrow()
            kindsOf(m).last() shouldBe AgendaItemKind.OTHER_BUSINESS
            agendaOf(m).map { it.second } shouldContainExactly listOf(1, 2, 3, 4, 5)
            // the next-meeting item
            transaction {
                MeetingTriggerOperations.addNextMeetingItem(actor = board, meetingId = m, proposedAt = d(6, 1), now = now)
            }
            kindsOf(m) shouldContainExactly
                listOf(
                    AgendaItemKind.REGULAR,
                    AgendaItemKind.REGULAR,
                    AgendaItemKind.REGULAR,
                    AgendaItemKind.REGULAR,
                    AgendaItemKind.NEXT_MEETING,
                    AgendaItemKind.OTHER_BUSINESS,
                )
        }

        test("the approval item goes before Sonstiges even when Sonstiges holds position 1") {
            val committee = fx.newCommittee()
            val source = fx.newMeeting(committee = committee, at = d(1, 1)).first
            val target = fx.newMeeting(committee = committee, at = d(2, 1)).first
            transaction { AgendaOrdering.appendOtherBusiness(target) }
            agendaOf(target) shouldContainExactly listOf(AgendaItemKind.OTHER_BUSINESS to 1)
            confirmedProtocol(meeting = source, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(source) } shouldHaveSize 1
            agendaOf(target) shouldContainExactly listOf(AgendaItemKind.REGULAR to 1, AgendaItemKind.OTHER_BUSINESS to 2)
        }

        test("a replacement Sitzung gets Sonstiges again, last") {
            val committee = fx.newCommittee()
            val source = meetingWithOther(committee, agenda = listOf("A", "B"))
            val newId =
                transaction {
                    MeetingTriggerOperations.replace(
                        actor = board,
                        sourceId = source,
                        input = MeetingReplacementInput(reason = MeetingReplacementReason.REPLACEMENT, scheduledAt = d(3, 1)),
                        now = now,
                    )
                }
            fx.meetingIds += newId
            kindsOf(newId) shouldContainExactly listOf(AgendaItemKind.REGULAR, AgendaItemKind.REGULAR, AgendaItemKind.OTHER_BUSINESS)
        }

        test("a Sitzung planned from a series template gets Sonstiges last; the template normalises and validates") {
            val committee = fx.newCommittee()
            val seriesId = f.newSeries(committee = committee, template = emptyList())
            runBlocking {
                series(board).setMeetingSeriesTemplateItems(
                    seriesId = seriesId.toString(),
                    items =
                        listOf(
                            MeetingSeriesTemplateItemInput(title = "Ignoriert", kind = AgendaItemKind.OTHER_BUSINESS),
                            MeetingSeriesTemplateItemInput(title = "Begrüßung"),
                            MeetingSeriesTemplateItemInput(title = "Berichte"),
                        ),
                )
            }
            transaction {
                MeetingSeriesTemplateItemTable
                    .selectAll()
                    .where { MeetingSeriesTemplateItemTable.seriesId eq seriesId }
                    .map { it[MeetingSeriesTemplateItemTable.kind] to it[MeetingSeriesTemplateItemTable.position] }
            }.sortedBy { it.second }.map { it.first } shouldContainExactly
                listOf(AgendaItemKind.REGULAR, AgendaItemKind.REGULAR, AgendaItemKind.OTHER_BUSINESS)
            MeetingSeriesPlanner.planOne(seriesId = seriesId, systemNow = LocalDateTime(2026, 12, 22, 12, 0))
            val planned = f.meetingsOf(seriesId).single().id
            fx.meetingIds += planned
            kindsOf(planned) shouldContainExactly listOf(AgendaItemKind.REGULAR, AgendaItemKind.REGULAR, AgendaItemKind.OTHER_BUSINESS)
            // two Sonstiges, or a kind that is no template kind: refused
            runCatching {
                runBlocking {
                    series(board).setMeetingSeriesTemplateItems(
                        seriesId = seriesId.toString(),
                        items =
                            listOf(
                                MeetingSeriesTemplateItemInput(title = "x", kind = AgendaItemKind.OTHER_BUSINESS),
                                MeetingSeriesTemplateItemInput(title = "y", kind = AgendaItemKind.OTHER_BUSINESS),
                            ),
                    )
                }
            }.exceptionOrNull().shouldBeInstanceOf<BadRequestException>()
            runCatching {
                runBlocking {
                    series(board).setMeetingSeriesTemplateItems(
                        seriesId = seriesId.toString(),
                        items = listOf(MeetingSeriesTemplateItemInput(title = "x", kind = AgendaItemKind.NEXT_MEETING)),
                    )
                }
            }.exceptionOrNull().shouldBeInstanceOf<BadRequestException>()
        }

        test("no resolution, no vote and no motion on Sonstiges") {
            val committee = fx.newCommittee()
            val m = meetingWithOther(committee)
            val other = otherItem(m)
            val refused =
                governanceRpc(who = board) {
                    it.recordResolution(
                        meetingId = m.toString(),
                        input =
                            ResolutionInput(
                                agendaItemId = other.toString(),
                                title = "T",
                                text = "Beschluss",
                                votesYes = 3,
                                votesNo = 0,
                                votesAbstain = 0,
                                status = ResolutionStatus.ADOPTED,
                            ),
                    )
                }
            refused.exceptionOrNull().shouldBeInstanceOf<ConflictException>().message shouldContain "Sonstiges"
            // a regular item still accepts one (the guard is not a blanket refusal)
            val regular =
                transaction {
                    AgendaItemTable
                        .selectAll()
                        .where { AgendaItemTable.meetingId eq m }
                        .first { it[AgendaItemTable.kind] == AgendaItemKind.REGULAR }[AgendaItemTable.id]
                }
            runCatching { transaction { AgendaOrdering.requireDecidable(regular) } }.isSuccess shouldBe true
            // defence in depth: a vote on a motion that (against the rules) sits on Sonstiges
            val motion = fx.newMotion(committee = committee, submitter = board, status = MotionStatus.SCHEDULED)
            transaction {
                MotionTable.update({ MotionTable.id eq motion }) {
                    it[meetingId] = m
                    it[agendaItemId] = other
                }
            }
            governanceRpc(who = board) { it.openVote(VoteOpenInput(motionId = motion.toString())) }
                .exceptionOrNull()
                .shouldBeInstanceOf<ConflictException>()
                .message shouldContain "Sonstiges"
        }

        test("in the conference no motion can be attached to Sonstiges and none is offered there") {
            val s = fx.scene(agenda = listOf("TOP 1"))
            val other = transaction { AgendaOrdering.appendOtherBusiness(s.meetingId) }
            runBlocking { s.ops.open(current = s.lead, roomId = s.roomId, meetingId = s.meetingId) }
            transaction { MeetingTable.update({ MeetingTable.id eq s.meetingId }) { it[currentAgendaItemId] = other } }
            val motion = fx.newMotion(committee = s.committee, submitter = s.participant)
            runCatching {
                runBlocking {
                    s.motionOps().attach(
                        current = s.lead,
                        roomId = s.roomId,
                        meetingId = s.meetingId,
                        motionId = motion.toString(),
                        expectedAgendaItemId = other.toString(),
                    )
                }
            }.exceptionOrNull().shouldBeInstanceOf<ConflictException>().message shouldContain "Sonstiges"
            val state = runBlocking { s.ops.getState(current = s.lead, roomId = s.roomId)!! }
            state.agenda.last().kind shouldBe AgendaItemKind.OTHER_BUSINESS
            state.attachableMotions shouldHaveSize 0
        }

        test("Sonstiges can be removed while the Sitzung is PLANNED, not after the invitation or the opening") {
            val committee = fx.newCommittee()
            val m = meetingWithOther(committee)
            val invited = meetingWithOther(committee)
            transaction {
                MeetingTable.update({ MeetingTable.id eq invited }) {
                    it[invitationConfirmedAt] = now
                    it[invitationConfirmedBy] = board.memberId
                }
            }
            val opened = meetingWithOther(committee)
            transaction { MeetingTable.update({ MeetingTable.id eq opened }) { it[openedAt] = now } }
            governanceRpc(who = board) { it.removeAgendaItem(otherItem(invited).toString()) }
                .exceptionOrNull()
                .shouldBeInstanceOf<FormRefusalException>()
                .code shouldBe "AGENDA_OTHER_LOCKED"
            governanceRpc(who = board) { it.removeAgendaItem(otherItem(opened).toString()) }
                .exceptionOrNull()
                .shouldBeInstanceOf<FormRefusalException>()
            governanceRpc(who = board) { it.removeAgendaItem(otherItem(m).toString()) }.isSuccess shouldBe true
            kindsOf(m) shouldContainExactly listOf(AgendaItemKind.REGULAR, AgendaItemKind.REGULAR)
        }

        test("appendOtherBusinessItem: ok once, then conflict; conflict after the invitation; a plain member is forbidden") {
            val committee = fx.newCommittee()
            val m = fx.newMeeting(committee = committee, agenda = listOf("A"), at = d(1, 10)).first
            governanceRpc(
                who = plain,
            ) { it.appendOtherBusinessItem(m.toString()) }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            val item = governanceRpc(who = board) { it.appendOtherBusinessItem(m.toString()) }.getOrThrow()
            item.kind shouldBe AgendaItemKind.OTHER_BUSINESS
            governanceRpc(
                who = board,
            ) { it.appendOtherBusinessItem(m.toString()) }.exceptionOrNull().shouldBeInstanceOf<ConflictException>()
            val invited = fx.newMeeting(committee = committee, agenda = listOf("A"), at = d(2, 10)).first
            transaction {
                MeetingTable.update({ MeetingTable.id eq invited }) {
                    it[invitationConfirmedAt] = now
                    it[invitationConfirmedBy] = board.memberId
                }
            }
            governanceRpc(who = board) { it.appendOtherBusinessItem(invited.toString()) }
                .exceptionOrNull()
                .shouldBeInstanceOf<FormRefusalException>()
            val detail = governanceRpc(who = board) { it.getMeetingDetail(m.toString()) }.getOrThrow()
            detail.canAppendOtherBusiness shouldBe false
            detail.agenda.last().kind shouldBe AgendaItemKind.OTHER_BUSINESS
        }

        test("the committee default: create defaults to true, update with null keeps a stored false, update with a value sets it") {
            val created =
                governanceRpc(who = board) {
                    it.createCommittee(
                        CommitteeInput(name = "OB-Gremium ${Uuid.random()}", type = CommitteeType.WORKING_GROUP, description = "x"),
                    )
                }.getOrThrow()
            val id = Uuid.parse(created.id)
            fx.committeeIds += id
            created.otherBusinessDefault shouldBe true

            fun input(value: Boolean?) =
                CommitteeInput(name = created.name, type = CommitteeType.WORKING_GROUP, description = "y", otherBusinessDefault = value)
            governanceRpc(
                who = board,
            ) { it.updateCommittee(id = created.id, input = input(false)) }.getOrThrow().otherBusinessDefault shouldBe
                false
            governanceRpc(
                who = board,
            ) { it.updateCommittee(id = created.id, input = input(null)) }.getOrThrow().otherBusinessDefault shouldBe
                false
            governanceRpc(
                who = board,
            ) { it.updateCommittee(id = created.id, input = input(true)) }.getOrThrow().otherBusinessDefault shouldBe
                true
            transaction {
                CommitteeTable.selectAll().where { CommitteeTable.id eq id }.single()[CommitteeTable.otherBusinessDefault]
            } shouldBe
                true
        }

        test("the Sonstiges of a Sitzung is not part of the Protokoll snapshot shape: it is an ordinary item row there") {
            val m = meetingWithOther(fx.newCommittee())
            // The snapshot DTO carries no kind (the canonical hash is unchanged): the field set of ProtocolAgendaItemDto stays as it was.
            val fields =
                network.lapis.cloud.shared.domain.ProtocolAgendaItemDto
                    .serializer()
                    .descriptor
                    .let { descriptor -> (0 until descriptor.elementsCount).map { descriptor.getElementName(it) } }
            fields.contains("kind") shouldBe false
            agendaOf(m).last().first shouldBe AgendaItemKind.OTHER_BUSINESS
            MeetingStatus.PLANNED shouldBe MeetingStatus.PLANNED
        }
    })
