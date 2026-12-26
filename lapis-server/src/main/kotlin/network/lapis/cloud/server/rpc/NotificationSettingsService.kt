package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.notice.NotificationSettings
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.extractSessionToken
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import network.lapis.cloud.shared.domain.NotificationSettingInput
import network.lapis.cloud.shared.domain.NotificationSettingRowDto
import network.lapis.cloud.shared.domain.NotificationSettingsDto
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.INotificationSettingsService
import network.lapis.cloud.shared.rpc.RateLimitedException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/** V1.9.396 -- see [INotificationSettingsService]. Acts on the caller's own rows only; a self setting is not audited. */
internal class NotificationSettingsService(
    private val call: ApplicationCall,
    private val writeLimiter: FederationInboxRateLimiter,
) : INotificationSettingsService {
    override suspend fun getNotificationSettings(): NotificationSettingsDto {
        val current = caller()
        return transaction { load(current) }
    }

    override suspend fun setNotificationSetting(input: NotificationSettingInput): NotificationSettingsDto {
        val current = caller()
        if (input.category == NotificationCategory.MESSAGES && input.channel == NotificationChannel.MAIL) {
            throw BadRequestException("Messages are never sent by e-mail")
        }
        if (input.category == NotificationCategory.DECISIONS && current.status !in MemberStatusSets.ORGANIZATION_MEMBER) {
            throw ForbiddenException("Decision notices are for members only")
        }
        if (!writeLimiter.checkAndRecord("member:${current.memberId}")) throw RateLimitedException()
        return transaction {
            NotificationSettings.setInTx(
                memberId = current.memberId,
                category = input.category,
                channel = input.channel,
                enabled = input.enabled,
                now = DbClock.nowLocalDateTime(),
            )
            load(current)
        }
    }

    /** A real login session only; the test-only trusted header has none. */
    private fun caller(): CurrentMember {
        val current = resolveCurrentMember(call)
        if (extractSessionToken(call) == null) throw UnauthenticatedException()
        return current
    }

    private fun load(current: CurrentMember): NotificationSettingsDto {
        val stored = NotificationSettings.stored(current.memberId)
        val member = current.status in MemberStatusSets.ORGANIZATION_MEMBER
        val rows =
            NotificationCategory.entries
                .filter { member || it != NotificationCategory.DECISIONS }
                .map { category ->
                    NotificationSettingRowDto(
                        category = category,
                        mail =
                            if (category == NotificationCategory.MESSAGES) {
                                null
                            } else {
                                stored[category to NotificationChannel.MAIL] ?: true
                            },
                        push = stored[category to NotificationChannel.PUSH] ?: true,
                    )
                }
        return NotificationSettingsDto(rows = rows, decisionsVisible = member)
    }
}
