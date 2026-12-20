package network.lapis.cloud.server.governance.invitation

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentPolicy
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.governance.series.MeetingSeriesSwitch
import network.lapis.cloud.server.member.MemberCountryStore
import network.lapis.cloud.server.rpc.eligibleMemberIds
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canManageCommittee
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.MeetingInvitationAuditKind
import network.lapis.cloud.shared.domain.MeetingInvitationAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingInvitationGapEntryDto
import network.lapis.cloud.shared.domain.MeetingInvitationGapReason
import network.lapis.cloud.shared.domain.MeetingInvitationGapsDto
import network.lapis.cloud.shared.domain.MeetingInvitationPreviewDto
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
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

private val logger = KotlinLogging.logger {}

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
        /** V1.9.378 -- `null` = may be mailed (consent valid or not required); only computed for members with an address. */
        val consentGap: InvitationConsentGap?,
    ) {
        val mailable: Boolean get() = hasAddress && consentGap == null
    }

    private data class Computed(
        val meeting: ResultRow,
        val kind: MeetingInvitationDispatchKind,
        val subject: String,
        val body: String,
        val recipients: List<Recipient>,
        val changed: List<String>,
        val agendaHash: String,
        val hash: String,
        val consentRequired: Boolean,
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
                recipientCount = c.recipients.count { it.mailable },
                skippedNoAddress = c.recipients.count { !it.hasAddress },
                unverifiedCount = c.recipients.count { it.mailable && it.unverified },
                changedFields = c.changed,
                previewHash = c.hash,
                skippedNoConsent = c.recipients.count { it.hasAddress && it.consentGap != null },
                consentRequired = c.consentRequired,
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
            // "All reached" only when nobody is left at all: somebody held back for lack of consent gets the consent message below.
            if (c.kind == MeetingInvitationDispatchKind.UPDATE &&
                c.changed.isEmpty() &&
                c.recipients.none { it.mailable } &&
                c.recipients.none { it.hasAddress && it.consentGap != null }
            ) {
                throw ConflictException("Seit dem letzten Versand hat sich nichts geändert, und alle Empfänger wurden bereits erreicht.")
            }
            if (c.hash != previewHash) throw ConflictException("Die Vorschau ist veraltet. Bitte laden Sie sie neu.")
            if (c.recipients.none { it.mailable }) {
                if (c.recipients.any { it.hasAddress && it.consentGap != null }) {
                    throw ConflictException(
                        "Kein Mitglied hat eine gültige Einwilligung in E-Mail-Einladungen. Bitte laden Sie auf anderem Weg ein.",
                    )
                }
                throw ConflictException("Es gibt keine Empfänger mit E-Mail-Adresse.")
            }
            val dispatchId =
                try {
                    insertDispatch(
                        meeting = meeting,
                        c = c,
                        clientRequestId = clientRequestId,
                        createdBy = current.memberId,
                        automatic = false,
                        now = clock(),
                    )
                } catch (e: ExposedSQLException) {
                    // The unique slots / client request id are the last line of defence behind the lock; never leak SQL text.
                    throw ConflictException("Der Versand konnte nicht angelegt werden: ein gleichzeitiger Versand wurde bereits erfasst.")
                }
            MeetingInvitationAudit.record(
                actor = current,
                snapshot =
                    MeetingInvitationAuditSnapshot(
                        kind = MeetingInvitationAuditKind.DISPATCHED,
                        meetingId = meetingId.toString(),
                        dispatchId = dispatchId.toString(),
                        dispatchKind = c.kind,
                        recipientCount = c.recipients.count { it.mailable },
                        skippedNoAddress = c.recipients.count { !it.hasAddress },
                        skippedNoConsent = c.recipients.count { it.hasAddress && it.consentGap != null },
                    ),
            )
            toDto(MeetingInvitationDispatchTable.selectAll().where { MeetingInvitationDispatchTable.id eq dispatchId }.single())
        }

    /**
     * The ONLY place that inserts a dispatch and its delivery rows (a tripwire test pins it). [createdBy] `null` + [automatic] = the system (series
     * poller): the DB CHECK `chk_mid_automatic` ties the two together. The caller holds the meeting lock and writes the audit entry afterwards.
     */
    private fun insertDispatch(
        meeting: ResultRow,
        c: Computed,
        clientRequestId: Uuid,
        createdBy: Uuid?,
        automatic: Boolean,
        now: LocalDateTime,
    ): Uuid {
        val meetingId = meeting[MeetingTable.id]
        val dispatchId = Uuid.random()
        // Without a single mail to send the dispatch is DONE at once: otherwise the active slot stayed taken until a worker runs.
        val nothingToSend = c.recipients.none { it.mailable }
        MeetingInvitationDispatchTable.insert {
            it[MeetingInvitationDispatchTable.id] = dispatchId
            it[MeetingInvitationDispatchTable.meetingId] = meetingId
            it[kind] = c.kind
            it[status] = if (nothingToSend) MeetingInvitationDispatchStatus.DONE else MeetingInvitationDispatchStatus.QUEUED
            it[activeSlot] = if (nothingToSend) null else meetingId
            it[consentRequired] = c.consentRequired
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
            it[recipientCount] = c.recipients.count { r -> r.mailable }
            it[skippedNoAddress] = c.recipients.count { r -> !r.hasAddress }
            it[unverifiedCount] = c.recipients.count { r -> r.mailable && r.unverified }
            it[MeetingInvitationDispatchTable.createdBy] = createdBy
            it[MeetingInvitationDispatchTable.automatic] = automatic
            it[createdAt] = now
            it[startedAt] = null
            it[finishedAt] = if (nothingToSend) now else null
        }
        MeetingInvitationDeliveryTable.batchInsert(c.recipients) { r ->
            this[MeetingInvitationDeliveryTable.id] = Uuid.random()
            this[MeetingInvitationDeliveryTable.dispatchId] = dispatchId
            this[MeetingInvitationDeliveryTable.memberId] = r.memberId
            this[MeetingInvitationDeliveryTable.status] =
                when {
                    !r.hasAddress -> MeetingInvitationDeliveryStatus.SKIPPED_NO_ADDRESS
                    r.consentGap != null -> MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT
                    else -> MeetingInvitationDeliveryStatus.PENDING
                }
            this[MeetingInvitationDeliveryTable.consentGap] = if (r.hasAddress) r.consentGap else null
            this[MeetingInvitationDeliveryTable.unverified] = r.unverified
            this[MeetingInvitationDeliveryTable.attemptCount] = 0
        }
        return dispatchId
    }

    /**
     * V1.9.376 -- phase E of the series poller: the INITIAL invitation of a series Sitzung, dispatched by the system. Own transaction; NEVER sends
     * (the worker does, like for a manual dispatch). `null` = nothing done (no audit entry). Everything is checked AGAIN under the locks (series, then
     * Sitzung -- the order of the series service), and every missing switch fails closed. Never re-sends: any earlier dispatch (also an uncertain or
     * interrupted one) rules the Sitzung out, and nothing is sent after the notice deadline. Recipients only come from [recipientsOf].
     */
    internal fun dispatchAutomatic(
        meetingId: Uuid,
        today: LocalDate,
    ): Uuid? =
        transaction {
            val probe = MeetingTable.selectAll().where { MeetingTable.id eq meetingId }.singleOrNull() ?: return@transaction null
            val seriesId = probe[MeetingTable.seriesId] ?: return@transaction null
            val series =
                MeetingSeriesTable
                    .selectAll()
                    .where { MeetingSeriesTable.id eq seriesId }
                    .forUpdate()
                    .singleOrNull()
                    ?: return@transaction null
            val meeting =
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.id eq meetingId }
                    .forUpdate()
                    .singleOrNull() ?: return@transaction null
            if (!MeetingSeriesSwitch.load()) return@transaction null
            val mail = MeetingInvitationMailSwitch.state()
            if (!mail.enabled || !mail.acknowledged) return@transaction null
            val deadline = meeting[MeetingTable.noticeDeadline]
            if (series[MeetingSeriesTable.status] != MeetingSeriesStatus.ACTIVE ||
                !series[MeetingSeriesTable.autoInvitationEnabled] ||
                meeting[MeetingTable.seriesId] != seriesId ||
                meeting[MeetingTable.status] != MeetingStatus.PLANNED ||
                deadline == null ||
                meeting[MeetingTable.invitationConfirmedAt] != null
            ) {
                return@transaction null
            }
            val buffer = series[MeetingSeriesTable.autoInvitationBufferDays]
            if (today > deadline || today < deadline.minus(buffer, DateTimeUnit.DAY) || meeting[MeetingTable.scheduledAt].date < today) {
                return@transaction null
            }
            val anyDispatch =
                MeetingInvitationDispatchTable
                    .select(MeetingInvitationDispatchTable.id)
                    .where { MeetingInvitationDispatchTable.meetingId eq meetingId }
                    .limit(1)
                    .count() > 0
            if (anyDispatch) return@transaction null
            val c =
                try {
                    compute(meeting)
                } catch (e: ConflictException) {
                    // e.g. the notice about a lowered quorum is not confirmed yet: a person has to act, the system does not guess.
                    logger.warn { "automatic invitation of meeting $meetingId skipped: ${e::class.simpleName}" }
                    return@transaction null
                } catch (e: BadRequestException) {
                    logger.warn { "automatic invitation of meeting $meetingId skipped: ${e::class.simpleName}" }
                    return@transaction null
                }
            if (c.kind != MeetingInvitationDispatchKind.INITIAL) return@transaction null
            // With the consent required a dispatch without any mail is still recorded (it takes the INITIAL slot; a later manual resend reaches
            // whoever consents afterwards). Without the requirement the behaviour is unchanged: nobody to mail, no dispatch.
            val nobody = if (c.consentRequired) c.recipients.isEmpty() else c.recipients.none { it.hasAddress }
            if (nobody) return@transaction null
            // A name-based (version 3) UUID can never collide with the random (version 4) ids of the client; the same Sitzung always yields the same id.
            val clientRequestId = Uuid.fromByteArray(uuid3Bytes("auto:$meetingId:INITIAL"))
            val dispatchId =
                try {
                    withSavepoint(name = "meeting_invitation_auto") {
                        insertDispatch(
                            meeting = meeting,
                            c = c,
                            clientRequestId = clientRequestId,
                            createdBy = null,
                            automatic = true,
                            now = clock(),
                        )
                    }
                } catch (e: ExposedSQLException) {
                    // A concurrent manual dispatch won the unique initial slot: nothing to do, never an error.
                    return@transaction null
                }
            MeetingInvitationAudit.record(
                actor = null,
                snapshot =
                    MeetingInvitationAuditSnapshot(
                        kind = MeetingInvitationAuditKind.DISPATCHED,
                        meetingId = meetingId.toString(),
                        dispatchId = dispatchId.toString(),
                        dispatchKind = c.kind,
                        recipientCount = c.recipients.count { it.mailable },
                        skippedNoAddress = c.recipients.count { !it.hasAddress },
                        skippedNoConsent = c.recipients.count { it.hasAddress && it.consentGap != null },
                        automatic = true,
                    ),
            )
            if (c.recipients.none { it.mailable }) auditFinishedWithoutMail(actor = null, c = c, dispatchId = dispatchId)
            dispatchId
        }

    /** V1.9.378 -- a dispatch without any mail is DONE at insert; the worker never sees it, so its end is audited here. */
    private fun auditFinishedWithoutMail(
        actor: CurrentMember?,
        c: Computed,
        dispatchId: Uuid,
    ) {
        MeetingInvitationAudit.record(
            actor = actor,
            snapshot =
                MeetingInvitationAuditSnapshot(
                    kind = MeetingInvitationAuditKind.FINISHED,
                    meetingId = c.meeting[MeetingTable.id].toString(),
                    dispatchId = dispatchId.toString(),
                    dispatchKind = c.kind,
                    recipientCount = 0,
                    skippedNoAddress = c.recipients.count { !it.hasAddress },
                    skippedNoConsent = c.recipients.count { it.hasAddress && it.consentGap != null },
                    sentCount = 0,
                    failedCount = 0,
                ),
        )
    }

    private fun uuid3Bytes(name: String): ByteArray {
        val u = java.util.UUID.nameUUIDFromBytes(name.toByteArray())
        return java.nio.ByteBuffer
            .allocate(16)
            .putLong(u.mostSignificantBits)
            .putLong(u.leastSignificantBits)
            .array()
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
        // Read ONCE: the preview hash, the delivery rows and the dispatch snapshot must agree.
        val consent = InvitationConsentSwitch.state()
        val audience = recipientsOf(committee = committee, scheduledAt = meeting[MeetingTable.scheduledAt], consent = consent)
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
        val audienceKey =
            recipients.joinToString(",") {
                "${it.memberId}:${if (it.hasAddress) 1 else 0}${if (it.unverified) 1 else 0}:${it.consentGap?.name ?: "-"}"
            }
        val hash = sha256("$meetingId|$kind|$subject|$body|$audienceKey|${consent.required}")
        return Computed(
            meeting = meeting,
            kind = kind,
            subject = subject,
            body = body,
            recipients = recipients,
            changed = changed,
            agendaHash = agendaHash,
            hash = hash,
            consentRequired = consent.required,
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
     * Everybody the committee's audience yields on the day of the Sitzung who is an ACTIVE member; a member without a usable address or without
     * a valid consent is kept (and counted) so the sender sees who will NOT get the mail. Sorted by id: stable hash.
     */
    private fun recipientsOf(
        committee: ResultRow,
        scheduledAt: LocalDateTime,
        consent: InvitationConsentSwitch.State,
    ): List<Recipient> {
        val ids = eligibleMemberIds(committeeRow = committee, scheduledDate = scheduledAt.date).toList()
        if (ids.size > MAX_RECIPIENTS) throw BadRequestException("Zu viele Empfänger für einen Versand (höchstens $MAX_RECIPIENTS).")
        if (ids.isEmpty()) return emptyList()
        val rows =
            MemberTable
                .select(MemberTable.id, MemberTable.email, MemberTable.emailVerifiedAt)
                .where { (MemberTable.id inList ids) and (MemberTable.status eq MemberStatus.ACTIVE) }
                .toList()
        val gaps =
            InvitationConsentPolicy.gaps(
                members =
                    rows.filter { hasAddress(it[MemberTable.email]) }.map {
                        InvitationConsentPolicy.MemberFacts(
                            memberId = it[MemberTable.id],
                            email = it[MemberTable.email],
                            emailVerified = it[MemberTable.emailVerifiedAt] != null,
                        )
                    },
                settings = consent,
            )
        return rows
            .map {
                Recipient(
                    memberId = it[MemberTable.id],
                    hasAddress = hasAddress(it[MemberTable.email]),
                    unverified = it[MemberTable.emailVerifiedAt] == null,
                    consentGap = gaps[it[MemberTable.id]],
                )
            }.sortedBy { it.memberId.toString() }
    }

    private fun hasAddress(email: String): Boolean = email.trim().let { it.isNotEmpty() && '@' in it }

    /**
     * V1.9.378 -- the audience of the Sitzung (read live) minus everybody a mail really reached, each with the reason. Never an e-mail address.
     * A member who simply still has to be mailed (no gap, no failed delivery) is NOT listed.
     */
    fun gaps(
        current: CurrentMember,
        meetingId: Uuid,
    ): MeetingInvitationGapsDto =
        transaction {
            val meeting = readAuthorized(current = current, meetingId = meetingId, lock = false)
            if (!MeetingInvitationMailSwitch.load()) {
                return@transaction MeetingInvitationGapsDto(
                    mailEnabled = false,
                    consentRequired = false,
                    dispatched = false,
                    audienceCount = 0,
                    sentCount = 0,
                    entries = emptyList(),
                )
            }
            val consent = InvitationConsentSwitch.state()
            val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }.single()
            val audience = recipientsOf(committee = committee, scheduledAt = meeting[MeetingTable.scheduledAt], consent = consent)
            val reached = reachedMemberIds(meetingId)
            // The newest delivery per member over all dispatches of this Sitzung.
            val last =
                (MeetingInvitationDeliveryTable innerJoin MeetingInvitationDispatchTable)
                    .select(
                        MeetingInvitationDeliveryTable.memberId,
                        MeetingInvitationDeliveryTable.status,
                        MeetingInvitationDispatchTable.createdAt,
                    ).where { MeetingInvitationDispatchTable.meetingId eq meetingId }
                    .orderBy(MeetingInvitationDispatchTable.createdAt to SortOrder.ASC)
                    .associate { it[MeetingInvitationDeliveryTable.memberId] to it[MeetingInvitationDeliveryTable.status] }
            val open =
                audience
                    .filter { it.memberId !in reached }
                    .mapNotNull { r -> gapReason(recipient = r, last = last[r.memberId])?.let { r.memberId to it } }
            val people =
                open
                    .map { it.first }
                    .chunked(LOOKUP_CHUNK)
                    .flatMap { ids -> MemberTable.selectAll().where { MemberTable.id inList ids }.toList() }
                    .associateBy { it[MemberTable.id] }
            val dispatched =
                MeetingInvitationDispatchTable
                    .select(MeetingInvitationDispatchTable.id)
                    .where { MeetingInvitationDispatchTable.meetingId eq meetingId }
                    .limit(1)
                    .count() > 0
            MeetingInvitationGapsDto(
                mailEnabled = true,
                consentRequired = consent.required,
                dispatched = dispatched,
                audienceCount = audience.size,
                sentCount = audience.count { it.memberId in reached },
                entries =
                    open
                        .mapNotNull { (memberId, reason) ->
                            val person = people[memberId] ?: return@mapNotNull null
                            MeetingInvitationGapEntryDto(
                                memberId = memberId.toString(),
                                displayName = person[MemberTable.displayName],
                                reason = reason,
                                hasPostalAddress = MemberCountryStore.hasPostalAddress(person),
                            )
                        }.sortedWith(compareBy({ it.displayName.lowercase() }, { it.memberId })),
            )
        }

    private fun gapReason(
        recipient: Recipient,
        last: MeetingInvitationDeliveryStatus?,
    ): MeetingInvitationGapReason? {
        if (!recipient.hasAddress) return MeetingInvitationGapReason.NO_ADDRESS
        return when (recipient.consentGap) {
            InvitationConsentGap.NONE -> MeetingInvitationGapReason.NO_CONSENT
            InvitationConsentGap.REVOKED -> MeetingInvitationGapReason.CONSENT_REVOKED
            InvitationConsentGap.ADDRESS_CHANGED -> MeetingInvitationGapReason.CONSENT_OLD_ADDRESS
            InvitationConsentGap.ONLINE_NOT_ACCEPTED -> MeetingInvitationGapReason.CONSENT_ONLINE_ONLY
            null ->
                when (last) {
                    MeetingInvitationDeliveryStatus.FAILED -> MeetingInvitationGapReason.DELIVERY_FAILED
                    MeetingInvitationDeliveryStatus.INTERRUPTED -> MeetingInvitationGapReason.DELIVERY_UNCERTAIN
                    MeetingInvitationDeliveryStatus.CANCELLED -> MeetingInvitationGapReason.DELIVERY_CANCELLED
                    else -> null
                }
        }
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
            automatic = row[MeetingInvitationDispatchTable.automatic],
            skippedNoConsent = counts[MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT] ?: 0,
            consentRequired = row[MeetingInvitationDispatchTable.consentRequired],
            failedCount =
                (counts[MeetingInvitationDeliveryStatus.FAILED] ?: 0) +
                    (counts[MeetingInvitationDeliveryStatus.INTERRUPTED] ?: 0) +
                    (counts[MeetingInvitationDeliveryStatus.SKIPPED_INELIGIBLE] ?: 0) +
                    (counts[MeetingInvitationDeliveryStatus.CANCELLED] ?: 0),
        )
    }

    companion object {
        const val MAX_RECIPIENTS = 5000
        private const val LOOKUP_CHUNK = 1000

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
