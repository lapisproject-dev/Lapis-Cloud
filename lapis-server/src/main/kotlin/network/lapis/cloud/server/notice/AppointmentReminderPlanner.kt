package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.db.generated.EventVolunteerShiftTable
import network.lapis.cloud.server.db.generated.EventVolunteerSignupTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.rpc.eligibleMemberIds
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.EventRegistrationStatus
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVolunteerShiftStatus
import network.lapis.cloud.shared.domain.EventVolunteerSignupStatus
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- plans the reminders of meetings, events and shifts for starts between 2 and 24 hours ahead. A reference only counts for
 * somebody who was part of it before `start - 24 h` (a later newcomer gets no reminder); the slot is the start itself, so a move creates a
 * new reminder. All times of the three subjects are wall-clock (class B). Every subject of the window is visited in every pass, without a
 * page limit: a planned one stays in the window, so a limit would serve the same page again and never the rest.
 */
internal object AppointmentReminderPlanner {
    private val FROM = 24.hours
    private val UNTIL = 2.hours
    private const val CHUNK = 500

    fun planInTx(
        wallNow: LocalDateTime,
        now: LocalDateTime,
    ) {
        meetings(wallNow = wallNow, now = now)
        events(wallNow = wallNow, now = now)
        shifts(wallNow = wallNow, now = now)
    }

    /** `stamp` (class A) happened before `start - 24 h` (class B). */
    fun existedInTime(
        stamp: LocalDateTime,
        start: LocalDateTime,
    ): Boolean = OrganizationTimeZone.wallNowOf(stamp).plusWall(FROM) <= start

    private fun meetings(
        wallNow: LocalDateTime,
        now: LocalDateTime,
    ) {
        MeetingTable
            .select(MeetingTable.id, MeetingTable.scheduledAt, MeetingTable.committeeId)
            .where {
                (MeetingTable.status eq MeetingStatus.PLANNED) and
                    (MeetingTable.scheduledAt greaterEq wallNow.plusWall(UNTIL)) and
                    (MeetingTable.scheduledAt lessEq wallNow.plusWall(FROM))
            }.toList()
            .forEach { row ->
                val meetingId = row[MeetingTable.id]
                val start = row[MeetingTable.scheduledAt]
                val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq row[MeetingTable.committeeId] }.single()
                val declined = MeetingRsvpStore.answersOf(meetingId).filterValues { it == MeetingRsvpAnswer.NO }.keys
                val audience = eligibleMemberIds(committeeRow = committee, scheduledDate = start.date) - declined
                val active =
                    audience.chunked(CHUNK).flatMap { chunk ->
                        MemberTable
                            .select(MemberTable.id)
                            .where {
                                (MemberTable.id inList chunk) and
                                    (MemberTable.status eq MemberStatus.ACTIVE) and
                                    MemberTable.anonymizedAt.isNull()
                            }.map { it[MemberTable.id] }
                    }
                NoticeDeliveryStore.insertIfAbsentInTx(
                    notices =
                        active.map {
                            NewNotice(
                                kind = NoticeKind.MEETING_REMINDER,
                                decisionKind = null,
                                refId = meetingId,
                                refSlot = start.toString(),
                                memberId = it,
                            )
                        },
                    now = now,
                )
            }
    }

    private fun events(
        wallNow: LocalDateTime,
        now: LocalDateTime,
    ) {
        EventTable
            .select(EventTable.id, EventTable.startsAt)
            .where {
                (EventTable.status eq EventStatus.PUBLISHED) and
                    (EventTable.startsAt greaterEq wallNow.plusWall(UNTIL)) and
                    (EventTable.startsAt lessEq wallNow.plusWall(FROM))
            }.toList()
            .forEach { event ->
                val eventId = event[EventTable.id]
                val start = event[EventTable.startsAt]
                val notices =
                    EventRegistrationTable
                        .selectAll()
                        .where {
                            (EventRegistrationTable.eventId eq eventId) and
                                (EventRegistrationTable.status eq EventRegistrationStatus.CONFIRMED)
                        }.toList()
                        .filter {
                            existedInTime(
                                stamp = it[EventRegistrationTable.confirmedAt] ?: it[EventRegistrationTable.registeredAt],
                                start = start,
                            )
                        }.map {
                            NewNotice(
                                kind = NoticeKind.EVENT_REMINDER,
                                decisionKind = null,
                                refId = eventId,
                                refSlot = start.toString(),
                                memberId = it[EventRegistrationTable.memberId],
                                registrationId = it[EventRegistrationTable.id],
                            )
                        }
                NoticeDeliveryStore.insertIfAbsentInTx(notices = notices, now = now)
            }
    }

    private fun shifts(
        wallNow: LocalDateTime,
        now: LocalDateTime,
    ) {
        (EventVolunteerShiftTable innerJoin EventTable)
            .select(EventVolunteerShiftTable.id, EventVolunteerShiftTable.startsAt)
            .where {
                (EventVolunteerShiftTable.status eq EventVolunteerShiftStatus.ACTIVE) and
                    (EventTable.status neq EventStatus.CANCELLED) and
                    (EventVolunteerShiftTable.startsAt greaterEq wallNow.plusWall(UNTIL)) and
                    (EventVolunteerShiftTable.startsAt lessEq wallNow.plusWall(FROM))
            }.toList()
            .forEach { shift ->
                val shiftId: Uuid = shift[EventVolunteerShiftTable.id]
                val start = shift[EventVolunteerShiftTable.startsAt]
                val notices =
                    EventVolunteerSignupTable
                        .selectAll()
                        .where {
                            (EventVolunteerSignupTable.shiftId eq shiftId) and
                                (EventVolunteerSignupTable.status eq EventVolunteerSignupStatus.CONFIRMED)
                        }.toList()
                        .filter { existedInTime(stamp = it[EventVolunteerSignupTable.signedUpAt], start = start) }
                        .map {
                            NewNotice(
                                kind = NoticeKind.SHIFT_REMINDER,
                                decisionKind = null,
                                refId = shiftId,
                                refSlot = start.toString(),
                                memberId = it[EventVolunteerSignupTable.memberId],
                            )
                        }
                NoticeDeliveryStore.insertIfAbsentInTx(notices = notices, now = now)
            }
    }
}
