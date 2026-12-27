package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.402 -- the automatic transitions of voting proxies. Every function runs inside the CALLER's transaction, after the caller's subject
 * lock (lock order: motion -> decision subject -> meeting -> voting_proxy), changes nothing and takes no lock for a committee without the
 * function (that has no proxy rows), and returns the audit entries for the caller to write LAST.
 */
internal object VotingProxyLifecycle {
    fun onMeetingOpened(meetingId: Uuid): List<PendingProxyAudit> {
        val (meeting, committee) = lockEnabled(meetingId) ?: return emptyList()
        val decision = meeting[MeetingTable.proxyAdmissionDecision]
        val admits =
            committee[CommitteeTable.proxyAdmission] == ProxyAdmissionMode.ALL_MEETINGS || decision == ProxyAdmissionDecision.ADMITTED
        if (!admits) return emptyList()
        return applyAdmission(
            meetingId = meetingId,
            max =
                VotingProxyRules.admissionEffectiveMax(
                    committeeMax = committee[CommitteeTable.proxyMaxPerHolder],
                    meetingMax = meeting[MeetingTable.proxyAdmissionMax],
                ),
            actorId = null,
        )
    }

    /**
     * A vote, election or rating of the meeting is being opened. A committee that admits per meeting and has not decided loses every waiting
     * proxy (R/W14); one that admits for all meetings applies them now (a meeting that was never opened in the room has no other moment).
     */
    fun onFirstBallotOpened(meetingId: Uuid): List<PendingProxyAudit> {
        val (meeting, committee) = lockEnabled(meetingId) ?: return emptyList()
        if (meeting[MeetingTable.proxyAdmissionDecision] != null) return emptyList()
        if (committee[CommitteeTable.proxyAdmission] == ProxyAdmissionMode.ALL_MEETINGS) {
            return applyAdmission(meetingId = meetingId, max = committee[CommitteeTable.proxyMaxPerHolder], actorId = null)
        }
        val now = DbClock.nowLocalDateTime()
        return VotingProxyStore
            .openOfMeetingForUpdate(meetingId)
            .filter { it[VotingProxyTable.status] == VotingProxyStatus.WAITING }
            .map {
                change(
                    row = it,
                    status = VotingProxyStatus.NOT_ADMITTED,
                    reason = VotingProxyStatusReason.NO_DECISION_BEFORE_FIRST_VOTE,
                    by = null,
                    kind = VotingProxyAuditKind.AUTO_EXPIRE,
                    now = now,
                )
            }
    }

    /** The meeting was held or cancelled. No lock on the meeting here: the caller already holds it. */
    fun onMeetingClosedOrCancelled(
        meetingId: Uuid,
        cancelled: Boolean,
    ): List<PendingProxyAudit> {
        val now = DbClock.nowLocalDateTime()
        val reason = if (cancelled) VotingProxyStatusReason.MEETING_CANCELLED else VotingProxyStatusReason.MEETING_CLOSED
        return VotingProxyStore.openOfMeetingForUpdate(meetingId).map {
            val wasActive = it[VotingProxyTable.status] == VotingProxyStatus.ACTIVE
            change(
                row = it,
                status = if (wasActive || cancelled) VotingProxyStatus.ENDED else VotingProxyStatus.NOT_ADMITTED,
                reason = reason,
                by = null,
                kind = VotingProxyAuditKind.AUTO_EXPIRE,
                now = now,
            )
        }
    }

    /** R1a: per holder the first [max] open proxies apply, the others are not admitted. */
    fun applyAdmission(
        meetingId: Uuid,
        max: Int,
        actorId: Uuid?,
    ): List<PendingProxyAudit> {
        val now = DbClock.nowLocalDateTime()
        val audits = mutableListOf<PendingProxyAudit>()
        VotingProxyStore.openOfMeetingForUpdate(meetingId).groupBy { it[VotingProxyTable.holderMemberId] }.forEach { (_, rows) ->
            val byId = rows.associateBy { it[VotingProxyTable.id] }
            val (admitted, refused) =
                VotingProxyRules.selectAdmittedByPrecedence(
                    proxies =
                        rows.map {
                            ProxyOrderKey(
                                id = it[VotingProxyTable.id],
                                declaredAt = it[VotingProxyTable.declaredAt],
                                paperPresentedAt = it[VotingProxyTable.paperPresentedAt],
                            )
                        },
                    max = max,
                )
            admitted.map { byId.getValue(it) }.filter { it[VotingProxyTable.status] == VotingProxyStatus.WAITING }.forEach {
                audits +=
                    change(
                        row = it,
                        status = VotingProxyStatus.ACTIVE,
                        reason = null,
                        by = actorId,
                        kind = VotingProxyAuditKind.ADMIT,
                        now = now,
                    )
            }
            refused.forEach {
                audits +=
                    change(
                        row = byId.getValue(it),
                        status = VotingProxyStatus.NOT_ADMITTED,
                        reason = VotingProxyStatusReason.MAX_LOWERED,
                        by = actorId,
                        kind = VotingProxyAuditKind.NOT_ADMIT,
                        now = now,
                    )
            }
        }
        return audits
    }

    fun change(
        row: ResultRow,
        status: VotingProxyStatus,
        reason: VotingProxyStatusReason?,
        by: Uuid?,
        kind: VotingProxyAuditKind,
        now: kotlinx.datetime.LocalDateTime,
    ): PendingProxyAudit {
        VotingProxyStore.transition(row = row, status = status, reason = reason, by = by, now = now)
        return PendingProxyAudit(
            proxyId = row[VotingProxyTable.id],
            create = false,
            snapshot =
                VotingProxyAuditSnapshot(
                    kind = kind.name,
                    meetingId = row[VotingProxyTable.meetingId].toString(),
                    grantorMemberId = row[VotingProxyTable.grantorMemberId].toString(),
                    holderMemberId = row[VotingProxyTable.holderMemberId].toString(),
                    status = status.name,
                    reason = reason?.name,
                ),
        )
    }

    /** Whether a vote, an election voting or a rating of the meeting has been opened. */
    fun hasOpenedBallot(meetingId: Uuid): Boolean =
        VoteTable
            .selectAll()
            .where { VoteTable.meetingId eq meetingId }
            .limit(1)
            .count() > 0 ||
            ElectionTable
                .selectAll()
                .where { (ElectionTable.meetingId eq meetingId) and ElectionTable.votingOpenedAt.isNotNull() }
                .limit(1)
                .count() > 0 ||
            SystemicConsensusTable
                .selectAll()
                .where { (SystemicConsensusTable.meetingId eq meetingId) and SystemicConsensusTable.ratingOpenedAt.isNotNull() }
                .limit(1)
                .count() > 0

    /** The meeting (locked) and its committee, or `null` when the committee has no voting proxy (then nothing is locked). */
    private fun lockEnabled(meetingId: Uuid): Pair<ResultRow, ResultRow>? {
        val committeeId =
            MeetingTable
                .selectAll()
                .where { MeetingTable.id eq meetingId }
                .singleOrNull()
                ?.get(MeetingTable.committeeId) ?: return null
        val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.single()
        if (!committee[CommitteeTable.proxyEnabled]) return null
        val meeting =
            MeetingTable
                .selectAll()
                .where { MeetingTable.id eq meetingId }
                .forNonKeyUpdate()
                .single()
        return meeting to committee
    }
}
