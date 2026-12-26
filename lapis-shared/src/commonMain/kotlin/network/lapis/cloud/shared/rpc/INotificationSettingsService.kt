package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.NotificationSettingInput
import network.lapis.cloud.shared.domain.NotificationSettingsDto

/**
 * V1.9.396 -- the caller's own notification switches. **Registered LAST** in `Application.kt` (after IGroupChatService); new methods go to
 * the END of this interface.
 */
@RpcService
interface INotificationSettingsService {
    suspend fun getNotificationSettings(): NotificationSettingsDto

    suspend fun setNotificationSetting(input: NotificationSettingInput): NotificationSettingsDto
}
