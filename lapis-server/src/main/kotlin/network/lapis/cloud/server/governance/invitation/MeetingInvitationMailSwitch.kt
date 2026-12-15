package network.lapis.cloud.server.governance.invitation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** Raised by [MeetingInvitationMailSwitch.set] when the mail is to be switched on without the statute acknowledgement. */
class InvitationAcknowledgementMissingException : RuntimeException("statute acknowledgement missing")

/**
 * V1.9.374 -- the ONLY writer of `organization_settings.meeting_invitation_mail_enabled` and of the statute acknowledgement columns (a tripwire
 * test enforces it). Every function must run inside the caller's `transaction {}`. A missing row reads as `false`: the switch fails closed.
 * The mail can only be switched ON together with the acknowledgement that the statute allows an invitation by e-mail (the DB CHECK demands it too).
 */
internal object MeetingInvitationMailSwitch {
    data class State(
        val enabled: Boolean,
        val acknowledged: Boolean,
    )

    fun state(): State =
        OrganizationSettingsTable
            .select(OrganizationSettingsTable.meetingInvitationMailEnabled, OrganizationSettingsTable.meetingInvitationStatuteAckAt)
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.let {
                State(
                    enabled = it[OrganizationSettingsTable.meetingInvitationMailEnabled],
                    acknowledged = it[OrganizationSettingsTable.meetingInvitationStatuteAckAt] != null,
                )
            } ?: State(enabled = false, acknowledged = false)

    fun load(): Boolean = state().enabled

    /** V1.9.376 -- switched on AND the statute acknowledgement exists (read explicitly, never inferred from the DB CHECK): the automatic dispatch needs both. */
    fun ready(): Boolean = state().let { it.enabled && it.acknowledged }

    /** Returns the state BEFORE the change. Switching on needs [statuteAcknowledged] or an earlier acknowledgement; switching off keeps it. */
    fun set(
        enabled: Boolean,
        statuteAcknowledged: Boolean,
        actor: Uuid,
        now: LocalDateTime,
    ): State {
        val before = state()
        if (enabled && !before.acknowledged && !statuteAcknowledged) throw InvitationAcknowledgementMissingException()
        if (before.enabled != enabled || (statuteAcknowledged && !before.acknowledged)) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                if (statuteAcknowledged && !before.acknowledged) {
                    it[meetingInvitationStatuteAckAt] = now
                    it[meetingInvitationStatuteAckBy] = actor
                }
                it[meetingInvitationMailEnabled] = enabled
            }
        }
        return before
    }
}
