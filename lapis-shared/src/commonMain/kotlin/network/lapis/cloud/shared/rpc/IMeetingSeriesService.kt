package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingInvitationRecordInput
import network.lapis.cloud.shared.domain.MeetingSeriesDto
import network.lapis.cloud.shared.domain.MeetingSeriesInput
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemInput
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.domain.MeetingUpdateResultDto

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
}
