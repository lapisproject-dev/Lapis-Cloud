package network.lapis.cloud.server.governance.series

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.rpc.MeetingSeriesService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationChannel
import network.lapis.cloud.shared.domain.MeetingInvitationRecordInput
import network.lapis.cloud.shared.domain.MeetingSeriesInput
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MonthlyWeekdayRule
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.372 -- [MeetingSeriesService]: rights (uniform "not found"), the instance switch, the one-series rule, validation, lifecycle, Sitzung change, invitation record. */
class MeetingSeriesServiceTest :
    FunSpec({
        val f = SeriesFixture()
        val now = LocalDateTime(2026, 12, 1, 12, 0)
        val start = LocalDateTime(2027, 1, 5, 19, 0) // a Tuesday, in the future of [now]

        beforeSpec { DatabaseConfig.connect() }
        afterTest { transaction { MeetingSeriesSwitch.set(false) } }
        afterSpec { f.cleanup() }

        fun service(
            who: CurrentMember,
            limiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
        ) = MeetingSeriesService(memberSource = { who }, rateLimiter = limiter, clock = { now })

        fun input(
            committee: Uuid,
            title: String = "Vorstandssitzung",
            chair: Uuid? = null,
        ) = MeetingSeriesInput(
            committeeId = committee.toString(),
            titleTemplate = title,
            rule = RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(RecurrenceWeekday.TU)),
            dtstart = start,
            leadDays = 14,
            noticeDays = 7,
            reminderDays = 3,
            defaultFormat = MeetingFormat.IN_PERSON,
            defaultChairMemberId = chair?.toString(),
        )

        fun on() = transaction { MeetingSeriesSwitch.set(true) }

        class Scene {
            val committee = f.fx.newCommittee()
            val lead = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.CHAIR) }
            val secretary = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.SECRETARY) }
            val outsider = f.fx.newMember()
            val foreignLead =
                f.fx.newMember().also { f.fx.seat(member = it, committee = f.fx.newCommittee(), role = CommitteeRole.CHAIR) }
        }

        test("a series cannot be created while the instance switch is off") {
            val s = Scene()
            val ex = shouldThrow<ConflictException> { service(s.lead).createMeetingSeries(input(s.committee)) }
            ex.message shouldContain "ausgeschaltet"
        }

        test("rights: leadership creates and reads; the secretary reads but may not write; everybody else gets the same 'not found'") {
            on()
            val s = Scene()
            val created = service(s.lead).createMeetingSeries(input(s.committee))
            created.status shouldBe MeetingSeriesStatus.ACTIVE
            created.rule.frequency shouldBe RecurrenceFrequency.WEEKLY
            created.nextSlot shouldBe start
            created.ruleSentence shouldBe "Wöchentlich am Dienstag, 19:00 Uhr"
            service(s.secretary).getMeetingSeries(created.id).id shouldBe created.id
            service(s.secretary).listMeetingSeries(s.committee.toString()) shouldHaveSize 1
            shouldThrow<ForbiddenException> { service(s.secretary).pauseMeetingSeries(created.id) }
            val unknown = shouldThrow<NotFoundException> { service(s.outsider).getMeetingSeries(Uuid.random().toString()) }
            val foreign = shouldThrow<NotFoundException> { service(s.outsider).getMeetingSeries(created.id) }
            val foreignLead = shouldThrow<NotFoundException> { service(s.foreignLead).pauseMeetingSeries(created.id) }
            foreign.message shouldBe unknown.message
            foreignLead.message shouldBe unknown.message
            shouldThrow<NotFoundException> { service(s.outsider).listMeetingSeries(s.committee.toString()) }
            shouldThrow<NotFoundException> { service(s.outsider).getMeetingSeries("not-a-uuid") }
            // the one create is audited, without the title
            val audit = f.audits(type = AuditEntityType.MEETING_SERIES, entityId = Uuid.parse(created.id))
            audit shouldHaveSize 1
            audit.single() shouldNotContain "Vorstandssitzung"
            f.seriesIds += Uuid.parse(created.id)
        }

        test("wave-3 settings: create persists them into the DTO, update replaces them, and the ranges are validated") {
            on()
            val s = Scene()
            val full =
                input(
                    s.committee,
                ).copy(minorityQuorumPercent = 30, minorityDeadlineDays = 14, termElectionLeadDays = 60, quorumReliefOnRepeat = true)
            val created = service(s.lead).createMeetingSeries(full)
            f.seriesIds += Uuid.parse(created.id)
            created.minorityQuorumPercent shouldBe 30
            created.minorityDeadlineDays shouldBe 14
            created.termElectionLeadDays shouldBe 60
            created.quorumReliefOnRepeat shouldBe true
            service(s.lead).getMeetingSeries(created.id).termElectionLeadDays shouldBe 60
            // a save that carries the values through keeps them; one that omits them resets them (the client must carry them)
            service(
                s.lead,
            ).updateMeetingSeries(seriesId = created.id, input = full.copy(defaultLocation = "Raum 2")).minorityQuorumPercent shouldBe
                30
            val reset = service(s.lead).updateMeetingSeries(seriesId = created.id, input = input(s.committee))
            reset.minorityQuorumPercent shouldBe null
            reset.quorumReliefOnRepeat shouldBe false
            val other = Scene()

            suspend fun refused(change: MeetingSeriesInput) =
                shouldThrow<BadRequestException> { service(other.lead).createMeetingSeries(change) }
            val base = input(other.committee)
            refused(base.copy(minorityQuorumPercent = 30))
            refused(base.copy(minorityDeadlineDays = 14))
            refused(base.copy(minorityQuorumPercent = 0, minorityDeadlineDays = 14))
            refused(base.copy(minorityQuorumPercent = 101, minorityDeadlineDays = 14))
            refused(base.copy(minorityQuorumPercent = 30, minorityDeadlineDays = 0))
            refused(base.copy(minorityQuorumPercent = 30, minorityDeadlineDays = 181))
            refused(base.copy(termElectionLeadDays = 6))
            refused(base.copy(termElectionLeadDays = 366))
            val edge =
                service(other.lead).createMeetingSeries(
                    base.copy(minorityQuorumPercent = 100, minorityDeadlineDays = 180, termElectionLeadDays = 7),
                )
            f.seriesIds += Uuid.parse(edge.id)
            edge.minorityQuorumPercent shouldBe 100
            edge.termElectionLeadDays shouldBe 7
        }

        test("ruleSentence: monthly rule (first Tuesday) and biweekly rule come out as the German sentence with the time of day") {
            on()
            val monthly = Scene()
            val m =
                service(monthly.lead).createMeetingSeries(
                    input(monthly.committee).copy(
                        rule =
                            RecurrenceRuleInput(
                                frequency = RecurrenceFrequency.MONTHLY,
                                byMonthlyWeekday = MonthlyWeekdayRule(ordinal = 1, weekday = RecurrenceWeekday.TU),
                            ),
                        noticeDays = null,
                    ),
                )
            f.seriesIds += Uuid.parse(m.id)
            m.ruleSentence shouldBe "Monatlich am ersten Dienstag, 19:00 Uhr"
            val biweekly = Scene()
            val b =
                service(biweekly.lead).createMeetingSeries(
                    input(biweekly.committee).copy(
                        rule =
                            RecurrenceRuleInput(
                                frequency = RecurrenceFrequency.WEEKLY,
                                interval = 2,
                                byWeekdays = setOf(RecurrenceWeekday.TU),
                            ),
                        noticeDays = null,
                    ),
                )
            f.seriesIds += Uuid.parse(b.id)
            b.ruleSentence shouldBe "Alle 2 Wochen am Dienstag, 19:00 Uhr"
        }

        test("only one non-ended series per committee; after the end a new one is allowed") {
            on()
            val s = Scene()
            val first = service(s.lead).createMeetingSeries(input(s.committee))
            f.seriesIds += Uuid.parse(first.id)
            shouldThrow<ConflictException> { service(s.lead).createMeetingSeries(input(s.committee)) }
            service(s.lead).endMeetingSeries(first.id).status shouldBe MeetingSeriesStatus.ENDED
            val second = service(s.lead).createMeetingSeries(input(s.committee))
            f.seriesIds += Uuid.parse(second.id)
            // an ended series is final
            shouldThrow<ConflictException> { service(s.lead).resumeMeetingSeries(first.id) }
            shouldThrow<ConflictException> { service(s.lead).updateMeetingSeries(seriesId = first.id, input = input(s.committee)) }
        }

        test(
            "validation: bound in the rule, start in the past, start that is no occurrence, lead/notice, unknown or inactive default chair",
        ) {
            on()
            val s = Scene()
            val svc = service(s.lead)
            val withCount = input(s.committee).copy(rule = input(s.committee).rule.copy(count = 5))
            shouldThrow<BadRequestException> { svc.createMeetingSeries(withCount) }
            shouldThrow<BadRequestException> {
                svc.createMeetingSeries(
                    input(s.committee).copy(dtstart = LocalDateTime(2026, 1, 6, 19, 0)),
                )
            }
            shouldThrow<BadRequestException> {
                svc.createMeetingSeries(
                    input(s.committee).copy(dtstart = LocalDateTime(2027, 1, 4, 19, 0)),
                )
            }
            shouldThrow<BadRequestException> { svc.createMeetingSeries(input(s.committee).copy(leadDays = 0)) }
            shouldThrow<BadRequestException> { svc.createMeetingSeries(input(s.committee).copy(noticeDays = 91)) }
            shouldThrow<BadRequestException> { svc.createMeetingSeries(input(s.committee).copy(noticeDays = 20, leadDays = 14)) }
            shouldThrow<BadRequestException> { svc.createMeetingSeries(input(s.committee).copy(endsOn = LocalDate(2027, 1, 1))) }
            val gone = f.fx.newMember(status = MemberStatus.WITHDRAWN)
            val inactive = shouldThrow<ConflictException> { svc.createMeetingSeries(input(s.committee, chair = gone.memberId)) }
            val unknown = shouldThrow<ConflictException> { svc.createMeetingSeries(input(s.committee, chair = Uuid.random())) }
            inactive.message shouldBe unknown.message
            inactive.message!! shouldNotContain gone.memberId.toString()
            f.audits(type = AuditEntityType.MEETING_SERIES, entityId = Uuid.random()) shouldHaveSize 0
        }

        test("a notice period longer than the shortest distance between two Sitzungen is refused (weekly: 7 days)") {
            on()
            val s = Scene()
            val svc = service(s.lead)
            val ex = shouldThrow<BadRequestException> { svc.createMeetingSeries(input(s.committee).copy(noticeDays = 8, leadDays = 14)) }
            ex.message shouldContain "7 Tage"
            val created = svc.createMeetingSeries(input(s.committee).copy(noticeDays = 7, leadDays = 14))
            f.seriesIds += Uuid.parse(created.id)
            created.noticeDays shouldBe 7
        }

        test("pause, resume, template items, update and delete") {
            on()
            val s = Scene()
            val svc = service(s.lead)
            val created = svc.createMeetingSeries(input(s.committee))
            val id = created.id
            svc.pauseMeetingSeries(id).status shouldBe MeetingSeriesStatus.PAUSED
            svc.pauseMeetingSeries(id).status shouldBe MeetingSeriesStatus.PAUSED // idempotent, no second audit entry
            svc.resumeMeetingSeries(id).status shouldBe MeetingSeriesStatus.ACTIVE
            val withItems =
                svc.setMeetingSeriesTemplateItems(
                    seriesId = id,
                    items =
                        listOf(
                            MeetingSeriesTemplateItemInput(title = "Begrüßung"),
                            MeetingSeriesTemplateItemInput(title = "Berichte", description = "kurz"),
                        ),
                )
            withItems.templateItems.map { it.position to it.title } shouldBe listOf(1 to "Begrüßung", 2 to "Berichte")
            svc
                .setMeetingSeriesTemplateItems(
                    seriesId = id,
                    items = listOf(MeetingSeriesTemplateItemInput(title = "Nur einer")),
                ).templateItems shouldHaveSize
                1
            shouldThrow<BadRequestException> {
                svc.setMeetingSeriesTemplateItems(seriesId = id, items = List(31) { MeetingSeriesTemplateItemInput(title = "P$it") })
            }
            shouldThrow<BadRequestException> {
                svc.setMeetingSeriesTemplateItems(seriesId = id, items = listOf(MeetingSeriesTemplateItemInput(title = "  ")))
            }
            val updated = svc.updateMeetingSeries(seriesId = id, input = input(s.committee, title = "Neuer Titel"))
            updated.titleTemplate shouldBe "Neuer Titel"
            shouldThrow<BadRequestException> {
                svc.updateMeetingSeries(seriesId = id, input = input(f.fx.newCommittee()))
            } // the committee never changes
            val kinds =
                f
                    .audits(
                        type = AuditEntityType.MEETING_SERIES,
                        entityId = Uuid.parse(id),
                    ).map { Regex("\"kind\":\"(\\w+)\"").find(it)!!.groupValues[1] }
            kinds shouldBe listOf("CREATED", "PAUSED", "RESUMED", "TEMPLATE_UPDATED", "TEMPLATE_UPDATED", "UPDATED")
            svc.deleteMeetingSeries(id)
            shouldThrow<NotFoundException> { svc.getMeetingSeries(id) }
            f.audits(type = AuditEntityType.MEETING_SERIES, entityId = Uuid.parse(id)).last() shouldContain "DELETED"
        }

        test("a series that already has Sitzungen cannot be deleted, only ended") {
            on()
            val s = Scene()
            val svc = service(s.lead)
            val id = svc.createMeetingSeries(input(s.committee)).id
            f.seriesIds += Uuid.parse(id)
            MeetingSeriesPlanner.planOne(seriesId = Uuid.parse(id), systemNow = LocalDateTime(2026, 12, 22, 12, 0))
            shouldThrow<ConflictException> { svc.deleteMeetingSeries(id) }
        }

        test("the write rate limit applies: the 11th write of one member is refused") {
            on()
            val s = Scene()
            val svc = service(s.lead, FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes))
            val id = svc.createMeetingSeries(input(s.committee)).id
            f.seriesIds += Uuid.parse(id)
            repeat(9) { svc.setMeetingSeriesTemplateItems(seriesId = id, items = emptyList()) }
            shouldThrow<RateLimitedException> { svc.setMeetingSeriesTemplateItems(seriesId = id, items = emptyList()) }
            // reading is not throttled
            svc.getMeetingSeries(id).id shouldBe id
        }

        test("updateMeeting: a planned Sitzung can be changed, the deadline moves with the date, the audit names the fields only") {
            on()
            val s = Scene()
            val (meetingId, _) = f.fx.newMeeting(committee = s.committee, at = LocalDateTime(2027, 3, 2, 19, 0))
            transaction {
                MeetingTable.update({ MeetingTable.id eq meetingId }) { it[noticeDeadline] = LocalDate(2027, 2, 23) }
            }
            val svc = service(s.secretary) // recording rights are enough to change a Sitzung
            val result =
                svc.updateMeeting(
                    meetingId = meetingId.toString(),
                    input =
                        MeetingUpdateInput(
                            title = "Verschoben",
                            scheduledAt = LocalDateTime(2027, 3, 9, 19, 0),
                            location = "Saal",
                            format = MeetingFormat.HYBRID,
                        ),
                )
            result.meeting.title shouldBe "Verschoben"
            result.meeting.scheduledAt shouldBe LocalDateTime(2027, 3, 9, 19, 0)
            result.meeting.noticeDeadline shouldBe LocalDate(2027, 3, 2)
            result.linkedEventDiffers shouldBe false
            val audit = f.audits(type = AuditEntityType.MEETING, entityId = meetingId).single()
            audit shouldContain "\"changedFields\":[\"title\",\"scheduledAt\",\"location\",\"format\"]"
            audit shouldNotContain "Verschoben"
            audit shouldNotContain "Saal"
            // nothing changed -> no second audit entry
            svc.updateMeeting(
                meetingId = meetingId.toString(),
                input =
                    MeetingUpdateInput(
                        title = "Verschoben",
                        scheduledAt = LocalDateTime(2027, 3, 9, 19, 0),
                        location = "Saal",
                        format = MeetingFormat.HYBRID,
                    ),
            )
            f.audits(type = AuditEntityType.MEETING, entityId = meetingId) shouldHaveSize 1
            f.setMeetingStatus(meetingId = meetingId, status = MeetingStatus.HELD)
            shouldThrow<ConflictException> {
                svc.updateMeeting(
                    meetingId = meetingId.toString(),
                    input =
                        MeetingUpdateInput(
                            title = "X",
                            scheduledAt = LocalDateTime(2027, 3, 9, 19, 0),
                            location = null,
                            format = MeetingFormat.ONLINE,
                        ),
                )
            }
            shouldThrow<NotFoundException> {
                service(
                    s.outsider,
                ).updateMeeting(
                    meetingId = meetingId.toString(),
                    input =
                        MeetingUpdateInput(
                            title = "X",
                            scheduledAt = LocalDateTime(2027, 3, 9, 19, 0),
                            location = null,
                            format = MeetingFormat.ONLINE,
                        ),
                )
            }
        }

        test("invitation record: set, overwritten, cleared; not in the future; only for planned Sitzungen; audited") {
            val s = Scene()
            val (meetingId, _) = f.fx.newMeeting(committee = s.committee, at = LocalDateTime(2027, 3, 2, 19, 0))
            val svc = service(s.secretary) // the record also works without the series switch and for manual Sitzungen
            val first =
                svc.recordMeetingInvitation(
                    meetingId = meetingId.toString(),
                    input = MeetingInvitationRecordInput(channel = MeetingInvitationChannel.EMAIL, sentOn = LocalDate(2026, 11, 30)),
                )
            first.invitationChannel shouldBe MeetingInvitationChannel.EMAIL
            first.invitationSentOn shouldBe LocalDate(2026, 11, 30)
            first.invitationConfirmedById shouldBe s.secretary.memberId.toString()
            val second =
                svc.recordMeetingInvitation(
                    meetingId = meetingId.toString(),
                    input = MeetingInvitationRecordInput(channel = MeetingInvitationChannel.POST, sentOn = LocalDate(2026, 12, 1)),
                )
            second.invitationChannel shouldBe MeetingInvitationChannel.POST
            shouldThrow<BadRequestException> {
                svc.recordMeetingInvitation(
                    meetingId = meetingId.toString(),
                    input = MeetingInvitationRecordInput(channel = MeetingInvitationChannel.PDF, sentOn = LocalDate(2027, 1, 1)),
                )
            }
            val cleared = svc.clearMeetingInvitationRecord(meetingId.toString())
            cleared.invitationConfirmedAt shouldBe null
            cleared.invitationSentOn shouldBe null
            val kinds =
                f
                    .audits(
                        type = AuditEntityType.MEETING,
                        entityId = meetingId,
                    ).map { Regex("\"kind\":\"(\\w+)\"").find(it)!!.groupValues[1] }
            kinds shouldBe listOf("INVITATION_RECORDED", "INVITATION_RECORDED", "INVITATION_RECORD_CLEARED")
            shouldThrow<NotFoundException> {
                service(
                    s.outsider,
                ).recordMeetingInvitation(
                    meetingId = meetingId.toString(),
                    input = MeetingInvitationRecordInput(channel = MeetingInvitationChannel.PDF, sentOn = LocalDate(2026, 12, 1)),
                )
            }
            f.setMeetingStatus(meetingId = meetingId, status = MeetingStatus.CANCELLED)
            shouldThrow<ConflictException> {
                svc.recordMeetingInvitation(
                    meetingId = meetingId.toString(),
                    input = MeetingInvitationRecordInput(channel = MeetingInvitationChannel.PDF, sentOn = LocalDate(2026, 12, 1)),
                )
            }
            transaction { MeetingTable.selectAll().where { MeetingTable.id eq meetingId }.count() } shouldBe 1
            (s.lead.role == AccountRole.MEMBER) shouldBe true
        }
    })
