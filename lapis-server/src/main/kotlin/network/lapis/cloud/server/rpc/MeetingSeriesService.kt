package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTemplateItemTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.events.series.RecurrenceSentence
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.agenda.OTHER_BUSINESS_TITLE
import network.lapis.cloud.server.governance.meetingevent.MeetingEventLinkStore
import network.lapis.cloud.server.governance.series.MeetingAudit
import network.lapis.cloud.server.governance.series.MeetingChain
import network.lapis.cloud.server.governance.series.MeetingMinorityOperations
import network.lapis.cloud.server.governance.series.MeetingMinorityRequestTable
import network.lapis.cloud.server.governance.series.MeetingSeriesAudit
import network.lapis.cloud.server.governance.series.MeetingSeriesRule
import network.lapis.cloud.server.governance.series.MeetingSeriesSwitch
import network.lapis.cloud.server.governance.series.MeetingSeriesTermNoticeTable
import network.lapis.cloud.server.governance.series.MeetingTriggerOperations
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canManageCommittee
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingInvitationRecordInput
import network.lapis.cloud.shared.domain.MeetingReplacementInput
import network.lapis.cloud.shared.domain.MeetingSeriesAuditKind
import network.lapis.cloud.shared.domain.MeetingSeriesAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingSeriesDto
import network.lapis.cloud.shared.domain.MeetingSeriesInput
import network.lapis.cloud.shared.domain.MeetingSeriesKind
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemDto
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.domain.MeetingUpdateResultDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MinorityConveneInput
import network.lapis.cloud.shared.domain.MinorityRequestDto
import network.lapis.cloud.shared.domain.MinorityRequestInput
import network.lapis.cloud.shared.domain.NextMeetingDecisionResultDto
import network.lapis.cloud.shared.domain.NextMeetingItemInput
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IMeetingSeriesService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.time.ZoneId
import kotlin.uuid.Uuid

private const val SERIES_NOT_FOUND = "Sitzungsreihe nicht gefunden"
private const val MEETING_NOT_FOUND = "Sitzung nicht gefunden"
private const val SWITCH_OFF = "Sitzungsreihen sind auf dieser Instanz ausgeschaltet."
private const val MAX_TEMPLATE_ITEMS = 30
private const val SEARCH_HORIZON_EXTRA_DAYS = 400

/**
 * V1.9.372 -- the RPC shell of the meeting series (see [IMeetingSeriesService]). Reading needs [canRecordForMeeting], changing a series needs
 * [canManageCommittee]; whoever has no right at all gets the same "not found" as for an unknown id. Writers are refused while the instance switch
 * is off. Lock order everywhere: committee -> series -> Sitzung -> ... -> audit LAST. The rate limiter is checked OUTSIDE any transaction.
 */
class MeetingSeriesService(
    private val memberSource: () -> CurrentMember,
    private val rateLimiter: FederationInboxRateLimiter,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
    /** V1.9.375 -- who counts as a voter for a minority request (the instance's external-id policy). */
    private val votingPolicy: () -> VotingRightPolicy = { VotingRightPolicy.LEGACY },
) : IMeetingSeriesService {
    constructor(
        call: ApplicationCall,
        rateLimiter: FederationInboxRateLimiter,
        clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
        votingPolicy: () -> VotingRightPolicy = { VotingRightPolicy.LEGACY },
    ) : this(memberSource = { resolveCurrentMember(call) }, rateLimiter = rateLimiter, clock = clock, votingPolicy = votingPolicy)

    private fun member(): CurrentMember = memberSource()

    private fun throttle(current: CurrentMember) {
        if (!rateLimiter.checkAndRecord("actor:${current.memberId}")) throw RateLimitedException()
    }

    private fun parseId(
        raw: String,
        notFound: String,
    ): Uuid = runCatching { Uuid.parse(raw) }.getOrNull() ?: throw NotFoundException(notFound)

    private fun requireSwitchOn() {
        if (!MeetingSeriesSwitch.load()) throw ConflictException(SWITCH_OFF)
    }

    // ---------------------------------------------------------------- reading

    override suspend fun listMeetingSeries(committeeId: String): List<MeetingSeriesDto> {
        val current = member()
        val cId = parseId(raw = committeeId, notFound = SERIES_NOT_FOUND)
        return transaction {
            val exists = CommitteeTable.select(CommitteeTable.id).where { CommitteeTable.id eq cId }.count() > 0
            if (!exists || !current.canRecordForMeeting(cId)) throw NotFoundException(SERIES_NOT_FOUND)
            MeetingSeriesTable
                .selectAll()
                .where { MeetingSeriesTable.committeeId eq cId }
                .orderBy(MeetingSeriesTable.createdAt to SortOrder.DESC)
                .map { toDto(it) }
        }
    }

    override suspend fun getMeetingSeries(seriesId: String): MeetingSeriesDto {
        val current = member()
        val id = parseId(raw = seriesId, notFound = SERIES_NOT_FOUND)
        return transaction {
            val row =
                MeetingSeriesTable.selectAll().where { MeetingSeriesTable.id eq id }.singleOrNull()
                    ?: throw NotFoundException(SERIES_NOT_FOUND)
            if (!current.canRecordForMeeting(row[MeetingSeriesTable.committeeId])) throw NotFoundException(SERIES_NOT_FOUND)
            toDto(row)
        }
    }

    // ---------------------------------------------------------------- series writers

    override suspend fun createMeetingSeries(input: MeetingSeriesInput): MeetingSeriesDto {
        val current = member()
        throttle(current)
        val cId = parseId(raw = input.committeeId, notFound = SERIES_NOT_FOUND)
        return transaction {
            val committee =
                CommitteeTable
                    .selectAll()
                    .where { CommitteeTable.id eq cId }
                    .forUpdate()
                    .singleOrNull()
                    ?: throw NotFoundException(SERIES_NOT_FOUND)
            requireManage(current = current, committeeId = cId)
            requireSwitchOn()
            if (!committee[CommitteeTable.active]) throw ConflictException("Das Gremium ist nicht aktiv.")
            val running =
                MeetingSeriesTable
                    .select(MeetingSeriesTable.id)
                    .where {
                        (MeetingSeriesTable.committeeId eq cId) and
                            (MeetingSeriesTable.kind eq MeetingSeriesKind.ORDINARY) and
                            (MeetingSeriesTable.status neq MeetingSeriesStatus.ENDED)
                    }.count() > 0
            if (running) throw ConflictException("Für dieses Gremium gibt es bereits eine nicht beendete Sitzungsreihe.")
            val valid = validate(input = input, requireFutureStart = true)
            val now = clock()
            val id = Uuid.random()
            MeetingSeriesTable.insert {
                it[MeetingSeriesTable.id] = id
                it[committeeId] = cId
                it[kind] = MeetingSeriesKind.ORDINARY
                it[titleTemplate] = valid.title
                it[rrule] = valid.body
                it[dtstart] = input.dtstart
                it[endsOn] = input.endsOn
                it[leadDays] = input.leadDays
                it[noticeDays] = input.noticeDays
                it[reminderDays] = input.reminderDays
                it[defaultLocation] = valid.location
                it[defaultFormat] = input.defaultFormat
                it[defaultChairMemberId] = valid.chair
                it[defaultMinuteTakerMemberId] = valid.minuteTaker
                it[minorityQuorumPercent] = input.minorityQuorumPercent
                it[minorityDeadlineDays] = input.minorityDeadlineDays
                it[termElectionLeadDays] = input.termElectionLeadDays
                it[quorumReliefOnRepeat] = input.quorumReliefOnRepeat
                it[motionDeadlineDays] = input.motionDeadlineDays
                it[autoInvitationEnabled] = input.autoInvitationEnabled
                it[autoInvitationBufferDays] = input.autoInvitationBufferDays
                it[status] = MeetingSeriesStatus.ACTIVE
                it[createdBy] = current.memberId
                it[createdAt] = now
                it[updatedAt] = now
            }
            audit(current = current, kind = MeetingSeriesAuditKind.CREATED, id = id)
            toDto(loadSeries(id))
        }
    }

    override suspend fun updateMeetingSeries(
        seriesId: String,
        input: MeetingSeriesInput,
    ): MeetingSeriesDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = seriesId, notFound = SERIES_NOT_FOUND)
        return transaction {
            val row = lockForWrite(current = current, id = id)
            if (row[MeetingSeriesTable.status] == MeetingSeriesStatus.ENDED) throw ConflictException("Die Sitzungsreihe ist beendet.")
            // The committee of a series never changes.
            if (input.committeeId !=
                row[MeetingSeriesTable.committeeId].toString()
            ) {
                throw BadRequestException("Das Gremium einer Reihe ist unveränderlich.")
            }
            // A new rule or a new anchor must lie in the future (it becomes the phase anchor); the other fields may change on an old series.
            val newBody = runCatching { MeetingSeriesRule.validate(rule = input.rule, dtstart = input.dtstart, zone = zone()) }.getOrNull()
            val anchorChanges = newBody != row[MeetingSeriesTable.rrule] || input.dtstart != row[MeetingSeriesTable.dtstart]
            val valid = validate(input = input, requireFutureStart = anchorChanges)
            MeetingSeriesTable.update({ MeetingSeriesTable.id eq id }) {
                it[titleTemplate] = valid.title
                it[rrule] = valid.body
                it[dtstart] = input.dtstart
                it[endsOn] = input.endsOn
                it[leadDays] = input.leadDays
                it[noticeDays] = input.noticeDays
                it[reminderDays] = input.reminderDays
                it[defaultLocation] = valid.location
                it[defaultFormat] = input.defaultFormat
                it[defaultChairMemberId] = valid.chair
                it[defaultMinuteTakerMemberId] = valid.minuteTaker
                it[minorityQuorumPercent] = input.minorityQuorumPercent
                it[minorityDeadlineDays] = input.minorityDeadlineDays
                it[termElectionLeadDays] = input.termElectionLeadDays
                it[quorumReliefOnRepeat] = input.quorumReliefOnRepeat
                it[motionDeadlineDays] = input.motionDeadlineDays
                it[autoInvitationEnabled] = input.autoInvitationEnabled
                it[autoInvitationBufferDays] = input.autoInvitationBufferDays
                it[updatedAt] = clock()
            }
            audit(current = current, kind = MeetingSeriesAuditKind.UPDATED, id = id)
            toDto(loadSeries(id))
        }
    }

    override suspend fun pauseMeetingSeries(seriesId: String): MeetingSeriesDto =
        transition(seriesId = seriesId, target = MeetingSeriesStatus.PAUSED, kind = MeetingSeriesAuditKind.PAUSED) {
            it ==
                MeetingSeriesStatus.ACTIVE
        }

    override suspend fun resumeMeetingSeries(seriesId: String): MeetingSeriesDto =
        transition(seriesId = seriesId, target = MeetingSeriesStatus.ACTIVE, kind = MeetingSeriesAuditKind.RESUMED) {
            it ==
                MeetingSeriesStatus.PAUSED
        }

    override suspend fun endMeetingSeries(seriesId: String): MeetingSeriesDto =
        transition(seriesId = seriesId, target = MeetingSeriesStatus.ENDED, kind = MeetingSeriesAuditKind.ENDED) {
            it !=
                MeetingSeriesStatus.ENDED
        }

    private fun transition(
        seriesId: String,
        target: MeetingSeriesStatus,
        kind: MeetingSeriesAuditKind,
        allowedFrom: (MeetingSeriesStatus) -> Boolean,
    ): MeetingSeriesDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = seriesId, notFound = SERIES_NOT_FOUND)
        return transaction {
            val row = lockForWrite(current = current, id = id)
            val before = row[MeetingSeriesTable.status]
            if (before == target) return@transaction toDto(row) // idempotent, no audit entry for a non-change
            if (before == MeetingSeriesStatus.ENDED) throw ConflictException("Die Sitzungsreihe ist beendet.")
            if (!allowedFrom(before)) throw ConflictException("Dieser Statuswechsel ist für die Sitzungsreihe nicht möglich.")
            MeetingSeriesTable.update({ MeetingSeriesTable.id eq id }) {
                it[status] = target
                it[updatedAt] = clock()
            }
            audit(current = current, kind = kind, id = id)
            toDto(loadSeries(id))
        }
    }

    override suspend fun deleteMeetingSeries(seriesId: String) {
        val current = member()
        throttle(current)
        val id = parseId(raw = seriesId, notFound = SERIES_NOT_FOUND)
        transaction {
            val row = lockForWrite(current = current, id = id)
            val hasMeetings =
                MeetingTable
                    .select(MeetingTable.id)
                    .where { MeetingTable.seriesId eq id }
                    .limit(1)
                    .count() > 0
            val hasTriggerRows =
                MeetingMinorityRequestTable
                    .select(MeetingMinorityRequestTable.id)
                    .where { MeetingMinorityRequestTable.seriesId eq id }
                    .limit(1)
                    .count() > 0 ||
                    MeetingSeriesTermNoticeTable
                        .select(MeetingSeriesTermNoticeTable.id)
                        .where { MeetingSeriesTermNoticeTable.seriesId eq id }
                        .limit(1)
                        .count() > 0
            if (hasMeetings ||
                hasTriggerRows
            ) {
                throw ConflictException("Zu dieser Reihe gibt es Sitzungen. Beenden Sie die Reihe, statt sie zu löschen.")
            }
            // The snapshot is taken BEFORE the rows go; the audit entry is the last write.
            val snapshot = snapshotOf(kind = MeetingSeriesAuditKind.DELETED, row = row)
            MeetingSeriesTemplateItemTable.deleteWhere { MeetingSeriesTemplateItemTable.seriesId eq id }
            MeetingSeriesTable.deleteWhere { MeetingSeriesTable.id eq id }
            MeetingSeriesAudit.record(actor = current, snapshot = snapshot)
        }
    }

    override suspend fun setMeetingSeriesTemplateItems(
        seriesId: String,
        items: List<MeetingSeriesTemplateItemInput>,
    ): MeetingSeriesDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = seriesId, notFound = SERIES_NOT_FOUND)
        return transaction {
            val row = lockForWrite(current = current, id = id)
            if (row[MeetingSeriesTable.status] == MeetingSeriesStatus.ENDED) throw ConflictException("Die Sitzungsreihe ist beendet.")
            if (items.size > MAX_TEMPLATE_ITEMS) throw BadRequestException("Höchstens $MAX_TEMPLATE_ITEMS Vorlagepunkte sind erlaubt.")
            val clean =
                items.map { item ->
                    val title = item.title.trim()
                    if (title.isEmpty() ||
                        title.length > 300
                    ) {
                        throw BadRequestException("Der Titel eines Vorlagepunkts muss 1 bis 300 Zeichen lang sein.")
                    }
                    val description = item.description?.trim()?.takeIf { it.isNotEmpty() }
                    if (description != null &&
                        description.length > 4000
                    ) {
                        throw BadRequestException("Die Beschreibung eines Vorlagepunkts ist zu lang.")
                    }
                    // V1.9.386: "Sonstiges" has a fixed title (the input title is ignored).
                    when (item.kind) {
                        AgendaItemKind.REGULAR -> Triple(title, description, AgendaItemKind.REGULAR)
                        AgendaItemKind.OTHER_BUSINESS -> Triple(OTHER_BUSINESS_TITLE, null, AgendaItemKind.OTHER_BUSINESS)
                        else -> throw BadRequestException("Dieser Typ ist für einen Vorlagepunkt nicht erlaubt.")
                    }
                }
            if (clean.count { it.third == AgendaItemKind.OTHER_BUSINESS } > 1) {
                throw BadRequestException("Höchstens ein Vorlagepunkt „Sonstiges“ ist erlaubt.")
            }
            // "Sonstiges" always comes last (stable for the other items).
            val ordered =
                clean.filter { it.third != AgendaItemKind.OTHER_BUSINESS } + clean.filter { it.third == AgendaItemKind.OTHER_BUSINESS }
            MeetingSeriesTemplateItemTable.deleteWhere { MeetingSeriesTemplateItemTable.seriesId eq id }
            ordered.forEachIndexed { index, (title, description, kind) ->
                MeetingSeriesTemplateItemTable.insert {
                    it[MeetingSeriesTemplateItemTable.id] = Uuid.random()
                    it[MeetingSeriesTemplateItemTable.seriesId] = id
                    it[position] = index + 1
                    it[MeetingSeriesTemplateItemTable.title] = title
                    it[MeetingSeriesTemplateItemTable.description] = description
                    it[MeetingSeriesTemplateItemTable.kind] = kind
                }
            }
            MeetingSeriesTable.update({ MeetingSeriesTable.id eq id }) { it[updatedAt] = clock() }
            audit(current = current, kind = MeetingSeriesAuditKind.TEMPLATE_UPDATED, id = id)
            toDto(loadSeries(id))
        }
    }

    // ---------------------------------------------------------------- Sitzung: change and invitation record

    override suspend fun updateMeeting(
        meetingId: String,
        input: MeetingUpdateInput,
    ): MeetingUpdateResultDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = meetingId, notFound = MEETING_NOT_FOUND)
        val title = input.title.trim()
        val location = input.location?.trim()?.takeIf { it.isNotEmpty() }
        return transaction {
            val locked = lockMeeting(current = current, id = id)
            if (locked[MeetingTable.status] != MeetingStatus.PLANNED || locked[MeetingTable.openedAt] != null) {
                throw ConflictException("Nur eine angesetzte, noch nicht eröffnete Sitzung kann geändert werden.")
            }
            if (title.isEmpty() || title.length > 300) throw BadRequestException("Der Titel muss 1 bis 300 Zeichen lang sein.")
            if (location != null && location.length > 300) throw BadRequestException("Der Ort darf höchstens 300 Zeichen lang sein.")
            MeetingMinorityOperations.assertWithinDeadline(meeting = locked, at = input.scheduledAt)
            // V1.9.386: the date must keep the chain in order (cancelled links do not count).
            if (input.scheduledAt != locked[MeetingTable.scheduledAt]) {
                MeetingChain.assertOrderOnReschedule(row = locked, newAt = input.scheduledAt)
            }
            val sourceId = locked[MeetingTable.protocolApprovalSourceMeetingId]
            if (sourceId != null) {
                val sourceAt =
                    MeetingTable
                        .select(MeetingTable.scheduledAt)
                        .where {
                            MeetingTable.id eq sourceId
                        }.singleOrNull()
                        ?.get(MeetingTable.scheduledAt)
                if (sourceAt != null && input.scheduledAt <= sourceAt) {
                    throw ConflictException(
                        "Auf dieser Sitzung steht die Genehmigung des Protokolls einer früheren Sitzung; der Termin muss danach liegen.",
                    )
                }
            }
            val changed =
                buildList {
                    if (title != locked[MeetingTable.title]) add("title")
                    if (input.scheduledAt != locked[MeetingTable.scheduledAt]) add("scheduledAt")
                    if (location != locked[MeetingTable.location]) add("location")
                    if (input.format != locked[MeetingTable.format]) add("format")
                }
            if (changed.isNotEmpty()) {
                val oldDate = locked[MeetingTable.scheduledAt].date
                val newDate = input.scheduledAt.date
                val oldDeadline = locked[MeetingTable.noticeDeadline]
                val shiftDays = (newDate.toEpochDays() - oldDate.toEpochDays()).toLong()
                val newDeadline = oldDeadline?.plus(shiftDays, DateTimeUnit.DAY)
                val newMotionDeadline = locked[MeetingTable.motionDeadline]?.plus(shiftDays, DateTimeUnit.DAY)
                MeetingTable.update({ MeetingTable.id eq id }) {
                    it[MeetingTable.title] = title
                    it[scheduledAt] = input.scheduledAt
                    it[MeetingTable.location] = location
                    it[format] = input.format
                    if (oldDeadline != null && shiftDays != 0L) {
                        it[noticeDeadline] = newDeadline
                        // A deadline that moves back makes the reminder due again.
                        if (shiftDays > 0) it[invitationReminderSentAt] = null
                    }
                    // V1.9.376: the motion deadline moves with the Sitzung (motions already scheduled stay scheduled).
                    if (newMotionDeadline != null && shiftDays != 0L) it[motionDeadline] = newMotionDeadline
                }
                MeetingAudit.record(
                    actor = current,
                    snapshot =
                        MeetingAuditSnapshot(
                            kind = MeetingAuditKind.UPDATED,
                            meetingId = id.toString(),
                            committeeId = locked[MeetingTable.committeeId].toString(),
                            seriesId = locked[MeetingTable.seriesId]?.toString(),
                            scheduledAtBefore = locked[MeetingTable.scheduledAt],
                            scheduledAtAfter = input.scheduledAt,
                            changedFields = changed,
                        ),
                )
            }
            val meeting = loadMeetingDto(id)
            val ref =
                MeetingEventLinkStore.linkedEventRefs(
                    meetings = listOf(meeting),
                    caller = current,
                    wallNow = OrganizationTimeZone.wallNowOf(clock()),
                )[meeting.id]
            val differs = ref?.difference?.let { it.startsAtDiffers || it.locationDiffers || it.onlineDiffers } ?: false
            MeetingUpdateResultDto(meeting = if (ref != null) meeting.copy(linkedEvent = ref) else meeting, linkedEventDiffers = differs)
        }
    }

    override suspend fun recordMeetingInvitation(
        meetingId: String,
        input: MeetingInvitationRecordInput,
    ): MeetingDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = meetingId, notFound = MEETING_NOT_FOUND)
        return transaction {
            val locked = lockMeeting(current = current, id = id)
            if (locked[MeetingTable.status] !=
                MeetingStatus.PLANNED
            ) {
                throw ConflictException("Nur bei einer angesetzten Sitzung kann der Versand vermerkt werden.")
            }
            if (input.sentOn >
                OrganizationTimeZone.dateOf(clock())
            ) {
                throw BadRequestException("Das Versanddatum darf nicht in der Zukunft liegen.")
            }
            // Same gate as the mail dispatcher: no invitation (manual or mailed) before the lead confirmed the lowered-quorum notice.
            if (locked[MeetingTable.quorumRelief] && locked[MeetingTable.quorumReliefNoticeConfirmedAt] == null) {
                throw ConflictException(
                    "Bitte bestätigen Sie zuerst den Hinweis zur abgesenkten Beschlussfähigkeit dieser Wiederholungssitzung.",
                )
            }
            MeetingTable.update({ MeetingTable.id eq id }) {
                it[invitationConfirmedAt] = clock()
                it[invitationConfirmedBy] = current.memberId
                it[invitationChannel] = input.channel
                it[invitationSentOn] = input.sentOn
            }
            MeetingAudit.record(
                actor = current,
                snapshot =
                    MeetingAuditSnapshot(
                        kind = MeetingAuditKind.INVITATION_RECORDED,
                        meetingId = id.toString(),
                        committeeId = locked[MeetingTable.committeeId].toString(),
                        seriesId = locked[MeetingTable.seriesId]?.toString(),
                        invitationChannel = input.channel,
                        invitationSentOn = input.sentOn,
                    ),
            )
            withLink(current = current, meeting = loadMeetingDto(id))
        }
    }

    override suspend fun clearMeetingInvitationRecord(meetingId: String): MeetingDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = meetingId, notFound = MEETING_NOT_FOUND)
        return transaction {
            val locked = lockMeeting(current = current, id = id)
            if (locked[MeetingTable.status] !=
                MeetingStatus.PLANNED
            ) {
                throw ConflictException("Nur bei einer angesetzten Sitzung kann der Vermerk gelöscht werden.")
            }
            if (locked[MeetingTable.invitationConfirmedAt] != null) {
                MeetingTable.update({ MeetingTable.id eq id }) {
                    it[invitationConfirmedAt] = null
                    it[invitationConfirmedBy] = null
                    it[invitationChannel] = null
                    it[invitationSentOn] = null
                }
                MeetingAudit.record(
                    actor = current,
                    snapshot =
                        MeetingAuditSnapshot(
                            kind = MeetingAuditKind.INVITATION_RECORD_CLEARED,
                            meetingId = id.toString(),
                            committeeId = locked[MeetingTable.committeeId].toString(),
                            seriesId = locked[MeetingTable.seriesId]?.toString(),
                        ),
                )
            }
            withLink(current = current, meeting = loadMeetingDto(id))
        }
    }

    // ---------------------------------------------------------------- wave 3: triggers

    override suspend fun replaceMeeting(
        meetingId: String,
        input: MeetingReplacementInput,
    ): MeetingDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = meetingId, notFound = MEETING_NOT_FOUND)
        return transaction {
            val newId = MeetingTriggerOperations.replace(actor = current, sourceId = id, input = input, now = clock())
            withLink(current = current, meeting = loadMeetingDto(newId))
        }
    }

    override suspend fun confirmQuorumReliefNotice(meetingId: String): MeetingDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = meetingId, notFound = MEETING_NOT_FOUND)
        return transaction {
            MeetingTriggerOperations.confirmQuorumReliefNotice(actor = current, meetingId = id, now = clock())
            withLink(current = current, meeting = loadMeetingDto(id))
        }
    }

    override suspend fun addNextMeetingItem(
        meetingId: String,
        input: NextMeetingItemInput,
    ): String {
        val current = member()
        throttle(current)
        val id = parseId(raw = meetingId, notFound = MEETING_NOT_FOUND)
        return transaction {
            MeetingTriggerOperations
                .addNextMeetingItem(
                    actor = current,
                    meetingId = id,
                    proposedAt = input.nextSittingAt,
                    now = clock(),
                ).toString()
        }
    }

    override suspend fun applyNextMeetingDecision(agendaItemId: String): NextMeetingDecisionResultDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = agendaItemId, notFound = MEETING_NOT_FOUND)
        return transaction { MeetingTriggerOperations.applyNextMeetingDecision(actor = current, itemId = id, now = clock()) }
    }

    override suspend fun listMinorityRequests(committeeId: String): List<MinorityRequestDto> {
        val current = member()
        val cId = parseId(raw = committeeId, notFound = SERIES_NOT_FOUND)
        return transaction { MeetingMinorityOperations.list(actor = current, committeeId = cId, now = clock()) }
    }

    override suspend fun createMinorityRequest(input: MinorityRequestInput): MinorityRequestDto {
        val current = member()
        throttle(current)
        val cId = parseId(raw = input.committeeId, notFound = SERIES_NOT_FOUND)
        return transaction {
            requireSwitchOn()
            val id =
                MeetingMinorityOperations.create(
                    actor = current,
                    input = input,
                    committeeId = cId,
                    policy = votingPolicy(),
                    now = clock(),
                )
            MeetingMinorityOperations.dto(actor = current, requestId = id)
        }
    }

    override suspend fun supportMinorityRequest(requestId: String): MinorityRequestDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = requestId, notFound = SERIES_NOT_FOUND)
        return transaction {
            requireSwitchOn()
            MeetingMinorityOperations.support(actor = current, requestId = id, policy = votingPolicy(), now = clock())
            MeetingMinorityOperations.dto(actor = current, requestId = id)
        }
    }

    override suspend fun withdrawMinorityRequest(requestId: String): MinorityRequestDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = requestId, notFound = SERIES_NOT_FOUND)
        return transaction {
            MeetingMinorityOperations.withdraw(actor = current, requestId = id)
            MeetingMinorityOperations.dto(actor = current, requestId = id)
        }
    }

    override suspend fun conveneMinorityRequest(
        requestId: String,
        input: MinorityConveneInput,
    ): MinorityRequestDto {
        val current = member()
        throttle(current)
        val id = parseId(raw = requestId, notFound = SERIES_NOT_FOUND)
        return transaction {
            requireSwitchOn()
            MeetingMinorityOperations.convene(actor = current, requestId = id, input = input, now = clock())
            MeetingMinorityOperations.dto(actor = current, requestId = id)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun zone(): ZoneId = ZoneId.of(OrganizationTimeZone.current().id)

    private fun requireManage(
        current: CurrentMember,
        committeeId: Uuid,
    ) {
        if (!current.canRecordForMeeting(committeeId)) throw NotFoundException(SERIES_NOT_FOUND)
        if (!current.canManageCommittee(committeeId)) throw ForbiddenException()
    }

    /** Locks the series row, checks the caller's right (none -> "not found", read-only -> forbidden) and the instance switch. */
    private fun lockForWrite(
        current: CurrentMember,
        id: Uuid,
    ): ResultRow {
        val row =
            MeetingSeriesTable
                .selectAll()
                .where { MeetingSeriesTable.id eq id }
                .forUpdate()
                .singleOrNull()
                ?: throw NotFoundException(SERIES_NOT_FOUND)
        requireManage(current = current, committeeId = row[MeetingSeriesTable.committeeId])
        requireSwitchOn()
        return row
    }

    /** Lock order: series (if any) -> Sitzung. Unknown id and missing right are the same "not found". */
    private fun lockMeeting(
        current: CurrentMember,
        id: Uuid,
    ): ResultRow {
        val probe = MeetingTable.selectAll().where { MeetingTable.id eq id }.singleOrNull() ?: throw NotFoundException(MEETING_NOT_FOUND)
        if (!current.canRecordForMeeting(probe[MeetingTable.committeeId])) throw NotFoundException(MEETING_NOT_FOUND)
        val seriesId = probe[MeetingTable.seriesId]
        if (seriesId !=
            null
        ) {
            MeetingSeriesTable
                .select(MeetingSeriesTable.id)
                .where { MeetingSeriesTable.id eq seriesId }
                .forUpdate()
                .toList()
        }
        return MeetingTable
            .selectAll()
            .where { MeetingTable.id eq id }
            .forUpdate()
            .single()
    }

    private fun loadMeetingDto(id: Uuid): MeetingDto =
        (MeetingTable innerJoin CommitteeTable)
            .selectAll()
            .where { MeetingTable.id eq id }
            .single()
            .toMeetingDto()

    private fun withLink(
        current: CurrentMember,
        meeting: MeetingDto,
    ): MeetingDto {
        val ref =
            MeetingEventLinkStore.linkedEventRefs(
                meetings = listOf(meeting),
                caller = current,
                wallNow = OrganizationTimeZone.wallNowOf(clock()),
            )[meeting.id]
        return if (ref != null) meeting.copy(linkedEvent = ref) else meeting
    }

    private fun loadSeries(id: Uuid): ResultRow = MeetingSeriesTable.selectAll().where { MeetingSeriesTable.id eq id }.single()

    private class Validated(
        val title: String,
        val body: String,
        val location: String?,
        val chair: Uuid?,
        val minuteTaker: Uuid?,
    )

    private fun validate(
        input: MeetingSeriesInput,
        requireFutureStart: Boolean,
    ): Validated {
        val title = input.titleTemplate.trim()
        if (title.isEmpty() || title.length > 280) throw BadRequestException("Der Titel der Vorlage muss 1 bis 280 Zeichen lang sein.")
        if (input.leadDays !in 1..180) throw BadRequestException("Der Vorlauf muss 1 bis 180 Tage betragen.")
        val noticeDays = input.noticeDays
        val endsOn = input.endsOn
        if (noticeDays != null && noticeDays !in 0..90) throw BadRequestException("Die Ladungsfrist muss 0 bis 90 Tage betragen.")
        if (input.reminderDays !in 0..90) throw BadRequestException("Die Erinnerung muss 0 bis 90 Tage vor der Ladungsfrist liegen.")
        if (noticeDays != null && noticeDays > input.leadDays) {
            throw BadRequestException("Die Ladungsfrist darf nicht länger sein als der Vorlauf.")
        }
        if (input.reminderDays > input.leadDays) throw BadRequestException("Die Erinnerung darf nicht früher liegen als der Vorlauf.")
        val location = input.defaultLocation?.trim()?.takeIf { it.isNotEmpty() }
        if (location != null && location.length > 300) throw BadRequestException("Der Ort darf höchstens 300 Zeichen lang sein.")
        if (endsOn != null && endsOn < input.dtstart.date) throw BadRequestException("Das Enddatum darf nicht vor dem Start liegen.")
        if (requireFutureStart && input.dtstart <= OrganizationTimeZone.wallNowOf(clock())) {
            throw BadRequestException("Der Start der Reihe muss in der Zukunft liegen.")
        }
        val body = MeetingSeriesRule.validate(rule = input.rule, dtstart = input.dtstart, zone = zone())
        if (noticeDays != null) {
            // The next Sitzung only appears after the previous one is HELD/CANCELLED (at the earliest on its slot day): a notice period longer than
            // the smallest slot distance would be overdue from the moment of creation.
            val minGap = MeetingSeriesRule.minGapDays(body = body, dtstart = input.dtstart, zone = zone())
            if (minGap != null && noticeDays > minGap) {
                throw BadRequestException(
                    "Die Ladungsfrist darf nicht länger sein als der kürzeste Abstand zwischen zwei Sitzungen der Reihe ($minGap Tage).",
                )
            }
        }
        val percent = input.minorityQuorumPercent
        val days = input.minorityDeadlineDays
        if ((percent == null) != (days == null)) {
            throw BadRequestException("Quorum und Frist des Minderheitsverlangens gehören zusammen.")
        }
        if (percent != null &&
            percent !in 1..100
        ) {
            throw BadRequestException("Das Quorum des Minderheitsverlangens muss 1 bis 100 Prozent betragen.")
        }
        if (days != null && days !in 1..180) throw BadRequestException("Die Frist des Minderheitsverlangens muss 1 bis 180 Tage betragen.")
        val motionDays = input.motionDeadlineDays
        if (motionDays != null && motionDays !in 1..90) throw BadRequestException("Die Antragsfrist muss 1 bis 90 Tage betragen.")
        if (motionDays != null && motionDays > input.leadDays) {
            throw BadRequestException("Die Antragsfrist darf nicht länger sein als der Vorlauf.")
        }
        if (input.autoInvitationBufferDays !in
            0..14
        ) {
            throw BadRequestException("Der Puffer des automatischen Versands muss 0 bis 14 Tage betragen.")
        }
        if (input.autoInvitationEnabled) {
            if (noticeDays == null) throw BadRequestException("Der automatische Versand braucht eine Ladungsfrist.")
            if (noticeDays + input.autoInvitationBufferDays > input.leadDays) {
                throw BadRequestException("Ladungsfrist und Puffer dürfen zusammen nicht länger sein als der Vorlauf.")
            }
        }
        val termLead = input.termElectionLeadDays
        if (termLead != null && termLead !in 7..365) throw BadRequestException("Der Wahlvorlauf muss 7 bis 365 Tage betragen.")
        val chair = input.defaultChairMemberId?.let { requireActiveMember(it) }
        val minuteTaker = input.defaultMinuteTakerMemberId?.let { requireActiveMember(it) }
        return Validated(title = title, body = body, location = location, chair = chair, minuteTaker = minuteTaker)
    }

    /** The same refusal for an unknown, malformed or inactive member: no id in the text (a vote on whether a member exists). */
    private fun requireActiveMember(raw: String): Uuid {
        val refusal = ConflictException("Die vorbelegte Leitung oder Protokollführung muss ein aktives Mitglied sein.")
        val id = runCatching { Uuid.parse(raw) }.getOrNull() ?: throw refusal
        val ok =
            MemberTable.select(MemberTable.id).where { (MemberTable.id eq id) and (MemberTable.status eq MemberStatus.ACTIVE) }.count() > 0
        if (!ok) throw refusal
        return id
    }

    private fun audit(
        current: CurrentMember,
        kind: MeetingSeriesAuditKind,
        id: Uuid,
    ) = MeetingSeriesAudit.record(actor = current, snapshot = snapshotOf(kind = kind, row = loadSeries(id)))

    private fun snapshotOf(
        kind: MeetingSeriesAuditKind,
        row: ResultRow,
    ): MeetingSeriesAuditSnapshot {
        val id = row[MeetingSeriesTable.id]
        return MeetingSeriesAuditSnapshot(
            kind = kind,
            seriesId = id.toString(),
            committeeId = row[MeetingSeriesTable.committeeId].toString(),
            status = row[MeetingSeriesTable.status],
            rrule = row[MeetingSeriesTable.rrule],
            dtstart = row[MeetingSeriesTable.dtstart],
            endsOn = row[MeetingSeriesTable.endsOn],
            leadDays = row[MeetingSeriesTable.leadDays],
            noticeDays = row[MeetingSeriesTable.noticeDays],
            reminderDays = row[MeetingSeriesTable.reminderDays],
            defaultFormat = row[MeetingSeriesTable.defaultFormat],
            defaultChairMemberId = row[MeetingSeriesTable.defaultChairMemberId]?.toString(),
            defaultMinuteTakerMemberId = row[MeetingSeriesTable.defaultMinuteTakerMemberId]?.toString(),
            minorityQuorumPercent = row[MeetingSeriesTable.minorityQuorumPercent],
            minorityDeadlineDays = row[MeetingSeriesTable.minorityDeadlineDays],
            termElectionLeadDays = row[MeetingSeriesTable.termElectionLeadDays],
            quorumReliefOnRepeat = row[MeetingSeriesTable.quorumReliefOnRepeat],
            motionDeadlineDays = row[MeetingSeriesTable.motionDeadlineDays],
            autoInvitationEnabled = row[MeetingSeriesTable.autoInvitationEnabled],
            autoInvitationBufferDays = row[MeetingSeriesTable.autoInvitationBufferDays],
            templateItemCount =
                MeetingSeriesTemplateItemTable
                    .select(MeetingSeriesTemplateItemTable.id)
                    .where {
                        MeetingSeriesTemplateItemTable.seriesId eq
                            id
                    }.count()
                    .toInt(),
        )
    }

    private fun toDto(row: ResultRow): MeetingSeriesDto {
        val id = row[MeetingSeriesTable.id]
        val items =
            MeetingSeriesTemplateItemTable
                .selectAll()
                .where { MeetingSeriesTemplateItemTable.seriesId eq id }
                .orderBy(MeetingSeriesTemplateItemTable.position to SortOrder.ASC)
                .map {
                    MeetingSeriesTemplateItemDto(
                        position = it[MeetingSeriesTemplateItemTable.position],
                        title = it[MeetingSeriesTemplateItemTable.title],
                        description = it[MeetingSeriesTemplateItemTable.description],
                        kind = it[MeetingSeriesTemplateItemTable.kind],
                    )
                }
        val rule = MeetingSeriesRule.readBack(row[MeetingSeriesTable.rrule])
        val start = row[MeetingSeriesTable.dtstart]
        return MeetingSeriesDto(
            id = id.toString(),
            committeeId = row[MeetingSeriesTable.committeeId].toString(),
            kind = row[MeetingSeriesTable.kind],
            titleTemplate = row[MeetingSeriesTable.titleTemplate],
            rule = rule,
            dtstart = start,
            endsOn = row[MeetingSeriesTable.endsOn],
            leadDays = row[MeetingSeriesTable.leadDays],
            noticeDays = row[MeetingSeriesTable.noticeDays],
            reminderDays = row[MeetingSeriesTable.reminderDays],
            defaultLocation = row[MeetingSeriesTable.defaultLocation],
            defaultFormat = row[MeetingSeriesTable.defaultFormat],
            defaultChairMemberId = row[MeetingSeriesTable.defaultChairMemberId]?.toString(),
            defaultMinuteTakerMemberId = row[MeetingSeriesTable.defaultMinuteTakerMemberId]?.toString(),
            status = row[MeetingSeriesTable.status],
            templateItems = items,
            nextSlot = if (row[MeetingSeriesTable.status] == MeetingSeriesStatus.ACTIVE) nextSlotOf(row) else null,
            createdAt = row[MeetingSeriesTable.createdAt],
            updatedAt = row[MeetingSeriesTable.updatedAt],
            minorityQuorumPercent = row[MeetingSeriesTable.minorityQuorumPercent],
            minorityDeadlineDays = row[MeetingSeriesTable.minorityDeadlineDays],
            termElectionLeadDays = row[MeetingSeriesTable.termElectionLeadDays],
            quorumReliefOnRepeat = row[MeetingSeriesTable.quorumReliefOnRepeat],
            motionDeadlineDays = row[MeetingSeriesTable.motionDeadlineDays],
            autoInvitationEnabled = row[MeetingSeriesTable.autoInvitationEnabled],
            autoInvitationBufferDays = row[MeetingSeriesTable.autoInvitationBufferDays],
            ruleSentence = "${RecurrenceSentence.frequencyOnly(rule)}, ${"%02d:%02d".format(start.hour, start.minute)} Uhr",
        )
    }

    /** The slot the planner will create next (for display); `null` on any problem -- a display value must never fail the call. */
    private fun nextSlotOf(row: ResultRow): LocalDateTime? =
        runCatching {
            val id = row[MeetingSeriesTable.id]
            val dtstart = row[MeetingSeriesTable.dtstart]
            val last =
                MeetingTable
                    .select(MeetingTable.seriesSlot)
                    .where { MeetingTable.seriesId eq id }
                    .orderBy(MeetingTable.seriesSlot to SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.get(MeetingTable.seriesSlot)
            val after = last ?: dtstart.toJavaLocalDateTime().minusMinutes(1).toKotlinLocalDateTime()
            val slot =
                MeetingSeriesRule.nextSlot(
                    body = row[MeetingSeriesTable.rrule],
                    dtstart = dtstart,
                    zone = zone(),
                    after = after,
                    today = OrganizationTimeZone.dateOf(clock()),
                    horizonDays = row[MeetingSeriesTable.leadDays] + SEARCH_HORIZON_EXTRA_DAYS,
                )
            val endsOn = row[MeetingSeriesTable.endsOn]
            if (slot != null && endsOn != null && slot.date > endsOn) null else slot
        }.getOrNull()
}
