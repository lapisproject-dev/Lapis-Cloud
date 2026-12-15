package network.lapis.cloud.server.governance.series

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeMembershipTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.rpc.MeetingSeriesService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingInvitationChannel
import network.lapis.cloud.shared.domain.MeetingInvitationRecordInput
import network.lapis.cloud.shared.domain.MeetingReplacementInput
import network.lapis.cloud.shared.domain.MeetingReplacementReason
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MinorityConveneInput
import network.lapis.cloud.shared.domain.MinorityRequestInput
import network.lapis.cloud.shared.domain.MinorityRequestStatus
import network.lapis.cloud.shared.domain.NextMeetingItemInput
import network.lapis.cloud.shared.domain.NextMeetingOutcome
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.375 wave 3 -- replacement / postponement / failed quorum, next-meeting decision, minority request and the term-election lead. */
class MeetingTriggersTest :
    FunSpec({
        val f = SeriesFixture()
        val now = LocalDateTime(2026, 12, 1, 12, 0)
        val later = LocalDateTime(2026, 12, 20, 19, 0)

        beforeSpec { DatabaseConfig.connect() }
        afterTest { transaction { MeetingSeriesSwitch.set(false) } }
        afterSpec {
            transaction {
                val series = f.seriesIds.toList()
                val requests =
                    MeetingMinorityRequestTable
                        .select(MeetingMinorityRequestTable.id)
                        .where {
                            MeetingMinorityRequestTable.seriesId inList
                                series
                        }.map { it[MeetingMinorityRequestTable.id] }
                MeetingMinoritySupportTable.deleteWhere { MeetingMinoritySupportTable.requestId inList requests }
                MeetingMinorityRequestTable.deleteWhere { MeetingMinorityRequestTable.id inList requests }
                MeetingSeriesTermNoticeTable.deleteWhere { MeetingSeriesTermNoticeTable.seriesId inList series }
                // meetings created by the operations are not known to the fixture
                f.fx.meetingIds +=
                    MeetingTable
                        .select(
                            MeetingTable.id,
                        ).where { MeetingTable.committeeId inList f.fx.committeeIds }
                        .map { it[MeetingTable.id] }
            }
            f.cleanup()
        }

        fun service(who: CurrentMember) =
            MeetingSeriesService(
                memberSource = { who },
                rateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
                clock = { now },
            )

        fun on() = transaction { MeetingSeriesSwitch.set(true) }

        class Scene(
            seat: Int = 4,
        ) {
            val committee = f.fx.newCommittee()
            val lead = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.CHAIR) }
            val members = (1..seat).map { f.fx.newMember().also { m -> f.fx.seat(member = m, committee = committee) } }
            val outsider = f.fx.newMember()
            val series = f.newSeries(committee = committee, noticeDays = 7, leadDays = 14)

            fun meeting(
                at: LocalDateTime = later,
                agenda: List<String> = listOf("TOP A", "TOP B"),
                status: MeetingStatus = MeetingStatus.PLANNED,
                opened: Boolean = false,
            ): Uuid {
                val (id, _) = f.fx.newMeeting(committee = committee, chair = lead, status = status, agenda = agenda, at = at)
                transaction {
                    MeetingTable.update({ MeetingTable.id eq id }) {
                        it[seriesId] = series
                        it[seriesSlot] = at
                        if (opened) it[openedAt] = now
                    }
                }
                return id
            }

            fun row(id: Uuid) = transaction { MeetingTable.selectAll().where { MeetingTable.id eq id }.single() }
        }

        fun trackNew(committee: Uuid) {
            transaction {
                f.fx.meetingIds +=
                    MeetingTable.select(MeetingTable.id).where { MeetingTable.committeeId eq committee }.map { it[MeetingTable.id] }
            }
        }

        // ------------------------------------------------------------------ replacement

        test("a failed quorum cancels the planned Sitzung and creates the repeat Sitzung with agenda, lowered quorum and notice deadline") {
            val s = Scene()
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[quorumReliefOnRepeat] = true } }
            val source = s.meeting(opened = true)
            val repeatAt = LocalDateTime(2027, 1, 12, 19, 0)
            val dto =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).replaceMeeting(
                        meetingId = source.toString(),
                        input = MeetingReplacementInput(reason = MeetingReplacementReason.QUORUM_FAILED, scheduledAt = repeatAt),
                    )
                }
            trackNew(s.committee)
            dto.creationTrigger shouldBe MeetingCreationTrigger.QUORUM_FAILED
            dto.replacesMeetingId shouldBe source.toString()
            dto.quorumRelief shouldBe true
            dto.quorumReliefNoticeConfirmedAt shouldBe null
            dto.noticeDeadline shouldBe LocalDate(2027, 1, 5)
            dto.seriesId shouldBe null // a replacement is not a series Sitzung (no slot)
            dto.seriesSlot shouldBe null
            s.row(source)[MeetingTable.status] shouldBe MeetingStatus.CANCELLED
            val titles =
                transaction {
                    AgendaItemTable
                        .selectAll()
                        .where {
                            AgendaItemTable.meetingId eq
                                Uuid.parse(
                                    dto.id,
                                )
                        }.map { it[AgendaItemTable.title] }
                        .sorted()
                }
            titles shouldBe listOf("TOP A", "TOP B")
            f.audits(type = AuditEntityType.MEETING, entityId = Uuid.parse(dto.id)).single() shouldContain "REPLACEMENT_CREATED"
            // a second replacement of the same Sitzung is refused
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).replaceMeeting(
                        meetingId = source.toString(),
                        input = MeetingReplacementInput(reason = MeetingReplacementReason.REPLACEMENT, scheduledAt = repeatAt),
                    )
                }
            }
        }

        test("quorum relief needs the series switch, and its notice is confirmed once (idempotent, audited)") {
            val s = Scene()
            val source = s.meeting(opened = true)
            val plain =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).replaceMeeting(
                        meetingId = source.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.QUORUM_FAILED,
                                scheduledAt = LocalDateTime(2027, 1, 12, 19, 0),
                            ),
                    )
                }
            trackNew(s.committee)
            plain.quorumRelief shouldBe false
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).confirmQuorumReliefNotice(meetingId = plain.id)
                }
            }
            // enable on a fresh Sitzung
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[quorumReliefOnRepeat] = true } }
            val other = s.meeting(at = LocalDateTime(2026, 12, 22, 19, 0), opened = true)
            val relief =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).replaceMeeting(
                        meetingId = other.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.QUORUM_FAILED,
                                scheduledAt = LocalDateTime(2027, 1, 20, 19, 0),
                            ),
                    )
                }
            trackNew(s.committee)
            val confirmed = kotlinx.coroutines.runBlocking { service(s.lead).confirmQuorumReliefNotice(meetingId = relief.id) }
            confirmed.quorumReliefNoticeConfirmedAt shouldNotBe null
            kotlinx.coroutines.runBlocking { service(s.lead).confirmQuorumReliefNotice(meetingId = relief.id) }
            f
                .audits(
                    type = AuditEntityType.MEETING,
                    entityId = Uuid.parse(relief.id),
                ).count { it.contains("QUORUM_RELIEF_NOTICE_CONFIRMED") } shouldBe
                1
        }

        test("recording a manual invitation of a repeat Sitzung is refused until the lowered-quorum notice is confirmed") {
            val s = Scene()
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[quorumReliefOnRepeat] = true } }
            val source = s.meeting(at = LocalDateTime(2026, 12, 22, 19, 0), opened = true)
            val relief =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).replaceMeeting(
                        meetingId = source.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.QUORUM_FAILED,
                                scheduledAt = LocalDateTime(2027, 1, 20, 19, 0),
                            ),
                    )
                }
            trackNew(s.committee)
            val record = MeetingInvitationRecordInput(channel = MeetingInvitationChannel.POST, sentOn = LocalDate(2026, 12, 1))
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking { service(s.lead).recordMeetingInvitation(meetingId = relief.id, input = record) }
            }.message shouldContain "abgesenkten Beschlussfähigkeit"
            kotlinx.coroutines.runBlocking { service(s.lead).confirmQuorumReliefNotice(meetingId = relief.id) }
            kotlinx.coroutines.runBlocking { service(s.lead).recordMeetingInvitation(meetingId = relief.id, input = record) }
        }

        test("a postponed HELD Sitzung stays HELD, an opened or HELD one cannot be 'replaced', the past and strangers are refused") {
            val s = Scene()
            val held = s.meeting(status = MeetingStatus.HELD)
            val postponed =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).replaceMeeting(
                        meetingId = held.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.POSTPONEMENT,
                                scheduledAt = LocalDateTime(2027, 2, 2, 19, 0),
                                title = "Fortsetzung",
                            ),
                    )
                }
            trackNew(s.committee)
            postponed.title shouldBe "Fortsetzung"
            postponed.creationTrigger shouldBe MeetingCreationTrigger.POSTPONEMENT
            s.row(held)[MeetingTable.status] shouldBe MeetingStatus.HELD
            val held2 = s.meeting(status = MeetingStatus.HELD, at = LocalDateTime(2026, 12, 21, 19, 0))
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).replaceMeeting(
                        meetingId = held2.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.REPLACEMENT,
                                scheduledAt = LocalDateTime(2027, 2, 2, 19, 0),
                            ),
                    )
                }
            }
            val planned = s.meeting(at = LocalDateTime(2026, 12, 23, 19, 0))
            shouldThrow<BadRequestException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).replaceMeeting(
                        meetingId = planned.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.REPLACEMENT,
                                scheduledAt = LocalDateTime(2026, 11, 1, 19, 0),
                            ),
                    )
                }
            }
            shouldThrow<NotFoundException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.outsider,
                    ).replaceMeeting(
                        meetingId = planned.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.REPLACEMENT,
                                scheduledAt = LocalDateTime(2027, 2, 2, 19, 0),
                            ),
                    )
                }
            }
            s.row(planned)[MeetingTable.status] shouldBe MeetingStatus.PLANNED
        }

        // ------------------------------------------------------------------ next meeting decision

        test("next meeting decision: CREATED when none follows, idempotent, refused before the Sitzung is open") {
            val s = Scene()
            val m = s.meeting()
            val proposed = LocalDateTime(2027, 1, 19, 19, 0)
            val itemId =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).addNextMeetingItem(meetingId = m.toString(), input = NextMeetingItemInput(nextSittingAt = proposed))
                }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(s.lead).addNextMeetingItem(meetingId = m.toString(), input = NextMeetingItemInput(nextSittingAt = proposed))
                }
            }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).applyNextMeetingDecision(agendaItemId = itemId)
                }
            }
            transaction { MeetingTable.update({ MeetingTable.id eq m }) { it[openedAt] = now } }
            val result = kotlinx.coroutines.runBlocking { service(s.lead).applyNextMeetingDecision(agendaItemId = itemId) }
            trackNew(s.committee)
            result.outcome shouldBe NextMeetingOutcome.CREATED
            val created = s.row(Uuid.parse(result.meetingId!!))
            created[MeetingTable.trigger] shouldBe MeetingCreationTrigger.NEXT_MEETING_DECISION
            created[MeetingTable.triggerSourceId] shouldBe Uuid.parse(itemId)
            created[MeetingTable.scheduledAt] shouldBe proposed
            created[MeetingTable.noticeDeadline] shouldBe LocalDate(2027, 1, 12)
            val again = kotlinx.coroutines.runBlocking { service(s.lead).applyNextMeetingDecision(agendaItemId = itemId) }
            again shouldBe result
            transaction { MeetingTable.selectAll().where { MeetingTable.triggerSourceId eq Uuid.parse(itemId) }.count() } shouldBe 1L
            transaction {
                AgendaItemTable
                    .selectAll()
                    .where {
                        AgendaItemTable.id eq
                            Uuid.parse(
                                itemId,
                            )
                    }.single()[AgendaItemTable.kind]
            } shouldBe
                AgendaItemKind.NEXT_MEETING
        }

        test("next meeting decision moves a planned follow-up that was not invited, and leaves an invited one alone") {
            val s = Scene()
            val m = s.meeting()
            val follow = s.meeting(at = LocalDateTime(2027, 1, 5, 19, 0))
            transaction { MeetingTable.update({ MeetingTable.id eq m }) { it[openedAt] = now } }
            val proposed = LocalDateTime(2027, 1, 14, 19, 0)
            val item =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).addNextMeetingItem(meetingId = m.toString(), input = NextMeetingItemInput(nextSittingAt = proposed))
                }
            val moved = kotlinx.coroutines.runBlocking { service(s.lead).applyNextMeetingDecision(agendaItemId = item) }
            moved.outcome shouldBe NextMeetingOutcome.MOVED
            moved.meetingId shouldBe follow.toString()
            s.row(follow)[MeetingTable.scheduledAt] shouldBe proposed

            val m2 = s.meeting(at = LocalDateTime(2026, 12, 24, 19, 0))
            val invited = s.meeting(at = LocalDateTime(2027, 3, 5, 19, 0))
            transaction { MeetingTable.update({ MeetingTable.id eq m2 }) { it[openedAt] = now } }
            // the earlier follow-up (2027-01-14) is the target for m2 as well, so mark THAT one as invited
            kotlinx.coroutines.runBlocking {
                service(
                    s.lead,
                ).recordMeetingInvitation(
                    meetingId = follow.toString(),
                    input =
                        network.lapis.cloud.shared.domain
                            .MeetingInvitationRecordInput(channel = MeetingInvitationChannel.EMAIL, sentOn = LocalDate(2026, 12, 1)),
                )
            }
            val item2 =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).addNextMeetingItem(
                        meetingId = m2.toString(),
                        input = NextMeetingItemInput(nextSittingAt = LocalDateTime(2027, 4, 1, 19, 0)),
                    )
                }
            val skipped = kotlinx.coroutines.runBlocking { service(s.lead).applyNextMeetingDecision(agendaItemId = item2) }
            skipped.outcome shouldBe NextMeetingOutcome.SKIPPED_INVITED
            skipped.meetingId shouldBe null
            s.row(follow)[MeetingTable.scheduledAt] shouldBe proposed
            s.row(invited)[MeetingTable.scheduledAt] shouldBe LocalDateTime(2027, 3, 5, 19, 0)
        }

        // ------------------------------------------------------------------ minority request

        test("minority request: quorum frozen at creation, reached by supports, convene only within the deadline, uniform refusals") {
            val s = Scene(seat = 4) // electorate = lead + 4 = 5, 50 % -> 3 supports
            on()
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 50
                    it[minorityDeadlineDays] = 14
                }
            }
            shouldThrow<NotFoundException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.outsider,
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Sondersitzung"))
                }
            }
            val created =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).createMinorityRequest(
                        MinorityRequestInput(committeeId = s.committee.toString(), title = "Sondersitzung", reason = "Weil wichtig"),
                    )
                }
            created.status shouldBe MinorityRequestStatus.OPEN
            created.requiredCount shouldBe 3
            created.electorateCount shouldBe 5
            created.supportCount shouldBe 1
            created.reason shouldBe "Weil wichtig"
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Nochmal"))
                }
            }
            // an outsider does not even learn that it exists
            shouldThrow<NotFoundException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.outsider,
                    ).supportMinorityRequest(requestId = created.id)
                }
            }
            val second = kotlinx.coroutines.runBlocking { service(s.members[1]).supportMinorityRequest(requestId = created.id) }
            second.supportCount shouldBe 2
            second.supportedByMe shouldBe true
            second.reason shouldBe null // a mere supporter does not see the free text
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[1],
                    ).supportMinorityRequest(requestId = created.id)
                }
            }
            val reached = kotlinx.coroutines.runBlocking { service(s.members[2]).supportMinorityRequest(requestId = created.id) }
            reached.status shouldBe MinorityRequestStatus.REACHED
            reached.conveneDeadline shouldBe LocalDate(2026, 12, 15)
            // the slot is free again once reached: the creator may open a new request
            // a later support is refused (no longer collecting)
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[3],
                    ).supportMinorityRequest(requestId = created.id)
                }
            }
            // convene: a plain member may not, the leadership may, but not after the deadline
            shouldThrow<NotFoundException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).conveneMinorityRequest(
                        requestId = created.id,
                        input = MinorityConveneInput(scheduledAt = LocalDateTime(2026, 12, 10, 19, 0)),
                    )
                }
            }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).conveneMinorityRequest(
                        requestId = created.id,
                        input = MinorityConveneInput(scheduledAt = LocalDateTime(2026, 12, 16, 19, 0)),
                    )
                }
            }
            val done =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).conveneMinorityRequest(
                        requestId = created.id,
                        input = MinorityConveneInput(scheduledAt = LocalDateTime(2026, 12, 10, 19, 0)),
                    )
                }
            trackNew(s.committee)
            done.status shouldBe MinorityRequestStatus.FULFILLED
            val meeting = s.row(Uuid.parse(done.fulfilledMeetingId!!))
            meeting[MeetingTable.trigger] shouldBe MeetingCreationTrigger.MINORITY_REQUEST
            meeting[MeetingTable.triggerSourceId] shouldBe Uuid.parse(created.id)
            meeting[MeetingTable.title] shouldBe "Sondersitzung"
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.lead,
                    ).conveneMinorityRequest(
                        requestId = created.id,
                        input = MinorityConveneInput(scheduledAt = LocalDateTime(2026, 12, 11, 19, 0)),
                    )
                }
            }
            val audits = f.audits(type = AuditEntityType.MEETING_MINORITY_REQUEST, entityId = Uuid.parse(created.id))
            audits.size shouldBe 5 // CREATED, SUPPORTED x2, REACHED, CONVENED
            audits.joinToString() shouldNotContain "Weil wichtig"
            audits.joinToString() shouldNotContain "Sondersitzung"
        }

        test("minority requests are refused without a configuration or with the instance switch off") {
            val s = Scene()
            on()
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "X"))
                }
            }
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 10
                    it[minorityDeadlineDays] =
                        7
                }
            }
            transaction { MeetingSeriesSwitch.set(false) }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "X"))
                }
            }
        }

        test(
            "the poller expires an old OPEN request and marks a REACHED one near its deadline exactly once; a withdrawn request frees the slot",
        ) {
            val s = Scene(seat = 9)
            on()
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 30
                    it[minorityDeadlineDays] = 5
                }
            }
            val open =
                kotlinx.coroutines.runBlocking {
                    service(s.members[0]).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Alt"))
                }
            val withdrawn =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[1],
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Zurück"))
                }
            kotlinx.coroutines.runBlocking { service(s.members[1]).withdrawMinorityRequest(requestId = withdrawn.id) }
            kotlinx.coroutines.runBlocking {
                service(s.members[1]).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Neu"))
            } // slot is free again
            // make the first one old enough to expire
            transaction {
                MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq Uuid.parse(open.id) }) {
                    it[expiresOn] =
                        LocalDate(2026, 11, 1)
                }
            }
            val poller =
                MeetingSeriesPoller(config = MeetingSeriesConfig.load { null }, mailer = RecordingReminderMailer(), clock = { now })
            poller.tick()
            poller.tick()
            val list = kotlinx.coroutines.runBlocking { service(s.lead).listMinorityRequests(committeeId = s.committee.toString()) }
            list.first { it.id == open.id }.status shouldBe MinorityRequestStatus.EXPIRED
            list.first { it.id == withdrawn.id }.status shouldBe MinorityRequestStatus.WITHDRAWN
            f
                .audits(
                    type = AuditEntityType.MEETING_MINORITY_REQUEST,
                    entityId = Uuid.parse(open.id),
                ).count { it.contains("EXPIRED") } shouldBe
                1
            // a REACHED request (3 of 10 needed) with a near deadline gets one mark
            val near =
                kotlinx.coroutines.runBlocking {
                    service(s.members[2]).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Bald"))
                }
            kotlinx.coroutines.runBlocking { service(s.members[3]).supportMinorityRequest(requestId = near.id) }
            val reached = kotlinx.coroutines.runBlocking { service(s.members[4]).supportMinorityRequest(requestId = near.id) }
            reached.status shouldBe MinorityRequestStatus.REACHED
            poller.tick()
            poller.tick()
            f
                .audits(
                    type = AuditEntityType.MEETING_MINORITY_REQUEST,
                    entityId = Uuid.parse(near.id),
                ).count { it.contains("REMINDER_MARKED") } shouldBe
                1
            transaction {
                MeetingMinorityRequestTable
                    .selectAll()
                    .where {
                        MeetingMinorityRequestTable.id eq Uuid.parse(near.id)
                    }.single()[MeetingMinorityRequestTable.reminderSentAt]
            } shouldNotBe null
        }

        // ------------------------------------------------------------------ security follow-ups (wave 3 audit)

        test("a failed quorum needs a sitting that took place: a never-opened PLANNED Sitzung is refused, an opened one is accepted") {
            val s = Scene()
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[quorumReliefOnRepeat] = true } }
            val future = s.meeting()
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(s.lead).replaceMeeting(
                        meetingId = future.toString(),
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.QUORUM_FAILED,
                                scheduledAt = LocalDateTime(2027, 1, 12, 19, 0),
                            ),
                    )
                }
            }
            s.row(future)[MeetingTable.status] shouldBe MeetingStatus.PLANNED
            val opened = s.meeting(at = LocalDateTime(2026, 12, 22, 19, 0), opened = true)
            kotlinx.coroutines.runBlocking {
                service(s.lead).replaceMeeting(
                    meetingId = opened.toString(),
                    input =
                        MeetingReplacementInput(
                            reason = MeetingReplacementReason.QUORUM_FAILED,
                            scheduledAt = LocalDateTime(2027, 1, 12, 19, 0),
                        ),
                )
            }
            trackNew(s.committee)
        }

        test(
            "a Sitzung demanded by a minority stays bound to the convene deadline: move, replacement and cancellation are refused beyond it",
        ) {
            val s = Scene(seat = 2)
            on()
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 10
                    it[minorityDeadlineDays] = 14
                }
            }
            val req =
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Pflicht"))
                }
            req.status shouldBe MinorityRequestStatus.REACHED // 1 of 1 needed
            val deadline = req.conveneDeadline!!
            val done =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).conveneMinorityRequest(
                        requestId = req.id,
                        input = MinorityConveneInput(scheduledAt = LocalDateTime(2026, 12, 10, 19, 0)),
                    )
                }
            trackNew(s.committee)
            val meetingId = done.fulfilledMeetingId!!
            val beyond = LocalDateTime(2027, 3, 1, 19, 0)
            (deadline < beyond.date) shouldBe true
            // (a) updateMeeting beyond the deadline
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(s.lead).updateMeeting(
                        meetingId = meetingId,
                        input =
                            network.lapis.cloud.shared.domain.MeetingUpdateInput(
                                title = "Pflicht",
                                scheduledAt = beyond,
                                location = null,
                                format = s.row(Uuid.parse(meetingId))[MeetingTable.format],
                            ),
                    )
                }
            }
            // (b) next-meeting MOVE is refused beyond it
            val holder = s.meeting(at = LocalDateTime(2026, 12, 8, 19, 0), agenda = emptyList(), opened = true)
            val item =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).addNextMeetingItem(
                        meetingId = holder.toString(),
                        input = NextMeetingItemInput(nextSittingAt = LocalDateTime(2026, 12, 9, 19, 0)),
                    )
                }
            transaction { AgendaItemTable.update({ AgendaItemTable.id eq Uuid.parse(item) }) { it[nextMeetingAt] = beyond } }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking { service(s.lead).applyNextMeetingDecision(agendaItemId = item) }
            }
            // (c) replacement beyond the deadline is refused, within it accepted
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(s.lead).replaceMeeting(
                        meetingId = meetingId,
                        input = MeetingReplacementInput(reason = MeetingReplacementReason.REPLACEMENT, scheduledAt = beyond),
                    )
                }
            }
            // (d) plain cancellation (GovernanceService.updateMeetingStatus uses this guard) is refused
            shouldThrow<ConflictException> {
                transaction { MeetingMinorityOperations.assertNotCancellable(s.row(Uuid.parse(meetingId))) }
            }
            s.row(Uuid.parse(meetingId))[MeetingTable.status] shouldBe MeetingStatus.PLANNED
            val ok =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).replaceMeeting(
                        meetingId = meetingId,
                        input =
                            MeetingReplacementInput(
                                reason = MeetingReplacementReason.REPLACEMENT,
                                scheduledAt = LocalDateTime(2026, 12, 11, 19, 0),
                            ),
                    )
                }
            trackNew(s.committee)
            // the replacement inherits the binding
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(s.lead).updateMeeting(
                        meetingId = ok.id,
                        input =
                            network.lapis.cloud.shared.domain.MeetingUpdateInput(
                                title = "Pflicht",
                                scheduledAt = beyond,
                                location = null,
                                format = s.row(Uuid.parse(ok.id))[MeetingTable.format],
                            ),
                    )
                }
            }
        }

        test("the minority binding survives a long replacement chain and cannot be shed via HELD without opening") {
            val s = Scene(seat = 2)
            on()
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 10
                    it[minorityDeadlineDays] = 14
                }
            }
            val req =
                kotlinx.coroutines.runBlocking {
                    service(s.members[0]).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "Kette"))
                }
            val done =
                kotlinx.coroutines.runBlocking {
                    service(s.lead).conveneMinorityRequest(
                        requestId = req.id,
                        input = MinorityConveneInput(scheduledAt = LocalDateTime(2026, 12, 10, 19, 0)),
                    )
                }
            var currentId = done.fulfilledMeetingId!!
            // PLANNED -> HELD without opening is refused for a minority Sitzung
            shouldThrow<ConflictException> {
                transaction { MeetingMinorityOperations.assertNotMarkedHeldUnopened(s.row(Uuid.parse(currentId))) }
            }
            repeat(10) { i ->
                currentId =
                    kotlinx.coroutines
                        .runBlocking {
                            service(s.lead).replaceMeeting(
                                meetingId = currentId,
                                input =
                                    MeetingReplacementInput(
                                        reason = MeetingReplacementReason.REPLACEMENT,
                                        scheduledAt = LocalDateTime(2026, 12, 11 + (i % 3), 19, 0),
                                    ),
                            )
                        }.id
            }
            trackNew(s.committee)
            val beyond = LocalDateTime(2027, 3, 1, 19, 0)
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(s.lead).updateMeeting(
                        meetingId = currentId,
                        input =
                            network.lapis.cloud.shared.domain.MeetingUpdateInput(
                                title = "Kette",
                                scheduledAt = beyond,
                                location = null,
                                format = s.row(Uuid.parse(currentId))[MeetingTable.format],
                            ),
                    )
                }
            }
            shouldThrow<ConflictException> {
                transaction { MeetingMinorityOperations.assertNotCancellable(s.row(Uuid.parse(currentId))) }
            }
            // a legacy HELD-but-never-opened Sitzung still cannot be cancelled
            transaction { MeetingTable.update({ MeetingTable.id eq Uuid.parse(currentId) }) { it[status] = MeetingStatus.HELD } }
            shouldThrow<ConflictException> {
                transaction { MeetingMinorityOperations.assertNotCancellable(s.row(Uuid.parse(currentId))) }
            }
        }

        test("a member can only create a limited number of minority requests per period, withdrawn ones included") {
            val s = Scene(seat = 2)
            on()
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 50
                    it[minorityDeadlineDays] = 14
                }
            }
            repeat(MINORITY_QUOTA_PER_PERIOD) { i ->
                val r =
                    kotlinx.coroutines.runBlocking {
                        service(
                            s.members[0],
                        ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "R$i"))
                    }
                kotlinx.coroutines.runBlocking { service(s.members[0]).withdrawMinorityRequest(requestId = r.id) }
            }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking {
                    service(
                        s.members[0],
                    ).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "zu viel"))
                }
            }
            // another member is unaffected
            kotlinx.coroutines.runBlocking {
                service(s.members[1]).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "andere"))
            }
        }

        test("deleting a series that only has minority requests is a conflict, not a server error") {
            val s = Scene(seat = 2)
            on()
            transaction {
                MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) {
                    it[minorityQuorumPercent] = 50
                    it[minorityDeadlineDays] = 14
                }
            }
            kotlinx.coroutines.runBlocking {
                service(s.members[0]).createMinorityRequest(MinorityRequestInput(committeeId = s.committee.toString(), title = "X"))
            }
            shouldThrow<ConflictException> {
                kotlinx.coroutines.runBlocking { service(s.lead).deleteMeetingSeries(seriesId = s.series.toString()) }
            }
        }

        // ------------------------------------------------------------------ term election lead

        test(
            "the term-election item is added once per term end to the next planned Sitzung before it, only when the lead time is reached",
        ) {
            val s = Scene()
            on()
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[termElectionLeadDays] = 30 } }
            val m = s.meeting(at = LocalDateTime(2026, 12, 20, 19, 0), agenda = listOf("TOP A"))
            val poller =
                MeetingSeriesPoller(config = MeetingSeriesConfig.load { null }, mailer = RecordingReminderMailer(), clock = { now })
            // no seat ends within 30 days: nothing happens
            transaction {
                CommitteeMembershipTable.update({ CommitteeMembershipTable.committeeId eq s.committee }) {
                    it[until] =
                        LocalDate(2027, 6, 30)
                }
            }
            poller.tick()
            transaction { AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq m }.count() } shouldBe 1L
            // a term ends on 2026-12-25 -> within the lead time, the Sitzung of 2026-12-20 is before it
            transaction {
                CommitteeMembershipTable.update({ CommitteeMembershipTable.memberId eq s.members[0].memberId }) {
                    it[until] =
                        LocalDate(2026, 12, 25)
                }
            }
            poller.tick()
            poller.tick()
            val items =
                transaction {
                    AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq m }.map {
                        it[AgendaItemTable.kind] to
                            it[AgendaItemTable.title]
                    }
                }
            items shouldHaveSize 2
            items.count { it.first == AgendaItemKind.ELECTION_PREP } shouldBe 1
            items.first { it.first == AgendaItemKind.ELECTION_PREP }.second shouldContain "25.12.2026"
            transaction {
                MeetingSeriesTermNoticeTable.selectAll().where { MeetingSeriesTermNoticeTable.seriesId eq s.series }.count()
            } shouldBe
                1L
        }

        test("the term-election item waits for a suitable Sitzung instead of being lost") {
            val s = Scene()
            on()
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[termElectionLeadDays] = 30 } }
            transaction {
                CommitteeMembershipTable.update({ CommitteeMembershipTable.memberId eq s.members[0].memberId }) {
                    it[until] =
                        LocalDate(2026, 12, 25)
                }
            }
            val poller =
                MeetingSeriesPoller(config = MeetingSeriesConfig.load { null }, mailer = RecordingReminderMailer(), clock = { now })
            poller.tick()
            transaction {
                MeetingSeriesTermNoticeTable.selectAll().where { MeetingSeriesTermNoticeTable.seriesId eq s.series }.count()
            } shouldBe
                0L
            // a Sitzung AFTER the term end does not qualify either
            val late = s.meeting(at = LocalDateTime(2027, 1, 10, 19, 0), agenda = emptyList())
            poller.tick()
            transaction { AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq late }.count() } shouldBe 0L
            val ok = s.meeting(at = LocalDateTime(2026, 12, 22, 19, 0), agenda = emptyList())
            poller.tick()
            transaction { AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq ok }.count() } shouldBe 1L
        }
    })
