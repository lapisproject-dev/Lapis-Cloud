package network.lapis.cloud.server.governance.series

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.governance.session.MeetingSessionAudit
import network.lapis.cloud.server.governance.session.ProtocolApprovalItems
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.electorateMemberIds
import network.lapis.cloud.server.rpc.isCommitteeEligible
import network.lapis.cloud.server.rpc.isCommitteeVoter
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MinorityConveneInput
import network.lapis.cloud.shared.domain.MinorityRequestAuditKind
import network.lapis.cloud.shared.domain.MinorityRequestAuditSnapshot
import network.lapis.cloud.shared.domain.MinorityRequestDto
import network.lapis.cloud.shared.domain.MinorityRequestInput
import network.lapis.cloud.shared.domain.MinorityRequestStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val REQUEST_NOT_FOUND = "Minderheitsverlangen nicht gefunden"
private const val COMMITTEE_NOT_FOUND = "Gremium nicht gefunden"

/** How long a minority request may collect supports before it expires. A fixed constant: the statute only fixes the quorum and the convene deadline. */
internal const val MINORITY_COLLECTION_DAYS = 90

/** A reached request whose convene deadline is at most this many days away is marked for a reminder. */
internal const val MINORITY_REMINDER_DAYS = 7

/** At most this many minority requests (any state) per member and committee within [MINORITY_QUOTA_DAYS] days. */
internal const val MINORITY_QUOTA_PER_PERIOD = 5
internal const val MINORITY_QUOTA_DAYS = 30

/** The list shows the newest requests only; the cap bounds the cost of a call however many rows exist. */
internal const val MINORITY_LIST_LIMIT = 200

/**
 * V1.9.375 (wave 3) -- minority request to convene a Sitzung. A voter of the committee asks for it, other voters support; once the quorum
 * (`minority_quorum_percent` of the electorate, rounded up, frozen at creation) is reached, the leadership has `minority_deadline_days` to set the
 * Sitzung ([convene]). All functions run INSIDE the caller's transaction; lock order series -> request -> (Sitzung) -> audit LAST.
 */
internal object MeetingMinorityOperations {
    private fun requiredFor(
        percent: Int,
        electorate: Int,
    ): Int = maxOf(1, (percent * electorate + 99) / 100)

    private fun committeeRow(id: Uuid): ResultRow =
        CommitteeTable.selectAll().where { CommitteeTable.id eq id }.singleOrNull() ?: throw NotFoundException(COMMITTEE_NOT_FOUND)

    private fun supportCount(requestId: Uuid): Int =
        MeetingMinoritySupportTable
            .select(MeetingMinoritySupportTable.id)
            .where { MeetingMinoritySupportTable.requestId eq requestId }
            .count()
            .toInt()

    private fun snapshot(
        kind: MinorityRequestAuditKind,
        row: ResultRow,
        meetingId: Uuid? = null,
    ) = MinorityRequestAuditSnapshot(
        kind = kind,
        requestId = row[MeetingMinorityRequestTable.id].toString(),
        committeeId = row[MeetingMinorityRequestTable.committeeId].toString(),
        seriesId = row[MeetingMinorityRequestTable.seriesId].toString(),
        status = row[MeetingMinorityRequestTable.status],
        requiredCount = row[MeetingMinorityRequestTable.requiredCount],
        supportCount = supportCount(row[MeetingMinorityRequestTable.id]),
        electorateCount = row[MeetingMinorityRequestTable.electorateCount],
        meetingId = meetingId?.toString(),
    )

    fun create(
        actor: CurrentMember,
        input: MinorityRequestInput,
        committeeId: Uuid,
        policy: VotingRightPolicy,
        now: LocalDateTime,
    ): Uuid {
        val committee = committeeRow(committeeId)
        val today = OrganizationTimeZone.dateOf(now)
        // The voter check comes FIRST and answers like an unknown committee: a non-voter learns neither that the committee exists nor whether a
        // minority request is configured there.
        if (!isCommitteeVoter(committeeRow = committee, scheduledDate = today, memberId = actor.memberId, policy = policy)) {
            throw NotFoundException(COMMITTEE_NOT_FOUND)
        }
        val series =
            MeetingSeriesTable
                .selectAll()
                .where {
                    (MeetingSeriesTable.committeeId eq committeeId) and (MeetingSeriesTable.status neq MeetingSeriesStatus.ENDED)
                }.forUpdate()
                .singleOrNull()
        val percent = series?.get(MeetingSeriesTable.minorityQuorumPercent)
        if (series == null || percent == null || !committee[CommitteeTable.active]) {
            throw ConflictException("Für dieses Gremium ist kein Minderheitenverlangen eingerichtet.")
        }
        val title = input.title.trim()
        if (title.isEmpty() || title.length > 300) throw BadRequestException("Der Titel muss 1 bis 300 Zeichen lang sein.")
        val reason = input.reason?.trim()?.takeIf { it.isNotEmpty() }
        if (reason != null && reason.length > 2000) throw BadRequestException("Die Begründung darf höchstens 2000 Zeichen lang sein.")
        // Quota over ALL states (a withdrawn or instantly reached request counts too): neither create+withdraw cycles nor a tiny electorate, where
        // every request is REACHED at once and frees its slot, may flood the committee.
        val since = LocalDateTime(date = now.date.minus(MINORITY_QUOTA_DAYS, DateTimeUnit.DAY), time = LocalTime(0, 0))
        val recent =
            MeetingMinorityRequestTable
                .select(MeetingMinorityRequestTable.id)
                .where {
                    (MeetingMinorityRequestTable.committeeId eq committeeId) and
                        (MeetingMinorityRequestTable.createdBy eq actor.memberId) and
                        (MeetingMinorityRequestTable.createdAt greaterEq since)
                }.count()
        if (recent >= MINORITY_QUOTA_PER_PERIOD) {
            throw ConflictException(
                "Sie haben in den letzten $MINORITY_QUOTA_DAYS Tagen schon $MINORITY_QUOTA_PER_PERIOD Minderheitsverlangen gestellt.",
            )
        }
        val electorate = electorateMemberIds(committeeRow = committee, scheduledDate = today, policy = policy).size
        if (electorate == 0) throw ConflictException("Das Gremium hat keine Stimmberechtigten.")
        val required = requiredFor(percent = percent, electorate = electorate)
        val id = Uuid.random()
        try {
            withSavepoint(name = "meeting_minority_create") {
                MeetingMinorityRequestTable.insert {
                    it[MeetingMinorityRequestTable.id] = id
                    it[MeetingMinorityRequestTable.committeeId] = committeeId
                    it[seriesId] = series[MeetingSeriesTable.id]
                    it[MeetingMinorityRequestTable.title] = title
                    it[MeetingMinorityRequestTable.reason] = reason
                    it[status] = MinorityRequestStatus.OPEN
                    it[openSlot] = "$committeeId:${actor.memberId}"
                    it[requiredCount] = required
                    it[electorateCount] = electorate
                    it[createdBy] = actor.memberId
                    it[createdAt] = now
                    it[expiresOn] = today.plus(MINORITY_COLLECTION_DAYS, DateTimeUnit.DAY)
                }
                MeetingMinoritySupportTable.insert {
                    it[MeetingMinoritySupportTable.id] = Uuid.random()
                    it[requestId] = id
                    it[memberId] = actor.memberId
                    it[createdAt] = now
                }
            }
        } catch (e: Exception) {
            if (e.isUniqueViolation()) throw ConflictException("Sie haben für dieses Gremium schon ein offenes Minderheitsverlangen.")
            throw e
        }
        MeetingMinorityAudit.record(actor = actor, snapshot = snapshot(kind = MinorityRequestAuditKind.CREATED, row = load(id = id)))
        markReachedIfDue(actor = actor, requestId = id, deadlineDays = series[MeetingSeriesTable.minorityDeadlineDays] ?: 1, now = now)
        return id
    }

    fun support(
        actor: CurrentMember,
        requestId: Uuid,
        policy: VotingRightPolicy,
        now: LocalDateTime,
    ) {
        val request = lockRequest(requestId)
        val committee = committeeRow(request[MeetingMinorityRequestTable.committeeId])
        val today = OrganizationTimeZone.dateOf(now)
        // A non-voter learns nothing about the request.
        if (!isCommitteeVoter(committeeRow = committee, scheduledDate = today, memberId = actor.memberId, policy = policy)) {
            throw NotFoundException(REQUEST_NOT_FOUND)
        }
        if (request[MeetingMinorityRequestTable.status] != MinorityRequestStatus.OPEN ||
            request[MeetingMinorityRequestTable.expiresOn] < today
        ) {
            throw ConflictException("Dieses Minderheitsverlangen nimmt keine Unterstützung mehr an.")
        }
        try {
            withSavepoint(name = "meeting_minority_support") {
                MeetingMinoritySupportTable.insert {
                    it[MeetingMinoritySupportTable.id] = Uuid.random()
                    it[MeetingMinoritySupportTable.requestId] = requestId
                    it[memberId] = actor.memberId
                    it[createdAt] = now
                }
            }
        } catch (e: Exception) {
            if (e.isUniqueViolation()) throw ConflictException("Sie unterstützen dieses Minderheitsverlangen schon.")
            throw e
        }
        MeetingMinorityAudit.record(
            actor = actor,
            snapshot = snapshot(kind = MinorityRequestAuditKind.SUPPORTED, row = load(id = requestId)),
        )
        val deadlineDays =
            MeetingSeriesTable
                .select(MeetingSeriesTable.minorityDeadlineDays)
                .where { MeetingSeriesTable.id eq request[MeetingMinorityRequestTable.seriesId] }
                .singleOrNull()
                ?.get(MeetingSeriesTable.minorityDeadlineDays) ?: 1
        markReachedIfDue(actor = actor, requestId = requestId, deadlineDays = deadlineDays, now = now)
    }

    fun withdraw(
        actor: CurrentMember,
        requestId: Uuid,
    ) {
        val request = lockRequest(requestId)
        if (request[MeetingMinorityRequestTable.createdBy] != actor.memberId) throw NotFoundException(REQUEST_NOT_FOUND)
        if (request[MeetingMinorityRequestTable.status] != MinorityRequestStatus.OPEN) {
            throw ConflictException("Nur ein offenes Minderheitsverlangen kann zurückgezogen werden.")
        }
        MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq requestId }) {
            it[status] = MinorityRequestStatus.WITHDRAWN
            it[openSlot] = null
        }
        MeetingMinorityAudit.record(
            actor = actor,
            snapshot = snapshot(kind = MinorityRequestAuditKind.WITHDRAWN, row = load(id = requestId)),
        )
    }

    /** OPEN -> REACHED once the support count meets the frozen requirement; the convene deadline starts then. Audit entry LAST. */
    private fun markReachedIfDue(
        actor: CurrentMember?,
        requestId: Uuid,
        deadlineDays: Int,
        now: LocalDateTime,
    ) {
        val request = load(id = requestId)
        if (request[MeetingMinorityRequestTable.status] != MinorityRequestStatus.OPEN) return
        if (supportCount(requestId) < request[MeetingMinorityRequestTable.requiredCount]) return
        val today = OrganizationTimeZone.dateOf(now)
        MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq requestId }) {
            it[status] = MinorityRequestStatus.REACHED
            it[openSlot] = null
            it[reachedAt] = now
            it[conveneDeadline] = today.plus(deadlineDays, DateTimeUnit.DAY)
        }
        MeetingMinorityAudit.record(actor = actor, snapshot = snapshot(kind = MinorityRequestAuditKind.REACHED, row = load(id = requestId)))
    }

    /** The leadership sets the Sitzung a reached request demands; it must take place within the convene deadline. Returns the new Sitzung id. */
    fun convene(
        actor: CurrentMember,
        requestId: Uuid,
        input: MinorityConveneInput,
        now: LocalDateTime,
    ): Uuid {
        val probe = load(id = requestId, notFound = true)
        val committeeId = probe[MeetingMinorityRequestTable.committeeId]
        if (!actor.canRecordForMeeting(committeeId)) throw NotFoundException(REQUEST_NOT_FOUND)
        val seriesId = probe[MeetingMinorityRequestTable.seriesId]
        val series = MeetingTriggerOperations.lockSeries(seriesId)
        val request = lockRequest(requestId)
        if (request[MeetingMinorityRequestTable.status] != MinorityRequestStatus.REACHED) {
            throw ConflictException("Zu diesem Minderheitsverlangen kann keine Sitzung mehr angesetzt werden.")
        }
        val deadline = request[MeetingMinorityRequestTable.conveneDeadline]
        if (input.scheduledAt <= OrganizationTimeZone.wallNowOf(now)) throw BadRequestException("Der Termin muss in der Zukunft liegen.")
        if (deadline != null && input.scheduledAt.date > deadline) {
            throw ConflictException("Die Sitzung muss spätestens am Ende der Frist stattfinden.")
        }
        val location = input.location?.trim()?.takeIf { it.isNotEmpty() } ?: series?.get(MeetingSeriesTable.defaultLocation)
        if (location != null && location.length > 300) throw BadRequestException("Der Ort darf höchstens 300 Zeichen lang sein.")
        val format =
            input.format ?: series?.get(MeetingSeriesTable.defaultFormat) ?: network.lapis.cloud.shared.domain.MeetingFormat.IN_PERSON
        val noticeDays = series?.get(MeetingSeriesTable.noticeDays)
        val meetingId =
            try {
                withSavepoint(name = "meeting_minority_convene") {
                    MeetingCreation.insert(
                        committeeId = committeeId,
                        title = request[MeetingMinorityRequestTable.title],
                        scheduledAt = input.scheduledAt,
                        location = location,
                        format = format,
                        calledBy = actor.memberId,
                        chair = null,
                        minuteTaker = null,
                        trigger = MeetingCreationTrigger.MINORITY_REQUEST,
                        seriesId = null,
                        seriesSlot = null,
                        previousMeetingId = null,
                        noticeDeadline = noticeDays?.let { input.scheduledAt.date.minus(it, DateTimeUnit.DAY) },
                        motionDeadline = MotionDeadline.forSlot(series = series, at = input.scheduledAt),
                        triggerSourceId = requestId,
                        now = now,
                    )
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) throw ConflictException("Zu diesem Minderheitsverlangen gibt es schon eine Sitzung.")
                throw e
            }
        MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq requestId }) {
            it[status] = MinorityRequestStatus.FULFILLED
            it[fulfilledMeetingId] = meetingId
        }
        val approvalAudits = ProtocolApprovalItems.onMeetingCreated(meetingId)
        approvalAudits.forEach { MeetingSessionAudit.record(actor = actor, snapshot = it) }
        MeetingAudit.record(
            actor = actor,
            snapshot =
                MeetingAuditSnapshot(
                    kind = MeetingAuditKind.MINORITY_CONVENED,
                    meetingId = meetingId.toString(),
                    committeeId = committeeId.toString(),
                    seriesId = seriesId.toString(),
                    trigger = MeetingCreationTrigger.MINORITY_REQUEST,
                    scheduledAtAfter = input.scheduledAt,
                    triggerSourceId = requestId.toString(),
                ),
        )
        MeetingMinorityAudit.record(
            actor = actor,
            snapshot = snapshot(kind = MinorityRequestAuditKind.CONVENED, row = load(id = requestId), meetingId = meetingId),
        )
        return meetingId
    }

    /**
     * Poller housekeeping, one request per call: an OPEN request past `expires_on` becomes EXPIRED; a REACHED request whose convene deadline is
     * within [MINORITY_REMINDER_DAYS] days (and still without a Sitzung) is marked once (`reminder_sent_at`, audited). The mark is the only effect --
     * the leadership sees it in the list; no mail is sent. Returns `true` when something changed.
     */
    fun housekeeping(
        requestId: Uuid,
        now: LocalDateTime,
    ): Boolean {
        val request =
            MeetingMinorityRequestTable
                .selectAll()
                .where { MeetingMinorityRequestTable.id eq requestId }
                .forUpdate()
                .singleOrNull()
                ?: return false
        val today = OrganizationTimeZone.dateOf(now)
        when (request[MeetingMinorityRequestTable.status]) {
            MinorityRequestStatus.OPEN ->
                if (request[MeetingMinorityRequestTable.expiresOn] < today) {
                    MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq requestId }) {
                        it[status] = MinorityRequestStatus.EXPIRED
                        it[openSlot] = null
                    }
                    MeetingMinorityAudit.record(
                        actor = null,
                        snapshot = snapshot(kind = MinorityRequestAuditKind.EXPIRED, row = load(id = requestId)),
                    )
                    return true
                }
            MinorityRequestStatus.REACHED -> {
                val deadline = request[MeetingMinorityRequestTable.conveneDeadline]
                if (deadline != null &&
                    request[MeetingMinorityRequestTable.reminderSentAt] == null &&
                    today >= deadline.minus(MINORITY_REMINDER_DAYS, DateTimeUnit.DAY)
                ) {
                    MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq requestId }) { it[reminderSentAt] = now }
                    MeetingMinorityAudit.record(
                        actor = null,
                        snapshot = snapshot(kind = MinorityRequestAuditKind.REMINDER_MARKED, row = load(id = requestId)),
                    )
                    return true
                }
            }
            else -> Unit
        }
        return false
    }

    /** Ids of requests the poller has to look at: OPEN past their collection window, REACHED without a reminder mark. Capped. */
    fun housekeepingCandidates(
        today: LocalDate,
        limit: Int,
    ): List<Uuid> {
        val expired =
            MeetingMinorityRequestTable
                .select(MeetingMinorityRequestTable.id)
                .where {
                    (MeetingMinorityRequestTable.status eq MinorityRequestStatus.OPEN) and
                        (MeetingMinorityRequestTable.expiresOn less today)
                }.orderBy(MeetingMinorityRequestTable.id to SortOrder.ASC)
                .limit(limit)
                .map { it[MeetingMinorityRequestTable.id] }
        val reached =
            MeetingMinorityRequestTable
                .select(MeetingMinorityRequestTable.id)
                // The filter belongs in the query: REACHED is not terminal, so rows with a reminder mark pile up and would starve the cap.
                .where {
                    (MeetingMinorityRequestTable.status eq MinorityRequestStatus.REACHED) and
                        MeetingMinorityRequestTable.reminderSentAt.isNull() and
                        // Only rows that are already due: far-off deadlines must not occupy the cap and starve other committees.
                        (MeetingMinorityRequestTable.conveneDeadline lessEq today.plus(MINORITY_REMINDER_DAYS, DateTimeUnit.DAY))
                }.orderBy(MeetingMinorityRequestTable.id to SortOrder.ASC)
                .limit(limit)
                .map { it[MeetingMinorityRequestTable.id] }
        return (expired + reached).take(limit)
    }

    // ---------------------------------------------------------------- the convene deadline keeps binding the Sitzung

    /** A Sitzung that really took place: HELD AND opened. A bare status flip to HELD without opening does not end the minority's right. */
    private fun reallyHeld(row: ResultRow): Boolean = row[MeetingTable.status] == MeetingStatus.HELD && row[MeetingTable.openedAt] != null

    /**
     * The convene deadline that still binds [meeting]: its own when it was convened by a minority request, or -- for a replacement -- the one of
     * the Sitzung it replaces, however long the replacement chain is (it is acyclic by construction; the visited set only guards against corrupt
     * data). `null` when nothing binds it: a Sitzung that really took place (HELD and opened)ends the chain (a replaced predecessor is CANCELLED and keeps binding).
     */
    fun bindingDeadline(meeting: ResultRow): LocalDate? {
        var current = meeting
        val seen = HashSet<Uuid>()
        while (true) {
            if (reallyHeld(current)) return null
            if (!seen.add(current[MeetingTable.id])) return null
            if (current[MeetingTable.trigger] == MeetingCreationTrigger.MINORITY_REQUEST) {
                val requestId = current[MeetingTable.triggerSourceId] ?: return null
                return MeetingMinorityRequestTable
                    .select(MeetingMinorityRequestTable.conveneDeadline)
                    .where { MeetingMinorityRequestTable.id eq requestId }
                    .singleOrNull()
                    ?.get(MeetingMinorityRequestTable.conveneDeadline)
            }
            val previous = current[MeetingTable.replacesMeetingId] ?: return null
            current = MeetingTable.selectAll().where { MeetingTable.id eq previous }.singleOrNull() ?: return null
        }
    }

    /** A Sitzung the minority demanded must not be marked HELD without having been opened (that would end the chain without a meeting). */
    fun assertNotMarkedHeldUnopened(meeting: ResultRow) {
        if (meeting[MeetingTable.openedAt] == null && bindingDeadline(meeting) != null) {
            throw ConflictException(
                "Diese Sitzung wurde von einer Minderheit verlangt; sie kann erst als gehalten markiert werden, wenn sie eröffnet wurde.",
            )
        }
    }

    /** A date change (move, replacement, next-meeting decision) of a Sitzung the minority demanded must stay within the convene deadline. */
    fun assertWithinDeadline(
        meeting: ResultRow,
        at: LocalDateTime,
    ) {
        val deadline = bindingDeadline(meeting) ?: return
        if (at.date > deadline) {
            throw ConflictException("Die Sitzung wurde von einer Minderheit verlangt; sie muss spätestens am $deadline stattfinden.")
        }
    }

    /** A Sitzung the minority demanded cannot simply be cancelled; it can be replaced by one within the deadline. */
    fun assertNotCancellable(meeting: ResultRow) {
        if (bindingDeadline(meeting) != null) {
            throw ConflictException(
                "Diese Sitzung wurde von einer Minderheit verlangt und kann nicht abgesagt werden. Ersetzen Sie sie durch eine Sitzung innerhalb der Frist.",
            )
        }
    }

    // ---------------------------------------------------------------- reading

    /** Requests of a committee that [actor] may see: the committee's voters and eligible members, and its recorders. */
    fun list(
        actor: CurrentMember,
        committeeId: Uuid,
        now: LocalDateTime,
    ): List<MinorityRequestDto> {
        val committee = committeeRow(committeeId)
        val recorder = actor.canRecordForMeeting(committeeId)
        val today = OrganizationTimeZone.dateOf(now)
        if (!recorder &&
            !isCommitteeEligible(committeeRow = committee, scheduledDate = today, memberId = actor.memberId)
        ) {
            throw NotFoundException(COMMITTEE_NOT_FOUND)
        }
        return MeetingMinorityRequestTable
            .selectAll()
            .where { MeetingMinorityRequestTable.committeeId eq committeeId }
            .orderBy(MeetingMinorityRequestTable.createdAt to SortOrder.DESC, MeetingMinorityRequestTable.id to SortOrder.DESC)
            .limit(MINORITY_LIST_LIMIT)
            .toList()
            .let { rows ->
                val ids = rows.map { it[MeetingMinorityRequestTable.id] }
                val counts = supportCounts(ids)
                val mine = supportedBy(ids = ids, memberId = actor.memberId)
                rows.map {
                    toDto(
                        actor = actor,
                        row = it,
                        recorder = recorder,
                        supportCount =
                            counts[it[MeetingMinorityRequestTable.id]] ?: 0,
                        supportedByMe = it[MeetingMinorityRequestTable.id] in mine,
                    )
                }
            }
    }

    private fun supportCounts(ids: List<Uuid>): Map<Uuid, Int> {
        if (ids.isEmpty()) return emptyMap()
        val count = MeetingMinoritySupportTable.id.count()
        return MeetingMinoritySupportTable
            .select(MeetingMinoritySupportTable.requestId, count)
            .where { MeetingMinoritySupportTable.requestId inList ids }
            .groupBy(MeetingMinoritySupportTable.requestId)
            .associate { it[MeetingMinoritySupportTable.requestId] to it[count].toInt() }
    }

    private fun supportedBy(
        ids: List<Uuid>,
        memberId: Uuid,
    ): Set<Uuid> {
        if (ids.isEmpty()) return emptySet()
        return MeetingMinoritySupportTable
            .select(MeetingMinoritySupportTable.requestId)
            .where { (MeetingMinoritySupportTable.requestId inList ids) and (MeetingMinoritySupportTable.memberId eq memberId) }
            .map { it[MeetingMinoritySupportTable.requestId] }
            .toSet()
    }

    fun dto(
        actor: CurrentMember,
        requestId: Uuid,
    ): MinorityRequestDto {
        val row = load(id = requestId)
        val id = row[MeetingMinorityRequestTable.id]
        return toDto(
            actor = actor,
            row = row,
            recorder = actor.canRecordForMeeting(row[MeetingMinorityRequestTable.committeeId]),
            supportCount = supportCount(id),
            supportedByMe = id in supportedBy(ids = listOf(id), memberId = actor.memberId),
        )
    }

    private fun toDto(
        actor: CurrentMember,
        row: ResultRow,
        recorder: Boolean,
        supportCount: Int,
        supportedByMe: Boolean,
    ): MinorityRequestDto {
        val id = row[MeetingMinorityRequestTable.id]
        val mine = row[MeetingMinorityRequestTable.createdBy] == actor.memberId
        return MinorityRequestDto(
            id = id.toString(),
            committeeId = row[MeetingMinorityRequestTable.committeeId].toString(),
            seriesId = row[MeetingMinorityRequestTable.seriesId].toString(),
            title = row[MeetingMinorityRequestTable.title],
            reason = if (mine || recorder) row[MeetingMinorityRequestTable.reason] else null,
            status = row[MeetingMinorityRequestTable.status],
            requiredCount = row[MeetingMinorityRequestTable.requiredCount],
            electorateCount = row[MeetingMinorityRequestTable.electorateCount],
            supportCount = supportCount,
            createdByMe = mine,
            supportedByMe = supportedByMe,
            createdAt = row[MeetingMinorityRequestTable.createdAt],
            expiresOn = row[MeetingMinorityRequestTable.expiresOn],
            reachedAt = row[MeetingMinorityRequestTable.reachedAt],
            conveneDeadline = row[MeetingMinorityRequestTable.conveneDeadline],
            fulfilledMeetingId = row[MeetingMinorityRequestTable.fulfilledMeetingId]?.toString(),
        )
    }

    private fun load(
        id: Uuid,
        notFound: Boolean = false,
    ): ResultRow =
        MeetingMinorityRequestTable.selectAll().where { MeetingMinorityRequestTable.id eq id }.singleOrNull()
            ?: if (notFound) throw NotFoundException(REQUEST_NOT_FOUND) else error("minority request vanished inside its transaction")

    private fun lockRequest(id: Uuid): ResultRow =
        MeetingMinorityRequestTable
            .selectAll()
            .where { MeetingMinorityRequestTable.id eq id }
            .forUpdate()
            .singleOrNull()
            ?: throw NotFoundException(REQUEST_NOT_FOUND)
}
