package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentAudit
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentPolicy
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentStore
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.mail.MailProviderState
import network.lapis.cloud.server.member.PeerNotifier
import network.lapis.cloud.server.member.lockMemberForProtectedWrite
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.PeerDecision
import network.lapis.cloud.server.security.PeerPolicy
import network.lapis.cloud.server.security.isPrivileged
import network.lapis.cloud.server.security.peerGuarded
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.InvitationConsentAuditKind
import network.lapis.cloud.shared.domain.InvitationConsentAuditSnapshot
import network.lapis.cloud.shared.domain.InvitationConsentEntryDto
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.MemberInvitationConsentAdminDto
import network.lapis.cloud.shared.domain.OwnInvitationConsentDto
import network.lapis.cloud.shared.domain.PeerAction
import network.lapis.cloud.shared.domain.RecordWrittenInvitationConsentInput
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IInvitationConsentService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private const val MEMBER_NOT_FOUND = "Mitglied nicht gefunden"
private const val MAX_ADDRESS = 254
private const val MAX_REFERENCE = 80
private val EARLIEST_GRANT = LocalDate(1990, 1, 1)

/**
 * V1.9.378 -- the RPC shell of the consent in e-mail invitations (see [IInvitationConsentService]). Own methods act on the caller only; the
 * others need BOARD/ADMIN and follow the peer protection of the member's protected data. All writes go through [InvitationConsentStore], audited
 * with ids, enums and dates only. The rate limiter (writes, per actor) is checked OUTSIDE any transaction.
 */
class InvitationConsentService(
    private val memberSource: () -> CurrentMember,
    private val rateLimiter: FederationInboxRateLimiter,
    private val mailProviderState: MailProviderState,
    private val notifyTargetAdmin: (targetId: Uuid, actorId: Uuid, occurredAt: LocalDateTime) -> Unit,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
    private val today: () -> LocalDate = { OrganizationTimeZone.today() },
) : IInvitationConsentService {
    internal constructor(
        call: ApplicationCall,
        rateLimiter: FederationInboxRateLimiter,
        mailProviderState: MailProviderState,
        peerNotifier: PeerNotifier,
    ) : this(
        memberSource = { resolveCurrentMember(call) },
        rateLimiter = rateLimiter,
        mailProviderState = mailProviderState,
        notifyTargetAdmin = { target, actor, at -> peerNotifier.protectedDataChanged(targetId = target, actorId = actor, occurredAt = at) },
    )

    private fun throttle(current: CurrentMember) {
        if (!rateLimiter.checkAndRecord("actor:${current.memberId}")) throw RateLimitedException()
    }

    private fun parseId(raw: String): Uuid = runCatching { Uuid.parse(raw) }.getOrNull() ?: throw NotFoundException(MEMBER_NOT_FOUND)

    private fun privileged(): CurrentMember {
        val current = memberSource()
        if (!current.isPrivileged) throw ForbiddenException()
        return current
    }

    override suspend fun getOwnInvitationConsent(): OwnInvitationConsentDto {
        val current = memberSource()
        return transaction { ownDto(current.memberId) }
    }

    override suspend fun grantOwnInvitationConsent(): OwnInvitationConsentDto {
        val current = memberSource()
        throttle(current)
        return transaction {
            val row = memberRow(memberId = current.memberId, lock = true)
            val settings = InvitationConsentSwitch.state()
            if (!settings.required || !settings.onlineAccepted) {
                throw ConflictException("Ihre Organisation nimmt derzeit keine online erteilten Einwilligungen an.")
            }
            val email = row[MemberTable.email].trim()
            if (!isAddress(email)) throw ConflictException("Zu Ihrem Konto ist keine E-Mail-Adresse hinterlegt.")
            if (row[MemberTable.emailVerifiedAt] == null) throw ConflictException("Ihre E-Mail-Adresse ist noch nicht bestätigt.")
            val grantedOn = today()
            val result =
                InvitationConsentStore.grant(
                    memberId = current.memberId,
                    address = email,
                    evidence = InvitationConsentEvidence.SELF_ONLINE,
                    grantedOn = grantedOn,
                    reference = null,
                    actor = current.memberId,
                    now = clock(),
                )
            val dto = ownDto(current.memberId)
            if (result.changed) {
                InvitationConsentAudit.record(
                    actor = current,
                    snapshot =
                        grantSnapshot(
                            result = result,
                            memberId = current.memberId,
                            evidence = InvitationConsentEvidence.SELF_ONLINE,
                            byAdmin = false,
                            grantedOn = grantedOn,
                        ),
                )
            }
            dto
        }
    }

    override suspend fun revokeOwnInvitationConsent(): OwnInvitationConsentDto {
        val current = memberSource()
        throttle(current)
        return transaction {
            val revoked =
                InvitationConsentStore.revoke(
                    memberId = current.memberId,
                    actor = current.memberId,
                    evidence = InvitationConsentEvidence.SELF_ONLINE,
                    now = clock(),
                )
            val dto = ownDto(current.memberId)
            if (revoked != null) {
                InvitationConsentAudit.record(
                    actor = current,
                    snapshot =
                        revokeSnapshot(
                            memberId = current.memberId,
                            consentId = revoked,
                            evidence = InvitationConsentEvidence.SELF_ONLINE,
                            byAdmin = false,
                        ),
                )
            }
            dto
        }
    }

    override suspend fun getMemberInvitationConsent(memberId: String): MemberInvitationConsentAdminDto {
        val current = privileged()
        val targetId = parseId(memberId)
        return transaction {
            val row = memberRow(memberId = targetId, lock = false)
            val targetRole =
                AccountTable
                    .selectAll()
                    .where { AccountTable.memberId eq targetId }
                    .singleOrNull()
                    ?.let { AccountRights.effectiveRole(it) }
            val decision =
                PeerPolicy.decide(
                    actorRole = current.role,
                    actorId = current.memberId,
                    targetRole = targetRole,
                    targetId = targetId,
                    action = PeerAction.READ_PROTECTED_DATA,
                    eligibleApprovers = 0,
                    mailConfigured = mailProviderState.isConfigured,
                )
            when (decision) {
                is PeerDecision.Mask ->
                    MemberInvitationConsentAdminDto(
                        memberId = targetId.toString(),
                        currentAddress = null,
                        gap = null,
                        history = emptyList(),
                        protectedTarget = true,
                    )
                is PeerDecision.Deny -> throw ForbiddenException()
                else -> adminDto(memberId = targetId, row = row)
            }
        }
    }

    override suspend fun recordWrittenInvitationConsent(input: RecordWrittenInvitationConsentInput): MemberInvitationConsentAdminDto {
        val current = privileged()
        throttle(current)
        val targetId = parseId(input.memberId)
        val address = input.address.trim()
        if (address.length > MAX_ADDRESS || !isAddress(address) || address.any { it.isISOControl() || it.isWhitespace() }) {
            throw BadRequestException("Ungültige E-Mail-Adresse.")
        }
        val reference = input.reference?.trim()?.takeIf { it.isNotEmpty() }
        if (reference != null && (reference.length > MAX_REFERENCE || reference.any { it.isISOControl() })) {
            throw BadRequestException("Das Aktenzeichen darf höchstens $MAX_REFERENCE Zeichen lang sein und keine Steuerzeichen enthalten.")
        }
        if (input.grantedOn > today() || input.grantedOn < EARLIEST_GRANT) {
            throw BadRequestException("Das Datum der Einwilligung darf nicht in der Zukunft und nicht vor 1990 liegen.")
        }
        return write(current = current, targetId = targetId) {
            val result =
                InvitationConsentStore.grant(
                    memberId = targetId,
                    address = address,
                    evidence = InvitationConsentEvidence.WRITTEN_ON_FILE,
                    grantedOn = input.grantedOn,
                    reference = reference,
                    actor = current.memberId,
                    now = clock(),
                )
            grantSnapshot(
                result = result,
                memberId = targetId,
                evidence = InvitationConsentEvidence.WRITTEN_ON_FILE,
                byAdmin = true,
                grantedOn = input.grantedOn,
            )
        }
    }

    override suspend fun revokeMemberInvitationConsent(memberId: String): MemberInvitationConsentAdminDto {
        val current = privileged()
        throttle(current)
        val targetId = parseId(memberId)
        return write(current = current, targetId = targetId) {
            InvitationConsentStore
                .revoke(memberId = targetId, actor = current.memberId, evidence = InvitationConsentEvidence.WRITTEN_ON_FILE, now = clock())
                ?.let {
                    revokeSnapshot(
                        memberId = targetId,
                        consentId = it,
                        evidence = InvitationConsentEvidence.WRITTEN_ON_FILE,
                        byAdmin = true,
                    )
                }
        }
    }

    /**
     * One privileged write for another (or the own) member under the peer protection; [block] returns the audit snapshot (`null` = nothing
     * changed). The audit entry is the LAST step; the other ADMIN is told after the commit.
     */
    private fun write(
        current: CurrentMember,
        targetId: Uuid,
        block: () -> InvitationConsentAuditSnapshot?,
    ): MemberInvitationConsentAdminDto {
        var notify = false
        val dto =
            peerGuarded(actor = current) {
                transaction {
                    val locked =
                        lockMemberForProtectedWrite(
                            current = current,
                            targetId = targetId,
                            memberIdText = targetId.toString(),
                            mailConfigured = mailProviderState.isConfigured,
                        )
                    if (locked.row[MemberTable.anonymizedAt] != null) throw NotFoundException(MEMBER_NOT_FOUND)
                    val snapshot = block()
                    notify = snapshot != null && locked.notifyTargetAdmin
                    val result = adminDto(memberId = targetId, row = locked.row)
                    if (snapshot != null) InvitationConsentAudit.record(actor = current, snapshot = snapshot)
                    result
                }
            }
        if (notify) notifyTargetAdmin(targetId, current.memberId, clock())
        return dto
    }

    private fun grantSnapshot(
        result: InvitationConsentStore.GrantResult,
        memberId: Uuid,
        evidence: InvitationConsentEvidence,
        byAdmin: Boolean,
        grantedOn: LocalDate,
    ) = InvitationConsentAuditSnapshot(
        kind = if (result.previousConsentId == null) InvitationConsentAuditKind.GRANTED else InvitationConsentAuditKind.REPLACED,
        memberId = memberId.toString(),
        consentId = result.consentId.toString(),
        previousConsentId = result.previousConsentId?.toString(),
        evidence = evidence,
        byAdmin = byAdmin,
        grantedOn = grantedOn,
    )

    private fun revokeSnapshot(
        memberId: Uuid,
        consentId: Uuid,
        evidence: InvitationConsentEvidence,
        byAdmin: Boolean,
    ) = InvitationConsentAuditSnapshot(
        kind = InvitationConsentAuditKind.REVOKED,
        memberId = memberId.toString(),
        consentId = consentId.toString(),
        evidence = evidence,
        byAdmin = byAdmin,
    )

    private fun isAddress(email: String): Boolean = email.isNotEmpty() && '@' in email

    /** Unknown and anonymized members answer identically. */
    private fun memberRow(
        memberId: Uuid,
        lock: Boolean,
    ): ResultRow {
        val query = MemberTable.selectAll().where { MemberTable.id eq memberId }
        val row =
            (if (lock) query.forMemberUpdate() else query).singleOrNull() ?: throw NotFoundException(MEMBER_NOT_FOUND)
        if (row[MemberTable.anonymizedAt] != null) throw NotFoundException(MEMBER_NOT_FOUND)
        return row
    }

    private fun gapOf(
        memberId: Uuid,
        row: ResultRow,
        settings: InvitationConsentSwitch.State,
    ): InvitationConsentGap? =
        InvitationConsentPolicy.gap(
            facts =
                InvitationConsentPolicy.MemberFacts(
                    memberId = memberId,
                    email = row[MemberTable.email],
                    emailVerified = row[MemberTable.emailVerifiedAt] != null,
                ),
            settings = settings,
        )

    private fun ownDto(memberId: Uuid): OwnInvitationConsentDto {
        val row = memberRow(memberId = memberId, lock = false)
        val settings = InvitationConsentSwitch.state()
        val email = row[MemberTable.email].trim()
        return OwnInvitationConsentDto(
            consentRequired = settings.required,
            onlineAccepted = settings.onlineAccepted,
            currentAddress = email.takeIf { isAddress(it) },
            addressVerified = row[MemberTable.emailVerifiedAt] != null,
            active =
                entries(InvitationConsentStore.history(memberId).filter { it[MemberInvitationMailConsentTable.revokedAt] == null })
                    .firstOrNull(),
            gap = gapOf(memberId = memberId, row = row, settings = settings),
        )
    }

    private fun adminDto(
        memberId: Uuid,
        row: ResultRow,
    ): MemberInvitationConsentAdminDto {
        val email = row[MemberTable.email].trim()
        return MemberInvitationConsentAdminDto(
            memberId = memberId.toString(),
            currentAddress = email.takeIf { isAddress(it) },
            gap = gapOf(memberId = memberId, row = row, settings = InvitationConsentSwitch.state()),
            history = entries(InvitationConsentStore.history(memberId)),
        )
    }

    private fun entries(rows: List<ResultRow>): List<InvitationConsentEntryDto> {
        val ids =
            rows
                .flatMap {
                    listOfNotNull(it[MemberInvitationMailConsentTable.recordedBy], it[MemberInvitationMailConsentTable.revokedBy])
                }.distinct()
        val names =
            if (ids.isEmpty()) {
                emptyMap()
            } else {
                MemberTable
                    .select(MemberTable.id, MemberTable.displayName)
                    .where { MemberTable.id inList ids }
                    .associate { it[MemberTable.id] to it[MemberTable.displayName] }
            }
        return rows.map {
            InvitationConsentEntryDto(
                id = it[MemberInvitationMailConsentTable.id].toString(),
                address = it[MemberInvitationMailConsentTable.address],
                evidence = it[MemberInvitationMailConsentTable.evidence],
                grantedOn = it[MemberInvitationMailConsentTable.grantedOn],
                reference = it[MemberInvitationMailConsentTable.reference],
                recordedAt = it[MemberInvitationMailConsentTable.recordedAt],
                recordedByName = names[it[MemberInvitationMailConsentTable.recordedBy]],
                revokedAt = it[MemberInvitationMailConsentTable.revokedAt],
                revokedByName = it[MemberInvitationMailConsentTable.revokedBy]?.let { id -> names[id] },
                revocationEvidence = it[MemberInvitationMailConsentTable.revocationEvidence],
            )
        }
    }
}
