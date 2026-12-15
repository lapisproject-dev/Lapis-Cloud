package network.lapis.cloud.server.governance.invitation

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.rpc.eligibleMemberIds
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canManageCommittee
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingInvitationAuditKind
import network.lapis.cloud.shared.domain.MeetingInvitationAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingInvitationPreviewDto
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.security.MessageDigest
import kotlin.uuid.Uuid

private const val MEETING_NOT_FOUND = "Sitzung nicht gefunden"
private const val SWITCH_OFF = "Der Einladungsversand per E-Mail ist auf dieser Instanz ausgeschaltet."

/**
 * V1.9.374 -- preview and dispatch of the invitation of a Sitzung by e-mail. The dispatch freezes subject, body and audience in ONE transaction
 * under the lock of the meeting row, so two concurrent dispatches serialize: the second sees the first one's active dispatch and is refused. A
 * retry of the same click ([dispatch] with the same `clientRequestId`) returns the existing dispatch and never mails twice. The mail itself is sent
 * later by [MeetingInvitationMailWorker] -- never from inside this transaction. Audit entry LAST.
 */
internal class MeetingInvitationDispatcher(
    private val clock: () -> LocalDateTime,
    private val publicBaseUrl: () -> String,
    private val language: () -> String,
) {
    internal data class Recipient(
        val memberId: Uuid,
        val hasAddress: Boolean,
        val unverified: Boolean,
    )

    private data class Computed(
        val meeting: ResultRow,
        val kind: MeetingInvitationDispatchKind,
        val subject: String,
        val body: String,
        val recipients: List<Recipient>,
        val changed: List<String>,
        val agendaHash: String,
        val hash: String,
    )

    fun preview(
        current: CurrentMember,
        meetingId: Uuid,
    ): MeetingInvitationPreviewDto =
        transaction {
            requireSwitchOn()
            val meeting = readAuthorized(current = current, meetingId = meetingId, lock = false)
            val c = compute(meeting)
            MeetingInvitationPreviewDto(
                meetingId = meetingId.toString(),
                kind = c.kind,
                subject = c.subject,
                bodyText = c.body,
                recipientCount = c.recipients.count { it.hasAddress },
                skippedNoAddress = c.recipients.count { !it.hasAddress },
                unverifiedCount = c.recipients.count { it.hasAddress && it.unverified },
                changedFields = c.changed,
                previewHash = c.hash,
            )
        }

    fun dispatch(
        current: CurrentMember,
        meetingId: Uuid,
        clientRequestId: Uuid,
        previewHash: String,
    ): MeetingInvitationDispatchDto =
        transaction {
            val meeting = readAuthorized(current = current, meetingId = meetingId, lock = true)
            // Idempotency FIRST (under the lock): a retry of a finished click answers with the first outcome, whatever happened since.
            val existing =
                MeetingInvitationDispatchTable
                    .selectAll()
                    .where { MeetingInvitationDispatchTable.clientRequestId eq clientRequestId }
                    .singleOrNull()
            if (existing != null) {
                if (existing[MeetingInvitationDispatchTable.meetingId] != meetingId ||
                    existing[MeetingInvitationDispatchTable.createdBy] != current.memberId
                ) {
                    throw ConflictException("Diese Anfrage-ID wurde bereits verwendet.")
                }
                return@transaction toDto(existing)
            }
            requireSwitchOn()
            if (meeting[MeetingTable.status] != MeetingStatus.PLANNED) {
                throw ConflictException("Nur zu einer angesetzten Sitzung kann eingeladen werden.")
            }
            val active =
                MeetingInvitationDispatchTable
                    .select(MeetingInvitationDispatchTable.id)
                    .where { MeetingInvitationDispatchTable.activeSlot eq meetingId }
                    .count() > 0
            if (active) throw ConflictException("Für diese Sitzung läuft bereits ein Versand.")
            val c = compute(meeting)
            if (c.kind == MeetingInvitationDispatchKind.UPDATE && c.changed.isEmpty() && c.recipients.none { it.hasAddress }) {
                throw ConflictException("Seit dem letzten Versand hat sich nichts geändert, und alle Empfänger wurden bereits erreicht.")
            }
            if (c.hash != previewHash) throw ConflictException("Die Vorschau ist veraltet. Bitte laden Sie sie neu.")
            if (c.recipients.none { it.hasAddress }) throw ConflictException("Es gibt keine Empfänger mit E-Mail-Adresse.")
            val dispatchId = Uuid.random()
            val now = clock()
            try {
                MeetingInvitationDispatchTable.insert {
                    it[MeetingInvitationDispatchTable.id] = dispatchId
                    it[MeetingInvitationDispatchTable.meetingId] = meetingId
                    it[kind] = c.kind
                    it[status] = MeetingInvitationDispatchStatus.QUEUED
                    it[activeSlot] = meetingId
                    it[initialSlot] = if (c.kind == MeetingInvitationDispatchKind.INITIAL) meetingId else null
                    it[MeetingInvitationDispatchTable.clientRequestId] = clientRequestId
                    it[MeetingInvitationDispatchTable.previewHash] = c.hash
                    it[subject] = c.subject
                    it[bodyText] = c.body
                    it[snapshotTitle] = meeting[MeetingTable.title]
                    it[snapshotScheduledAt] = meeting[MeetingTable.scheduledAt]
                    it[snapshotLocation] = meeting[MeetingTable.location]
                    it[snapshotFormat] = meeting[MeetingTable.format]
                    it[snapshotAgendaHash] = c.agendaHash
                    it[snapshotQuorumRelief] = meeting[MeetingTable.quorumRelief]
                    it[changedFields] = c.changed.takeIf { list -> list.isNotEmpty() }?.joinToString(",")
                    it[recipientCount] = c.recipients.count { r -> r.hasAddress }
                    it[skippedNoAddress] = c.recipients.count { r -> !r.hasAddress }
                    it[unverifiedCount] = c.recipients.count { r -> r.hasAddress && r.unverified }
                    it[createdBy] = current.memberId
                    it[createdAt] = now
                    it[startedAt] = null
                    it[finishedAt] = null
                }
            } catch (e: ExposedSQLException) {
                // The unique slots / client request id are the last line of defence behind the lock; never leak SQL text.
                throw ConflictException("Der Versand konnte nicht angelegt werden: ein gleichzeitiger Versand wurde bereits erfasst.")
            }
            MeetingInvitationDeliveryTable.batchInsert(c.recipients) { r ->
                this[MeetingInvitationDeliveryTable.id] = Uuid.random()
                this[MeetingInvitationDeliveryTable.dispatchId] = dispatchId
                this[MeetingInvitationDeliveryTable.memberId] = r.memberId
                this[MeetingInvitationDeliveryTable.status] =
                    if (r.hasAddress) MeetingInvitationDeliveryStatus.PENDING else MeetingInvitationDeliveryStatus.SKIPPED_NO_ADDRESS
                this[MeetingInvitationDeliveryTable.unverified] = r.unverified
                this[MeetingInvitationDeliveryTable.attemptCount] = 0
            }
            MeetingInvitationAudit.record(
                actor = current,
                snapshot =
                    MeetingInvitationAuditSnapshot(
                        kind = MeetingInvitationAuditKind.DISPATCHED,
                        meetingId = meetingId.toString(),
                        dispatchId = dispatchId.toString(),
                        dispatchKind = c.kind,
                        recipientCount = c.recipients.count { it.hasAddress },
                        skippedNoAddress = c.recipients.count { !it.hasAddress },
                    ),
            )
            toDto(MeetingInvitationDispatchTable.selectAll().where { MeetingInvitationDispatchTable.id eq dispatchId }.single())
        }

    fun list(
        current: CurrentMember,
        meetingId: Uuid,
    ): List<MeetingInvitationDispatchDto> =
        transaction {
            readAuthorized(current = current, meetingId = meetingId, lock = false)
            MeetingInvitationDispatchTable
                .selectAll()
                .where { MeetingInvitationDispatchTable.meetingId eq meetingId }
                .orderBy(MeetingInvitationDispatchTable.createdAt to SortOrder.DESC)
                .map { toDto(it) }
        }

    private fun requireSwitchOn() {
        if (!MeetingInvitationMailSwitch.load()) throw ConflictException(SWITCH_OFF)
    }

    /** Unknown meeting and "no right at all" answer identically; a recorder without the right to manage gets a plain refusal. */
    private fun readAuthorized(
        current: CurrentMember,
        meetingId: Uuid,
        lock: Boolean,
    ): ResultRow {
        val probe =
            MeetingTable.selectAll().where { MeetingTable.id eq meetingId }.singleOrNull() ?: throw NotFoundException(MEETING_NOT_FOUND)
        val committeeId = probe[MeetingTable.committeeId]
        if (!current.canRecordForMeeting(committeeId)) throw NotFoundException(MEETING_NOT_FOUND)
        if (!current.canManageCommittee(committeeId)) throw ForbiddenException("Keine Berechtigung für den Einladungsversand.")
        if (!lock) return probe
        return MeetingTable
            .selectAll()
            .where { MeetingTable.id eq meetingId }
            .forUpdate()
            .single()
    }

    private fun compute(meeting: ResultRow): Computed {
        val meetingId = meeting[MeetingTable.id]
        if (meeting[MeetingTable.quorumRelief] && meeting[MeetingTable.quorumReliefNoticeConfirmedAt] == null) {
            throw ConflictException(
                "Bitte bestätigen Sie zuerst den Hinweis zur abgesenkten Beschlussfähigkeit dieser Wiederholungssitzung.",
            )
        }
        val committee =
            CommitteeTable.selectAll().where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }.single()
        val agenda =
            AgendaItemTable
                .select(AgendaItemTable.title, AgendaItemTable.position)
                .where { AgendaItemTable.meetingId eq meetingId }
                .orderBy(AgendaItemTable.position to SortOrder.ASC)
                .map { it[AgendaItemTable.title] }
        val agendaHash = sha256(agenda.joinToString("\n"))
        val audience = recipientsOf(committee = committee, scheduledAt = meeting[MeetingTable.scheduledAt])
        // "Reached" = at least one delivery of this Sitzung really went out (SENT). Only that counts as an invitation -- a dispatch that ended
        // cancelled / failed / interrupted invited nobody and must not turn the next one into a mere "change".
        val reached = reachedMemberIds(meetingId)
        // The comparison base is the last dispatch that really delivered something (never one that invited nobody).
        val deliveredDispatchIds =
            (MeetingInvitationDeliveryTable innerJoin MeetingInvitationDispatchTable)
                .select(MeetingInvitationDispatchTable.id)
                .where {
                    (MeetingInvitationDispatchTable.meetingId eq meetingId) and
                        (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.SENT)
                }.map { it[MeetingInvitationDispatchTable.id] }
                .distinct()
        val previous =
            if (deliveredDispatchIds.isEmpty()) {
                null
            } else {
                MeetingInvitationDispatchTable
                    .selectAll()
                    .where { MeetingInvitationDispatchTable.id inList deliveredDispatchIds }
                    .orderBy(MeetingInvitationDispatchTable.createdAt to SortOrder.DESC)
                    .firstOrNull()
            }
        val hasInitial =
            MeetingInvitationDispatchTable
                .select(MeetingInvitationDispatchTable.id)
                .where { MeetingInvitationDispatchTable.initialSlot eq meetingId }
                .count() > 0
        val kind = if (hasInitial) MeetingInvitationDispatchKind.UPDATE else MeetingInvitationDispatchKind.INITIAL
        val changed =
            if (previous == null) {
                emptyList()
            } else {
                buildList {
                    if (previous[MeetingInvitationDispatchTable.snapshotTitle] != meeting[MeetingTable.title]) add("TITLE")
                    if (previous[MeetingInvitationDispatchTable.snapshotScheduledAt] !=
                        meeting[MeetingTable.scheduledAt]
                    ) {
                        add("SCHEDULED_AT")
                    }
                    if (previous[MeetingInvitationDispatchTable.snapshotLocation] != meeting[MeetingTable.location]) add("LOCATION")
                    if (previous[MeetingInvitationDispatchTable.snapshotFormat] != meeting[MeetingTable.format]) add("FORMAT")
                    if (previous[MeetingInvitationDispatchTable.snapshotAgendaHash] != agendaHash) add("AGENDA")
                }
            }
        // Stored kind: INITIAL only for the very first dispatch (the unique initial slot is never released). Wording: whoever was never reached
        // gets the invitation wording, whatever the stored kind; an UPDATE without a change is an explicit RESEND to those not reached yet.
        val recipients =
            if (kind == MeetingInvitationDispatchKind.UPDATE && changed.isEmpty()) audience.filter { it.memberId !in reached } else audience
        val textKind =
            if (kind == MeetingInvitationDispatchKind.INITIAL || changed.isEmpty() || reached.isEmpty()) {
                MeetingInvitationDispatchKind.INITIAL
            } else {
                MeetingInvitationDispatchKind.UPDATE
            }
        val content =
            MeetingInvitationTexts.Content(
                committeeName = committee[CommitteeTable.name],
                title = meeting[MeetingTable.title],
                scheduledAt = meeting[MeetingTable.scheduledAt],
                location = meeting[MeetingTable.location],
                format = meeting[MeetingTable.format],
                agenda = agenda,
                link = "${publicBaseUrl().trimEnd('/')}/app#/meetings/$meetingId",
                quorumRelief = meeting[MeetingTable.quorumRelief],
            )
        val lang = language()
        val subject = MeetingInvitationTexts.subject(kind = textKind, content = content, language = lang)
        val body = MeetingInvitationTexts.body(kind = textKind, content = content, language = lang)
        val audienceKey = recipients.joinToString(",") { "${it.memberId}:${if (it.hasAddress) 1 else 0}${if (it.unverified) 1 else 0}" }
        val hash = sha256("$meetingId|$kind|$subject|$body|$audienceKey")
        return Computed(
            meeting = meeting,
            kind = kind,
            subject = subject,
            body = body,
            recipients = recipients,
            changed = changed,
            agendaHash = agendaHash,
            hash = hash,
        )
    }

    private fun reachedMemberIds(meetingId: Uuid): Set<Uuid> =
        (MeetingInvitationDeliveryTable innerJoin MeetingInvitationDispatchTable)
            .select(MeetingInvitationDeliveryTable.memberId)
            .where {
                (MeetingInvitationDispatchTable.meetingId eq meetingId) and
                    (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.SENT)
            }.map { it[MeetingInvitationDeliveryTable.memberId] }
            .toSet()

    /**
     * Everybody the committee's audience yields on the day of the Sitzung who is an ACTIVE member; a member without a usable address is kept (and
     * counted) so the sender sees who will NOT get the mail. Sorted by id: stable hash.
     */
    private fun recipientsOf(
        committee: ResultRow,
        scheduledAt: LocalDateTime,
    ): List<Recipient> {
        val ids = eligibleMemberIds(committeeRow = committee, scheduledDate = scheduledAt.date).toList()
        if (ids.size > MAX_RECIPIENTS) throw BadRequestException("Zu viele Empfänger für einen Versand (höchstens $MAX_RECIPIENTS).")
        if (ids.isEmpty()) return emptyList()
        return MemberTable
            .select(MemberTable.id, MemberTable.email, MemberTable.emailVerifiedAt)
            .where { (MemberTable.id inList ids) and (MemberTable.status eq MemberStatus.ACTIVE) }
            .map {
                val address = it[MemberTable.email].trim()
                Recipient(
                    memberId = it[MemberTable.id],
                    hasAddress = address.isNotEmpty() && '@' in address,
                    unverified = it[MemberTable.emailVerifiedAt] == null,
                )
            }.sortedBy { it.memberId.toString() }
    }

    private fun toDto(row: ResultRow): MeetingInvitationDispatchDto {
        val id = row[MeetingInvitationDispatchTable.id]
        val counts =
            MeetingInvitationDeliveryTable
                .select(MeetingInvitationDeliveryTable.status)
                .where { MeetingInvitationDeliveryTable.dispatchId eq id }
                .groupingBy { it[MeetingInvitationDeliveryTable.status] }
                .eachCount()
        return MeetingInvitationDispatchDto(
            id = id.toString(),
            meetingId = row[MeetingInvitationDispatchTable.meetingId].toString(),
            kind = row[MeetingInvitationDispatchTable.kind],
            status = row[MeetingInvitationDispatchTable.status],
            subject = row[MeetingInvitationDispatchTable.subject],
            recipientCount = row[MeetingInvitationDispatchTable.recipientCount],
            skippedNoAddress = row[MeetingInvitationDispatchTable.skippedNoAddress],
            unverifiedCount = row[MeetingInvitationDispatchTable.unverifiedCount],
            pendingCount = counts[MeetingInvitationDeliveryStatus.PENDING] ?: 0,
            sentCount = counts[MeetingInvitationDeliveryStatus.SENT] ?: 0,
            failedCount =
                (counts[MeetingInvitationDeliveryStatus.FAILED] ?: 0) +
                    (counts[MeetingInvitationDeliveryStatus.INTERRUPTED] ?: 0) +
                    (counts[MeetingInvitationDeliveryStatus.SKIPPED_INELIGIBLE] ?: 0) +
                    (counts[MeetingInvitationDeliveryStatus.CANCELLED] ?: 0),
        )
    }

    companion object {
        const val MAX_RECIPIENTS = 5000

        internal fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** V1.9.374 -- the audit entries of an invitation dispatch ([AuditEntityType.MEETING_INVITATION]); `entityId` = the dispatch id. LAST step of the caller's transaction. */
internal object MeetingInvitationAudit {
    fun record(
        actor: CurrentMember?,
        snapshot: MeetingInvitationAuditSnapshot,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor?.memberId,
            actorRole = actor?.role,
            entityType = AuditEntityType.MEETING_INVITATION,
            entityId = Uuid.parse(requireNotNull(snapshot.dispatchId)),
            action = if (snapshot.kind == MeetingInvitationAuditKind.DISPATCHED) AuditAction.CREATE else AuditAction.UPDATE,
            after = Json.encodeToString(snapshot),
        )
    }
}
