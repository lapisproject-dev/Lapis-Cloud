package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchInput
import network.lapis.cloud.shared.domain.MeetingInvitationGapsDto
import network.lapis.cloud.shared.domain.MeetingInvitationMailSwitchDto
import network.lapis.cloud.shared.domain.MeetingInvitationPreviewDto

/**
 * V1.9.374 -- invitation of a Sitzung by e-mail. **Registered LAST** in `Application.kt` (Kilua numbers routes by declaration order); new
 * methods go to the END of this interface.
 *
 * Switching the mail on needs ADMIN and the explicit acknowledgement that the statute allows an invitation by e-mail; it is off by default.
 * Preview, dispatch and reading need the right to manage the committee; whoever has no right gets the same "not found" as for an unknown id.
 */
@RpcService
interface IMeetingInvitationMailService {
    suspend fun getMeetingInvitationMailSwitch(): MeetingInvitationMailSwitchDto

    suspend fun setMeetingInvitationMailSwitch(
        enabled: Boolean,
        statuteAcknowledged: Boolean,
    ): MeetingInvitationMailSwitchDto

    suspend fun previewMeetingInvitation(meetingId: String): MeetingInvitationPreviewDto

    suspend fun dispatchMeetingInvitation(input: MeetingInvitationDispatchInput): MeetingInvitationDispatchDto

    suspend fun listMeetingInvitationDispatches(meetingId: String): List<MeetingInvitationDispatchDto>

    /** V1.9.378 -- who of the audience still has to be invited another way. Right to manage the committee. */
    suspend fun getMeetingInvitationGaps(meetingId: String): MeetingInvitationGapsDto

    /** V1.9.378 -- ADMIN only. */
    suspend fun setMeetingInvitationConsentRequired(enabled: Boolean): MeetingInvitationMailSwitchDto

    /** V1.9.378 -- ADMIN only. */
    suspend fun setMeetingInvitationOnlineConsentAccepted(enabled: Boolean): MeetingInvitationMailSwitchDto
}
