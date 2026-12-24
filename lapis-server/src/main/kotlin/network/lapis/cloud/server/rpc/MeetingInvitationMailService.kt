package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.federation.FederationConfig
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.invitation.InvitationAcknowledgementMissingException
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatcher
import network.lapis.cloud.server.governance.invitation.MeetingInvitationMailSwitch
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.governanceReader
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchInput
import network.lapis.cloud.shared.domain.MeetingInvitationGapsDto
import network.lapis.cloud.shared.domain.MeetingInvitationMailSwitchDto
import network.lapis.cloud.shared.domain.MeetingInvitationPreviewDto
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.IMeetingInvitationMailService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private const val MEETING_NOT_FOUND = "Sitzung nicht gefunden"

/**
 * V1.9.374 -- the RPC shell of the invitation mail (see [IMeetingInvitationMailService]). The switch is ADMIN only and needs the statute
 * acknowledgement and a durable mail outbox (SMTP configured AND `LAPIS_SECRET_ENCRYPTION_KEY` set -- without it a restart would lose mails whose
 * delivery rows already say SENT); preview, dispatch and list need the right to manage the committee (uniform "not found" for everybody else). The rate limiter
 * is checked OUTSIDE any transaction. The mail itself is sent by `MeetingInvitationMailWorker`, never from here.
 */
class MeetingInvitationMailService(
    private val memberSource: () -> CurrentMember,
    /** The ADMIN-only organization switches carry no governance data and so are not behind the governance read gate. */
    private val adminSource: () -> CurrentMember = memberSource,
    private val rateLimiter: FederationInboxRateLimiter,
    private val durableOutbox: () -> Boolean,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
    publicBaseUrl: () -> String = { FederationConfig.publicBaseUrl },
    language: () -> String = { MailLanguageStore.loadOrDefault() },
) : IMeetingInvitationMailService {
    constructor(
        call: ApplicationCall,
        rateLimiter: FederationInboxRateLimiter,
        durableOutbox: () -> Boolean,
    ) : this(memberSource = {
        governanceReader(call)
    }, adminSource = { resolveCurrentMember(call) }, rateLimiter = rateLimiter, durableOutbox = durableOutbox)

    private val dispatcher = MeetingInvitationDispatcher(clock = clock, publicBaseUrl = publicBaseUrl, language = language)

    private fun throttle(current: CurrentMember) {
        if (!rateLimiter.checkAndRecord("actor:${current.memberId}")) throw RateLimitedException()
    }

    private fun parseId(raw: String): Uuid = runCatching { Uuid.parse(raw) }.getOrNull() ?: throw NotFoundException(MEETING_NOT_FOUND)

    override suspend fun getMeetingInvitationMailSwitch(): MeetingInvitationMailSwitchDto {
        val current = adminSource()
        current.requireRole(AccountRole.ADMIN)
        return transaction { switchDto() }
    }

    /** Must run inside a transaction. */
    private fun switchDto(): MeetingInvitationMailSwitchDto {
        val mail = MeetingInvitationMailSwitch.state()
        val consent = InvitationConsentSwitch.state()
        return MeetingInvitationMailSwitchDto(
            enabled = mail.enabled,
            statuteAcknowledged = mail.acknowledged,
            consentRequired = consent.required,
            onlineConsentAccepted = consent.onlineAccepted,
        )
    }

    override suspend fun setMeetingInvitationMailSwitch(
        enabled: Boolean,
        statuteAcknowledged: Boolean,
    ): MeetingInvitationMailSwitchDto {
        val current = adminSource()
        current.requireRole(AccountRole.ADMIN)
        throttle(current)
        if (enabled && !durableOutbox()) {
            throw ConflictException(
                "Der Einladungsversand per E-Mail kann nur eingeschaltet werden, wenn der E-Mail-Versand eingerichtet ist und " +
                    "die dauerhafte " +
                    "Versand-Warteschlange aktiv ist (SMTP und LAPIS_SECRET_ENCRYPTION_KEY).",
            )
        }
        return transaction {
            val before =
                try {
                    MeetingInvitationMailSwitch.set(
                        enabled = enabled,
                        statuteAcknowledged = statuteAcknowledged,
                        actor = current.memberId,
                        now = clock(),
                    )
                } catch (e: InvitationAcknowledgementMissingException) {
                    throw BadRequestException("Zum Einschalten muss bestätigt werden, dass die Satzung die Einladung per E-Mail zulässt.")
                }
            if (before.enabled != enabled) {
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.ORGANIZATION_SETTINGS,
                    entityId = ORGANIZATION_SETTINGS_ID,
                    action = AuditAction.UPDATE,
                    before = "{\"meetingInvitationMailEnabled\":${before.enabled}}",
                    after = "{\"meetingInvitationMailEnabled\":$enabled}",
                )
            }
            switchDto()
        }
    }

    override suspend fun getMeetingInvitationGaps(meetingId: String): MeetingInvitationGapsDto {
        val current = memberSource()
        throttle(current)
        return dispatcher.gaps(current = current, meetingId = parseId(meetingId))
    }

    override suspend fun setMeetingInvitationConsentRequired(enabled: Boolean): MeetingInvitationMailSwitchDto =
        setConsentFlag(field = "meetingInvitationConsentRequired", enabled = enabled) {
            InvitationConsentSwitch.setRequired(enabled).required
        }

    override suspend fun setMeetingInvitationOnlineConsentAccepted(enabled: Boolean): MeetingInvitationMailSwitchDto =
        setConsentFlag(field = "meetingInvitationConsentOnlineAccepted", enabled = enabled) {
            InvitationConsentSwitch.setOnlineAccepted(enabled).onlineAccepted
        }

    /** ADMIN only; [write] returns the value before. Audited only on a real change, as the last step. */
    private fun setConsentFlag(
        field: String,
        enabled: Boolean,
        write: () -> Boolean,
    ): MeetingInvitationMailSwitchDto {
        val current = adminSource()
        current.requireRole(AccountRole.ADMIN)
        throttle(current)
        return transaction {
            val before = write()
            val result = switchDto()
            if (before != enabled) {
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.ORGANIZATION_SETTINGS,
                    entityId = ORGANIZATION_SETTINGS_ID,
                    action = AuditAction.UPDATE,
                    before = "{\"$field\":$before}",
                    after = "{\"$field\":$enabled}",
                )
            }
            result
        }
    }

    override suspend fun previewMeetingInvitation(meetingId: String): MeetingInvitationPreviewDto {
        val current = memberSource()
        throttle(current)
        return dispatcher.preview(current = current, meetingId = parseId(meetingId))
    }

    override suspend fun dispatchMeetingInvitation(input: MeetingInvitationDispatchInput): MeetingInvitationDispatchDto {
        val current = memberSource()
        throttle(current)
        val meetingId = parseId(input.meetingId)
        val requestId = runCatching { Uuid.parse(input.clientRequestId) }.getOrNull() ?: throw BadRequestException("Ungültige Anfrage-ID.")
        if (input.previewHash.length != HASH_LENGTH) throw BadRequestException("Ungültige Vorschau.")
        return dispatcher.dispatch(current = current, meetingId = meetingId, clientRequestId = requestId, previewHash = input.previewHash)
    }

    override suspend fun listMeetingInvitationDispatches(meetingId: String): List<MeetingInvitationDispatchDto> {
        val current = memberSource()
        throttle(current)
        return dispatcher.list(current = current, meetingId = parseId(meetingId))
    }

    private companion object {
        const val HASH_LENGTH = 64
    }
}
