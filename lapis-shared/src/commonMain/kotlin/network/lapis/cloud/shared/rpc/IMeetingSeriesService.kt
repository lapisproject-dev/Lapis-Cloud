package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingInvitationRecordInput
import network.lapis.cloud.shared.domain.MeetingReplacementInput
import network.lapis.cloud.shared.domain.MeetingSeriesDto
import network.lapis.cloud.shared.domain.MeetingSeriesInput
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemInput
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.domain.MeetingUpdateResultDto
import network.lapis.cloud.shared.domain.MinorityConveneInput
import network.lapis.cloud.shared.domain.MinorityRequestDto
import network.lapis.cloud.shared.domain.MinorityRequestInput
import network.lapis.cloud.shared.domain.NextMeetingDecisionResultDto
import network.lapis.cloud.shared.domain.NextMeetingItemInput

/**
 * V1.9.372 -- meeting series (Sitzungsreihen): a committee's recurring ordinary Sitzungen, planned by the server a lead time before each slot.
 * **Registered LAST** in `Application.kt` (Kilua numbers routes by declaration order); new methods go to the END of this interface.
 *
 * Reading needs the right to record for the committee's Sitzungen; changing a series needs the right to manage the committee. Whoever has no right
 * at all gets the same "not found" as for an unknown id. Everything that writes a series is refused (conflict) while the instance switch
 * `meetingSeriesEnabled` is off. [updateMeeting] and the invitation record also work for manual Sitzungen and independently of the switch.
 */
@RpcService
interface IMeetingSeriesService {
    suspend fun listMeetingSeries(committeeId: String): List<MeetingSeriesDto>

    suspend fun getMeetingSeries(seriesId: String): MeetingSeriesDto

    suspend fun createMeetingSeries(input: MeetingSeriesInput): MeetingSeriesDto

    suspend fun updateMeetingSeries(
        seriesId: String,
        input: MeetingSeriesInput,
    ): MeetingSeriesDto

    suspend fun pauseMeetingSeries(seriesId: String): MeetingSeriesDto

    suspend fun resumeMeetingSeries(seriesId: String): MeetingSeriesDto

    suspend fun endMeetingSeries(seriesId: String): MeetingSeriesDto

    suspend fun deleteMeetingSeries(seriesId: String)

    suspend fun setMeetingSeriesTemplateItems(
        seriesId: String,
        items: List<MeetingSeriesTemplateItemInput>,
    ): MeetingSeriesDto

    suspend fun updateMeeting(
        meetingId: String,
        input: MeetingUpdateInput,
    ): MeetingUpdateResultDto

    suspend fun recordMeetingInvitation(
        meetingId: String,
        input: MeetingInvitationRecordInput,
    ): MeetingDto

    suspend fun clearMeetingInvitationRecord(meetingId: String): MeetingDto

    // ---- V1.9.375 wave 3: triggers (appended LAST, Kilua numbers routes by declaration order)

    /** Replaces a Sitzung by a new one (postponement / failed quorum / replacement). Needs the right to record for the committee. */
    suspend fun replaceMeeting(
        meetingId: String,
        input: MeetingReplacementInput,
    ): MeetingDto

    /** Confirms that the notice about the lowered quorum of a repeat Sitzung was given. */
    suspend fun confirmQuorumReliefNotice(meetingId: String): MeetingDto

    /** Puts the "next meeting" item (with the proposed date) on the agenda of a Sitzung that has not been held. At most one per Sitzung. */
    suspend fun addNextMeetingItem(
        meetingId: String,
        input: NextMeetingItemInput,
    ): String

    /** Applies the adopted "next meeting" decision: creates the next Sitzung or moves the planned one (only while it is not invited yet). */
    suspend fun applyNextMeetingDecision(agendaItemId: String): NextMeetingDecisionResultDto

    suspend fun listMinorityRequests(committeeId: String): List<MinorityRequestDto>

    suspend fun createMinorityRequest(input: MinorityRequestInput): MinorityRequestDto

    suspend fun supportMinorityRequest(requestId: String): MinorityRequestDto

    suspend fun withdrawMinorityRequest(requestId: String): MinorityRequestDto

    /** Sets the Sitzung a reached minority request demands (within its deadline). */
    suspend fun conveneMinorityRequest(
        requestId: String,
        input: MinorityConveneInput,
    ): MinorityRequestDto
}
