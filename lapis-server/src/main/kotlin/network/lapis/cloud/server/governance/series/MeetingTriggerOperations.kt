package network.lapis.cloud.server.governance.series

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.governance.agenda.AgendaOrdering
import network.lapis.cloud.server.governance.meetingevent.MeetingEventLinkOperations
import network.lapis.cloud.server.governance.proxy.PendingProxyAudit
import network.lapis.cloud.server.governance.proxy.VotingProxyLifecycle
import network.lapis.cloud.server.governance.proxy.record
import network.lapis.cloud.server.governance.session.MeetingSessionAudit
import network.lapis.cloud.server.governance.session.ProtocolApprovalItems
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingReplacementInput
import network.lapis.cloud.shared.domain.MeetingReplacementReason
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.NextMeetingDecisionResultDto
import network.lapis.cloud.shared.domain.NextMeetingOutcome
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val MEETING_NOT_FOUND = "Sitzung nicht gefunden"
private const val MAX_TITLE = 300

/**
 * V1.9.375 (wave 3) -- the Sitzung triggers that are not the plain turnus: replacement / postponement / failed quorum with a repeat Sitzung, the
 * "next meeting" decision, and the notice about a lowered quorum. Every function runs INSIDE the caller's transaction (the RPC shell or a test),
 * takes the locks in the order series -> Sitzung -> (other Sitzung) and records the audit entries LAST (the chain lock).
 */
internal object MeetingTriggerOperations {
    /** Locks series (if any) and then the Sitzung; unknown id and missing right are the same "not found". */
    internal fun lockMeeting(
        actor: CurrentMember,
        id: Uuid,
    ): ResultRow {
        val probe = MeetingTable.selectAll().where { MeetingTable.id eq id }.singleOrNull() ?: throw NotFoundException(MEETING_NOT_FOUND)
        if (!actor.canRecordForMeeting(probe[MeetingTable.committeeId])) throw NotFoundException(MEETING_NOT_FOUND)
        probe[MeetingTable.seriesId]?.let { lockSeries(it) }
        return MeetingTable
            .selectAll()
            .where { MeetingTable.id eq id }
            .forUpdate()
            .single()
    }

    internal fun lockSeries(id: Uuid): ResultRow? =
        MeetingSeriesTable
            .selectAll()
            .where { MeetingSeriesTable.id eq id }
            .forUpdate()
            .singleOrNull()

    private fun noticeDeadlineFor(
        series: ResultRow?,
        at: LocalDateTime,
    ) = series?.get(MeetingSeriesTable.noticeDays)?.let { at.date.minus(it, DateTimeUnit.DAY) }

    private fun trim(title: String) = if (title.length <= MAX_TITLE) title else title.take(MAX_TITLE - 1) + "…"

    // ---------------------------------------------------------------- replacement / postponement / failed quorum

    /**
     * Creates the Sitzung that replaces [sourceId]. The source is cancelled when it is still PLANNED (a HELD source of a postponement or a failed
     * quorum stays HELD). The new Sitzung keeps the committee, leadership and the regular agenda items. It is NOT a member of the series (a series Sitzung
     * needs a slot, `chk_meeting_series_slot`), but takes the notice period and the quorum relief from it; the planner continues with the next regular slot. At most one replacement per Sitzung (UNIQUE `replaces_meeting_id`).
     *
     * With `quorum_relief_on_repeat` of the series, a [MeetingReplacementReason.QUORUM_FAILED] repeat Sitzung carries the lowered-quorum flag; its
     * notice must be confirmed ([confirmQuorumReliefNotice]) before the invitation goes out.
     */
    fun replace(
        actor: CurrentMember,
        sourceId: Uuid,
        input: MeetingReplacementInput,
        now: LocalDateTime,
    ): Uuid {
        val source = lockMeeting(actor = actor, id = sourceId)
        val reason = input.reason
        val status = source[MeetingTable.status]
        val allowed =
            when (reason) {
                MeetingReplacementReason.REPLACEMENT -> status == MeetingStatus.PLANNED && source[MeetingTable.openedAt] == null
                MeetingReplacementReason.POSTPONEMENT -> status == MeetingStatus.PLANNED || status == MeetingStatus.HELD
                // A repeat Sitzung after a failed quorum needs a sitting that took place: held, or opened and then found not quorate. A Sitzung
                // that never began cannot be declared "not quorate" -- the invitation would announce a lowered quorum without cause.
                MeetingReplacementReason.QUORUM_FAILED ->
                    status == MeetingStatus.HELD || (status == MeetingStatus.PLANNED && source[MeetingTable.openedAt] != null)
            }
        if (!allowed) throw ConflictException("Diese Sitzung kann in ihrem Zustand nicht ersetzt oder vertagt werden.")
        val already =
            MeetingTable
                .select(MeetingTable.id)
                .where { MeetingTable.replacesMeetingId eq sourceId }
                .limit(1)
                .count() > 0
        if (already) throw ConflictException("Für diese Sitzung gibt es schon eine Ersatzsitzung.")
        if (input.scheduledAt <=
            OrganizationTimeZone.wallNowOf(now)
        ) {
            throw BadRequestException("Der neue Termin muss in der Zukunft liegen.")
        }
        // The minority's Sitzung stays bound to the convene deadline, also in its replacement.
        MeetingMinorityOperations.assertWithinDeadline(meeting = source, at = input.scheduledAt)
        val location = input.location?.trim()?.takeIf { it.isNotEmpty() } ?: source[MeetingTable.location]
        if (location != null && location.length > MAX_TITLE) throw BadRequestException("Der Ort darf höchstens 300 Zeichen lang sein.")
        val prefix =
            when (reason) {
                MeetingReplacementReason.REPLACEMENT -> "Ersatz"
                MeetingReplacementReason.POSTPONEMENT -> "Vertagt"
                MeetingReplacementReason.QUORUM_FAILED -> "Wiederholung"
            }
        val title = input.title?.trim()?.takeIf { it.isNotEmpty() } ?: trim("$prefix: ${source[MeetingTable.title]}")
        if (title.length > MAX_TITLE) throw BadRequestException("Der Titel muss 1 bis 300 Zeichen lang sein.")
        val committeeId = source[MeetingTable.committeeId]
        val series = source[MeetingTable.seriesId]?.let { lockSeries(it) }

        val cancelled = status == MeetingStatus.PLANNED
        val proxyAudits = mutableListOf<PendingProxyAudit>()
        val approvalAudits = mutableListOf<network.lapis.cloud.shared.domain.MeetingSessionAuditSnapshot>()
        if (cancelled) {
            MeetingTable.update({ MeetingTable.id eq sourceId }) { it[MeetingTable.status] = MeetingStatus.CANCELLED }
            approvalAudits += ProtocolApprovalItems.onMeetingCancelled(sourceId)
            MeetingEventLinkOperations.Lifecycle.onMeetingCancelled(actor = actor, meetingId = sourceId)
            proxyAudits += VotingProxyLifecycle.onMeetingClosedOrCancelled(meetingId = sourceId, cancelled = true)
        }
        val trigger = MeetingCreationTrigger.valueOf(reason.name)
        val relief = reason == MeetingReplacementReason.QUORUM_FAILED && series?.get(MeetingSeriesTable.quorumReliefOnRepeat) == true
        val newId =
            try {
                withSavepoint(name = "meeting_replacement") {
                    val id =
                        MeetingCreation.insert(
                            committeeId = committeeId,
                            title = title,
                            scheduledAt = input.scheduledAt,
                            location = location,
                            format = input.format ?: source[MeetingTable.format],
                            calledBy = actor.memberId,
                            chair = source[MeetingTable.chairMemberId],
                            minuteTaker = source[MeetingTable.minuteTakerMemberId],
                            trigger = trigger,
                            // NOT a member of the series: chk_meeting_series_slot ties series_id to a slot, and a replacement has none.
                            seriesId = null,
                            seriesSlot = null,
                            previousMeetingId = sourceId,
                            noticeDeadline = noticeDeadlineFor(series = series, at = input.scheduledAt),
                            motionDeadline = MotionDeadline.forSlot(series = series, at = input.scheduledAt),
                            replacesMeetingId = sourceId,
                            quorumRelief = relief,
                            now = now,
                        )
                    copyRegularItems(from = sourceId, to = id)
                    id
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) throw ConflictException("Für diese Sitzung gibt es schon eine Ersatzsitzung.")
                throw e
            }
        approvalAudits += ProtocolApprovalItems.onMeetingCreated(newId)
        // Audit LAST.
        approvalAudits.forEach { MeetingSessionAudit.record(actor = actor, snapshot = it) }
        proxyAudits.record(actor)
        if (cancelled) {
            MeetingAudit.record(
                actor = actor,
                snapshot =
                    MeetingAuditSnapshot(
                        kind = MeetingAuditKind.STATUS_CHANGED,
                        meetingId = sourceId.toString(),
                        committeeId = committeeId.toString(),
                        seriesId = source[MeetingTable.seriesId]?.toString(),
                        statusBefore = status,
                        statusAfter = MeetingStatus.CANCELLED,
                    ),
            )
        }
        MeetingAudit.record(
            actor = actor,
            snapshot =
                MeetingAuditSnapshot(
                    kind = MeetingAuditKind.REPLACEMENT_CREATED,
                    meetingId = newId.toString(),
                    committeeId = committeeId.toString(),
                    seriesId = source[MeetingTable.seriesId]?.toString(),
                    trigger = trigger,
                    scheduledAtAfter = input.scheduledAt,
                    replacesMeetingId = sourceId.toString(),
                ),
        )
        return newId
    }

    /** The regular (non-approval, non-special) agenda items of [from] are copied to [to], starting at position 2 (1 stays free for the approval item). */
    private fun copyRegularItems(
        from: Uuid,
        to: Uuid,
    ) {
        AgendaItemTable
            .selectAll()
            .where {
                (AgendaItemTable.meetingId eq from) and
                    (AgendaItemTable.kind eq AgendaItemKind.REGULAR) and
                    AgendaItemTable.protocolApprovalSourceMeetingId.isNull()
            }.orderBy(AgendaItemTable.position to SortOrder.ASC)
            .forEachIndexed { index, item ->
                AgendaItemTable.insert {
                    it[AgendaItemTable.id] = Uuid.random()
                    it[AgendaItemTable.meetingId] = to
                    it[position] = index + 2
                    it[title] = item[AgendaItemTable.title]
                    it[description] = item[AgendaItemTable.description]
                    it[presenterMemberId] = item[AgendaItemTable.presenterMemberId]
                }
            }
        // V1.9.386: "Sonstiges" is not copied as a regular item but re-appended LAST, so it stays the final item.
        if (AgendaOrdering.otherBusinessItem(from) != null) AgendaOrdering.appendOtherBusiness(to)
    }

    /** Confirms the notice about the lowered quorum of a repeat Sitzung. Idempotent. */
    fun confirmQuorumReliefNotice(
        actor: CurrentMember,
        meetingId: Uuid,
        now: LocalDateTime,
    ) {
        val locked = lockMeeting(actor = actor, id = meetingId)
        if (!locked[MeetingTable.quorumRelief]) throw ConflictException("Diese Sitzung hat keine abgesenkte Beschlussfähigkeit.")
        if (locked[MeetingTable.status] != MeetingStatus.PLANNED) throw ConflictException("Nur bei einer angesetzten Sitzung möglich.")
        if (locked[MeetingTable.quorumReliefNoticeConfirmedAt] != null) return
        MeetingTable.update({ MeetingTable.id eq meetingId }) { it[quorumReliefNoticeConfirmedAt] = now }
        MeetingAudit.record(
            actor = actor,
            snapshot =
                MeetingAuditSnapshot(
                    kind = MeetingAuditKind.QUORUM_RELIEF_NOTICE_CONFIRMED,
                    meetingId = meetingId.toString(),
                    committeeId = locked[MeetingTable.committeeId].toString(),
                    seriesId = locked[MeetingTable.seriesId]?.toString(),
                ),
        )
    }

    // ---------------------------------------------------------------- next meeting decision

    /** Puts the "next meeting" item on the agenda of a PLANNED Sitzung (at most one per Sitzung). Returns the item id. */
    fun addNextMeetingItem(
        actor: CurrentMember,
        meetingId: Uuid,
        proposedAt: LocalDateTime,
        now: LocalDateTime,
    ): Uuid {
        val locked = lockMeeting(actor = actor, id = meetingId)
        if (locked[MeetingTable.status] != MeetingStatus.PLANNED) throw ConflictException("Nur bei einer angesetzten Sitzung möglich.")
        if (proposedAt <=
            locked[MeetingTable.scheduledAt]
        ) {
            throw BadRequestException("Die nächste Sitzung muss nach dieser Sitzung stattfinden.")
        }
        if (proposedAt <=
            OrganizationTimeZone.wallNowOf(now)
        ) {
            throw BadRequestException("Der vorgeschlagene Termin muss in der Zukunft liegen.")
        }
        val exists =
            AgendaItemTable
                .select(AgendaItemTable.id)
                .where { (AgendaItemTable.meetingId eq meetingId) and (AgendaItemTable.kind eq AgendaItemKind.NEXT_MEETING) }
                .limit(1)
                .count() > 0
        if (exists) throw ConflictException("Diese Sitzung hat schon einen Tagesordnungspunkt zur nächsten Sitzung.")
        // V1.9.386: never behind "Sonstiges".
        val position = AgendaOrdering.positionForAppend(meetingId)
        val id = Uuid.random()
        AgendaItemTable.insert {
            it[AgendaItemTable.id] = id
            it[AgendaItemTable.meetingId] = meetingId
            it[AgendaItemTable.position] = position
            it[title] = "Festlegung der nächsten Sitzung"
            it[description] = null
            it[kind] = AgendaItemKind.NEXT_MEETING
            it[nextMeetingAt] = proposedAt
        }
        return id
    }

    /**
     * Applies the adopted "next meeting" decision of [itemId]: no later planned Sitzung -> a new one is created at the decided time
     * ([NextMeetingOutcome.CREATED]); a later planned one that has not been invited is moved ([NextMeetingOutcome.MOVED]); one that already went out
     * as an invitation is NOT touched ([NextMeetingOutcome.SKIPPED_INVITED]) -- an invited date can only be changed by a new, explicit decision.
     * The Sitzung must be open (or HELD). Idempotent: a second call returns the recorded outcome.
     */
    fun applyNextMeetingDecision(
        actor: CurrentMember,
        itemId: Uuid,
        now: LocalDateTime,
    ): NextMeetingDecisionResultDto {
        val item =
            AgendaItemTable.selectAll().where { AgendaItemTable.id eq itemId }.singleOrNull() ?: throw NotFoundException(MEETING_NOT_FOUND)
        val meetingId = item[AgendaItemTable.meetingId]
        val current = lockMeeting(actor = actor, id = meetingId)
        val lockedItem =
            AgendaItemTable
                .selectAll()
                .where { AgendaItemTable.id eq itemId }
                .forUpdate()
                .single()
        if (lockedItem[AgendaItemTable.kind] !=
            AgendaItemKind.NEXT_MEETING
        ) {
            throw ConflictException("Das ist kein Punkt zur nächsten Sitzung.")
        }
        lockedItem[AgendaItemTable.nextMeetingOutcome]?.let {
            return NextMeetingDecisionResultDto(
                agendaItemId = itemId.toString(),
                outcome = it,
                meetingId = lockedItem[AgendaItemTable.nextMeetingResultId]?.toString(),
            )
        }
        val opened = current[MeetingTable.openedAt] != null
        val status = current[MeetingTable.status]
        if (!(status == MeetingStatus.HELD || (status == MeetingStatus.PLANNED && opened))) {
            throw ConflictException("Der Beschluss kann erst angewendet werden, wenn die Sitzung eröffnet wurde.")
        }
        val at = lockedItem[AgendaItemTable.nextMeetingAt]!!
        if (at <= OrganizationTimeZone.wallNowOf(now)) throw ConflictException("Der beschlossene Termin liegt nicht mehr in der Zukunft.")
        val committeeId = current[MeetingTable.committeeId]
        val seriesId = current[MeetingTable.seriesId]
        val series = seriesId?.let { lockSeries(it) }
        // V1.9.386: the PLANNED successor of the chain is the target first; only without one the earlier "next planned Sitzung" search applies.
        val chainTarget =
            MeetingChain
                .successorOf(meetingId)
                ?.takeIf { it[MeetingTable.status] == MeetingStatus.PLANNED }
                ?.let { succ ->
                    MeetingTable
                        .selectAll()
                        .where { MeetingTable.id eq succ[MeetingTable.id] }
                        .forUpdate()
                        .singleOrNull()
                }
        val target =
            chainTarget
                ?: MeetingTable
                    .selectAll()
                    .where {
                        (MeetingTable.committeeId eq committeeId) and
                            (MeetingTable.status eq MeetingStatus.PLANNED) and
                            (MeetingTable.id neq meetingId) and
                            (MeetingTable.scheduledAt greater current[MeetingTable.scheduledAt])
                    }.orderBy(MeetingTable.scheduledAt to SortOrder.ASC, MeetingTable.id to SortOrder.ASC)
                    .limit(1)
                    .forUpdate()
                    .singleOrNull()
        val approvalAudits = mutableListOf<network.lapis.cloud.shared.domain.MeetingSessionAuditSnapshot>()
        val audits = mutableListOf<MeetingAuditSnapshot>()
        val outcome: NextMeetingOutcome
        val resultId: Uuid?
        if (target == null) {
            // V1.9.386: chain the new Sitzung to this one only while this one has no live successor yet (the "one live successor" invariant).
            val chained = !MeetingChain.hasLiveSuccessor(meetingId)
            val newId =
                try {
                    withSavepoint(name = "meeting_next_decision") {
                        MeetingCreation.insert(
                            committeeId = committeeId,
                            title = trim("Folgesitzung: ${current[MeetingTable.title]}"),
                            scheduledAt = at,
                            location = current[MeetingTable.location],
                            format = current[MeetingTable.format],
                            calledBy = actor.memberId,
                            chair = current[MeetingTable.chairMemberId],
                            minuteTaker = current[MeetingTable.minuteTakerMemberId],
                            trigger = MeetingCreationTrigger.NEXT_MEETING_DECISION,
                            seriesId = null,
                            seriesSlot = null,
                            previousMeetingId = if (chained) meetingId else null,
                            noticeDeadline = noticeDeadlineFor(series = series, at = at),
                            motionDeadline = MotionDeadline.forSlot(series = series, at = at),
                            triggerSourceId = itemId,
                            now = now,
                        )
                    }
                } catch (e: Exception) {
                    if (e.isUniqueViolation()) throw ConflictException("Zu diesem Beschluss gibt es schon eine Sitzung.")
                    throw e
                }
            approvalAudits +=
                if (chained) {
                    ProtocolApprovalItems.onMeetingCreatedWithPredecessor(newMeetingId = newId, predecessorId = meetingId)
                } else {
                    ProtocolApprovalItems.onMeetingCreated(newId)
                }
            val otherBusiness =
                CommitteeTable
                    .select(CommitteeTable.otherBusinessDefault)
                    .where { CommitteeTable.id eq committeeId }
                    .single()[CommitteeTable.otherBusinessDefault]
            if (otherBusiness) AgendaOrdering.appendOtherBusiness(newId)
            audits +=
                MeetingAuditSnapshot(
                    kind = MeetingAuditKind.CREATED,
                    previousMeetingId = if (chained) meetingId.toString() else null,
                    meetingId = newId.toString(),
                    committeeId = committeeId.toString(),
                    seriesId = seriesId?.toString(),
                    trigger = MeetingCreationTrigger.NEXT_MEETING_DECISION,
                    scheduledAtAfter = at,
                    triggerSourceId = itemId.toString(),
                )
            outcome = NextMeetingOutcome.CREATED
            resultId = newId
        } else {
            val targetId = target[MeetingTable.id]
            if (MeetingInvitationState.isInvited(target)) {
                outcome = NextMeetingOutcome.SKIPPED_INVITED
                resultId = null
            } else {
                MeetingMinorityOperations.assertWithinDeadline(meeting = target, at = at)
                MeetingChain.assertOrderOnReschedule(row = target, newAt = at)
                val oldDeadline = target[MeetingTable.noticeDeadline]
                val oldMotionDeadline = target[MeetingTable.motionDeadline]
                val shift = (at.date.toEpochDays() - target[MeetingTable.scheduledAt].date.toEpochDays()).toLong()
                MeetingTable.update({ MeetingTable.id eq targetId }) {
                    it[scheduledAt] = at
                    if (oldDeadline != null && shift != 0L) {
                        it[noticeDeadline] = oldDeadline.plus(shift, DateTimeUnit.DAY)
                        if (shift > 0) it[invitationReminderSentAt] = null
                    }
                    // The motion deadline moves with the Sitzung; motions already scheduled are never un-scheduled afterwards.
                    if (oldMotionDeadline != null && shift != 0L) it[motionDeadline] = oldMotionDeadline.plus(shift, DateTimeUnit.DAY)
                }
                audits +=
                    MeetingAuditSnapshot(
                        kind = MeetingAuditKind.UPDATED,
                        meetingId = targetId.toString(),
                        committeeId = committeeId.toString(),
                        seriesId = target[MeetingTable.seriesId]?.toString(),
                        scheduledAtBefore = target[MeetingTable.scheduledAt],
                        scheduledAtAfter = at,
                        changedFields = listOf("scheduledAt"),
                        triggerSourceId = itemId.toString(),
                    )
                outcome = NextMeetingOutcome.MOVED
                resultId = targetId
            }
        }
        AgendaItemTable.update({ AgendaItemTable.id eq itemId }) {
            it[nextMeetingOutcome] = outcome
            it[nextMeetingResultId] = resultId
        }
        approvalAudits.forEach { MeetingSessionAudit.record(actor = actor, snapshot = it) }
        audits.forEach { MeetingAudit.record(actor = actor, snapshot = it) }
        MeetingAudit.record(
            actor = actor,
            snapshot =
                MeetingAuditSnapshot(
                    kind = MeetingAuditKind.NEXT_MEETING_APPLIED,
                    meetingId = meetingId.toString(),
                    committeeId = committeeId.toString(),
                    seriesId = seriesId?.toString(),
                    triggerSourceId = itemId.toString(),
                    nextMeetingOutcome = outcome,
                ),
        )
        return NextMeetingDecisionResultDto(agendaItemId = itemId.toString(), outcome = outcome, meetingId = resultId?.toString())
    }
}
