package network.lapis.cloud.server.push

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.rpc.requireActiveMembership
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.extractSessionToken
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.PushAdminStateDto
import network.lapis.cloud.shared.domain.PushConfigDto
import network.lapis.cloud.shared.domain.PushDeviceDto
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.IPushService
import network.lapis.cloud.shared.rpc.PushDeviceRejectedException
import network.lapis.cloud.shared.rpc.RateLimitedException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.379 -- see [IPushService]. Acts on the caller's own devices only; [getPushAdminState] is ADMIN only. */
internal class PushService(
    private val call: ApplicationCall,
    private val config: PushConfig?,
    private val secretBox: SecretBox?,
    private val registerLimiter: FederationInboxRateLimiter,
    private val networkCheck: PushNetworkCheck = LIVE_PUSH_NETWORK_CHECK,
) : IPushService {
    override suspend fun getPushConfig(): PushConfigDto {
        val current = resolveCurrentMember(call)
        return transaction {
            val available =
                config?.webPushConfigured == true &&
                    current.status in MemberStatusSets.ORGANIZATION_MEMBER &&
                    PushEnabledSwitch.load()
            PushConfigDto(
                available = available,
                vapidPublicKey = if (available) config?.vapid?.publicKeyB64Url else null,
                hasDevices = PushDeviceStore.hasDevices(memberId = current.memberId),
            )
        }
    }

    override suspend fun listOwnPushDevices(): List<PushDeviceDto> {
        val current = resolveCurrentMember(call)
        val sessionId = currentSessionId()
        return transaction { PushDeviceStore.listOwn(memberId = current.memberId, currentSessionId = sessionId) }
    }

    override suspend fun registerWebPushDevice(
        endpoint: String,
        p256dh: String,
        auth: String,
    ): PushDeviceDto {
        val current = resolveCurrentMember(call)
        transaction { requireActiveMembership(memberId = current.memberId) }
        // A device is bound to a real login session; the test-only trusted header has none.
        val sessionId = currentSessionId() ?: throw UnauthenticatedException()
        val box = secretBox
        if (box == null || config?.webPushConfigured != true || !transaction { PushEnabledSwitch.load() }) {
            throw ConflictException("Push notifications are not available")
        }
        // Outside every transaction: the limiter and the DNS lookup.
        if (!registerLimiter.checkAndRecord("member:${current.memberId}")) throw RateLimitedException()
        val check = PushEndpointPolicy.checkSyntax(endpoint) as? PushEndpointCheck.Ok ?: throw PushDeviceRejectedException()
        if (!PushEndpointPolicy.validateKeys(p256dh = p256dh, auth = auth)) throw PushDeviceRejectedException()
        withContext(Dispatchers.IO) { networkCheck(check.url) } ?: throw PushDeviceRejectedException()
        return transaction {
            val id =
                PushDeviceStore.registerInTx(
                    memberId = current.memberId,
                    sessionId = sessionId,
                    channel = "WEB",
                    label = check.label,
                    token = check.url,
                    box = box,
                    now = DbClock.nowLocalDateTime(),
                )
            // Re-checked under the member lock taken by registerInTx.
            requireActiveMembership(memberId = current.memberId)
            PushDeviceStore.listOwn(memberId = current.memberId, currentSessionId = sessionId).single { it.id == id.toString() }
        }
    }

    override suspend fun removePushDevice(deviceId: String) {
        val current = resolveCurrentMember(call)
        val id = runCatching { Uuid.parse(deviceId) }.getOrNull() ?: return
        transaction { PushDeviceStore.removeOwnInTx(memberId = current.memberId, deviceId = id) }
    }

    override suspend fun getPushAdminState(): PushAdminStateDto {
        val current = resolveCurrentMember(call)
        current.requireRole(AccountRole.ADMIN)
        return transaction { PushAdminStateDto(operatorConfigured = config != null, enabled = PushEnabledSwitch.load()) }
    }

    private fun currentSessionId(): Uuid? = extractSessionToken(call)?.let { SessionStore.sessionIdOf(it) }
}
