package network.lapis.cloud.server.governance.session

import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.387 -- the preparation note operations with limits no test reaches by accident. */
internal fun SessionFixture.noteOps() = MeetingPreparationNoteOperations(readLimiter = bigLimiter(), writeLimiter = bigLimiter())

/** A limiter that refuses the [max]+1st call within a minute (for the rate-limit test only). */
internal fun smallLimiter(max: Int) = FederationInboxRateLimiter(maxRequests = max, window = 1.minutes)

internal fun MeetingPreparationNoteOperations.write(
    s: SessionScene,
    who: network.lapis.cloud.server.security.CurrentMember,
    itemIndex: Int,
    expectedVersion: Long,
    body: String,
): PreparationNoteSaveResultDto =
    save(
        current = who,
        meetingId = s.meetingId.toString(),
        agendaItemId = s.agenda[itemIndex].toString(),
        expectedVersion = expectedVersion,
        body = body,
    )

internal fun noteRowCount(meetingId: Uuid): Long =
    transaction { MeetingPreparationNoteTable.selectAll().where { MeetingPreparationNoteTable.meetingId eq meetingId }.count() }

internal fun totalAuditCountOf(actor: Uuid): Long =
    transaction { AuditLogEntryTable.selectAll().where { AuditLogEntryTable.actorMemberId eq actor }.count() }

internal fun setChair(
    meetingId: Uuid,
    chair: Uuid?,
) {
    transaction { MeetingTable.update({ MeetingTable.id eq meetingId }) { it[chairMemberId] = chair } }
}

internal fun setMinuteTaker(
    meetingId: Uuid,
    taker: Uuid?,
) {
    transaction { MeetingTable.update({ MeetingTable.id eq meetingId }) { it[minuteTakerMemberId] = taker } }
}
