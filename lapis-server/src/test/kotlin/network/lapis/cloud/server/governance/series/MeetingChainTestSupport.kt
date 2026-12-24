package network.lapis.cloud.server.governance.series

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.ProtocolVersionTable
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.withServiceCaller
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.ProtocolConfirmationMode
import network.lapis.cloud.shared.domain.ProtocolVersionStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** V1.9.386 -- runs [action] against a real [GovernanceService] as [who] (one throwaway test application per call). */
internal fun <T> governanceRpc(
    who: CurrentMember,
    action: suspend (GovernanceService) -> T,
): Result<T> {
    var out: Result<T>? = null
    withServiceCaller { out = call(caller = who.memberId) { action(GovernanceService(call = it)) } }
    return out!!
}

/** (kind, position) of the agenda of [meeting], in position order. */
internal fun agendaOf(meeting: Uuid): List<Pair<AgendaItemKind, Int>> =
    transaction {
        AgendaItemTable
            .selectAll()
            .where { AgendaItemTable.meetingId eq meeting }
            .orderBy(AgendaItemTable.position to SortOrder.ASC)
            .map { it[AgendaItemTable.kind] to it[AgendaItemTable.position] }
    }

internal fun kindsOf(meeting: Uuid): List<AgendaItemKind> = agendaOf(meeting).map { it.first }

internal fun approvalSourceOf(meeting: Uuid): Uuid? =
    transaction { MeetingTable.selectAll().where { MeetingTable.id eq meeting }.single()[MeetingTable.protocolApprovalSourceMeetingId] }

internal fun setPrevious(
    meeting: Uuid,
    previous: Uuid?,
) = transaction { MeetingTable.update({ MeetingTable.id eq meeting }) { it[previousMeetingId] = previous } }

internal fun setAt(
    meeting: Uuid,
    at: LocalDateTime,
) = transaction { MeetingTable.update({ MeetingTable.id eq meeting }) { it[scheduledAt] = at } }

/** Puts a CONFIRMED Protokoll version (no content that matters) on [meeting]. */
internal fun confirmedProtocol(
    meeting: Uuid,
    by: CurrentMember,
) {
    transaction {
        ProtocolVersionTable.insert {
            it[id] = Uuid.random()
            it[meetingId] = meeting
            it[versionNo] = 1
            it[contentJson] = "{}"
            it[contentSha256] = "0".repeat(64)
            it[correctionNote] = null
            it[finalisedBy] = by.memberId
            it[finalisedAt] = DbClock.nowLocalDateTime()
            it[confirmationMode] = ProtocolConfirmationMode.APP_CONFIRMATION
            it[minutesRequired] = false
            it[status] = ProtocolVersionStatus.CONFIRMED
            it[pdfDocumentVersionId] = null
        }
    }
}

/** Registers every Sitzung of the fixture's committees for cleanup (the RPCs under test create some the fixture does not know). */
internal fun SessionFixture.trackAllMeetings() {
    transaction {
        meetingIds +=
            MeetingTable
                .select(MeetingTable.id)
                .where { MeetingTable.committeeId inList committeeIds }
                .map { it[MeetingTable.id] }
                .filterNot { it in meetingIds }
    }
}
