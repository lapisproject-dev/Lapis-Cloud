package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.MemberInvitationConsentAdminDto
import network.lapis.cloud.shared.domain.OwnInvitationConsentDto
import network.lapis.cloud.shared.domain.RecordWrittenInvitationConsentInput

/**
 * V1.9.378 -- consent in e-mail invitations to Sitzungen. The `Own` methods act on the caller only; the others need BOARD/ADMIN and follow
 * the peer protection. **Registered LAST** in `Application.kt`; new methods go to the END of this interface.
 */
@RpcService
interface IInvitationConsentService {
    suspend fun getOwnInvitationConsent(): OwnInvitationConsentDto

    suspend fun grantOwnInvitationConsent(): OwnInvitationConsentDto

    suspend fun revokeOwnInvitationConsent(): OwnInvitationConsentDto

    suspend fun getMemberInvitationConsent(memberId: String): MemberInvitationConsentAdminDto

    suspend fun recordWrittenInvitationConsent(input: RecordWrittenInvitationConsentInput): MemberInvitationConsentAdminDto

    suspend fun revokeMemberInvitationConsent(memberId: String): MemberInvitationConsentAdminDto
}
