package network.lapis.cloud.server.governance.invitation.consent

import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

/**
 * V1.9.378 -- the ONLY writer of `organization_settings.meeting_invitation_consent_required` and `..._consent_online_accepted` (a tripwire
 * test enforces it). Every function must run inside the caller's `transaction {}`. A missing row reads as "consent required, online consents
 * do not count": fail-closed.
 */
internal object InvitationConsentSwitch {
    data class State(
        val required: Boolean,
        val onlineAccepted: Boolean,
    )

    fun state(): State =
        OrganizationSettingsTable
            .select(
                OrganizationSettingsTable.meetingInvitationConsentRequired,
                OrganizationSettingsTable.meetingInvitationConsentOnlineAccepted,
            ).where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.let {
                State(
                    required = it[OrganizationSettingsTable.meetingInvitationConsentRequired],
                    onlineAccepted = it[OrganizationSettingsTable.meetingInvitationConsentOnlineAccepted],
                )
            } ?: State(required = true, onlineAccepted = false)

    /** Returns the state BEFORE the change. */
    fun setRequired(enabled: Boolean): State {
        val before = state()
        if (before.required != enabled) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[meetingInvitationConsentRequired] = enabled
            }
        }
        return before
    }

    /** Returns the state BEFORE the change. */
    fun setOnlineAccepted(enabled: Boolean): State {
        val before = state()
        if (before.onlineAccepted != enabled) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[meetingInvitationConsentOnlineAccepted] = enabled
            }
        }
        return before
    }
}
