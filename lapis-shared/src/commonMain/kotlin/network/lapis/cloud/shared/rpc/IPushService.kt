package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.PushAdminStateDto
import network.lapis.cloud.shared.domain.PushConfigDto
import network.lapis.cloud.shared.domain.PushDeviceDto

/**
 * V1.9.379 -- push notifications of the caller's own devices. No message content ever travels through push.
 * **Registered LAST** in `Application.kt`; new methods go to the END of this interface.
 */
@RpcService
interface IPushService {
    suspend fun getPushConfig(): PushConfigDto

    suspend fun listOwnPushDevices(): List<PushDeviceDto>

    /** Organization members with a real session only. The keys are validated but not stored (nothing is ever encrypted to them). */
    suspend fun registerWebPushDevice(
        endpoint: String,
        p256dh: String,
        auth: String,
    ): PushDeviceDto

    /** A foreign, unknown or malformed id is answered exactly like a successful removal. */
    suspend fun removePushDevice(deviceId: String)

    /** Role: ADMIN only. */
    suspend fun getPushAdminState(): PushAdminStateDto
}
