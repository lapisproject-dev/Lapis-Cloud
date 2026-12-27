package network.lapis.cloud.server.rpc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.governance.proxy.VotingProxyStore
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.webhook.WebhookEventPublisher
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeDecisionSettingsInput
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.WebhookEventType
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

@Serializable
internal data class CommitteeDecisionSettingsSnapshot(
    val proxyEnabled: Boolean,
    val proxyMaxPerHolder: Int,
    val proxyAdmission: String,
    val writtenResolutionEnabled: Boolean,
    val writtenResolutionDefaultRule: String,
    val writtenResolutionDefaultMajority: String? = null,
)

/** V1.9.402 -- the body of `setCommitteeDecisionSettings` after its authorization. Must run inside a transaction; audits last. */
internal object CommitteeDecisionSettings {
    fun apply(
        current: CurrentMember,
        committeeId: Uuid,
        input: CommitteeDecisionSettingsInput,
    ): CommitteeDto {
        val before =
            CommitteeTable
                .selectAll()
                .where { CommitteeTable.id eq committeeId }
                .forUpdate()
                .singleOrNull()
                ?: throw NotFoundException("Committee $committeeId not found")
        if (input.proxyMaxPerHolder !in 1..10) throw ConflictException("Die Höchstzahl muss zwischen 1 und 10 liegen.")
        val majority =
            when (input.writtenResolutionDefaultRule) {
                WrittenResolutionRule.UNANIMOUS_CONSENT -> null
                WrittenResolutionRule.ALL_VOTE_MAJORITY ->
                    input.writtenResolutionDefaultMajority ?: throw ConflictException("Bitte eine Mehrheit wählen.")
            }
        if (before[CommitteeTable.proxyEnabled] && !input.proxyEnabled && hasOpenProxies(committeeId)) {
            throw ConflictException(
                "Die Stimmrechtsübertragung kann nicht ausgeschaltet werden, solange für eine Sitzung Übertragungen offen sind.",
            )
        }
        CommitteeTable.update({ CommitteeTable.id eq committeeId }) {
            it[proxyEnabled] = input.proxyEnabled
            it[proxyMaxPerHolder] = input.proxyMaxPerHolder
            it[proxyAdmission] = input.proxyAdmission
            it[writtenResolutionEnabled] = input.writtenResolutionEnabled
            it[writtenResolutionDefaultRule] = input.writtenResolutionDefaultRule
            it[writtenResolutionDefaultMajority] = majority
        }
        WebhookEventPublisher.publish(
            eventType = WebhookEventType.COMMITTEE_UPDATED,
            entityId = committeeId,
            occurredAt = DbClock.nowLocalDateTime(),
        )
        val dto =
            CommitteeTable
                .selectAll()
                .where { CommitteeTable.id eq committeeId }
                .single()
                .toCommitteeDto(revealRule = true)
        AuditLogRecorder.record(
            actorMemberId = current.memberId,
            actorRole = current.role,
            entityType = AuditEntityType.COMMITTEE,
            entityId = committeeId,
            action = AuditAction.UPDATE,
            before =
                encode(
                    CommitteeDecisionSettingsSnapshot(
                        proxyEnabled = before[CommitteeTable.proxyEnabled],
                        proxyMaxPerHolder = before[CommitteeTable.proxyMaxPerHolder],
                        proxyAdmission = before[CommitteeTable.proxyAdmission].name,
                        writtenResolutionEnabled = before[CommitteeTable.writtenResolutionEnabled],
                        writtenResolutionDefaultRule = before[CommitteeTable.writtenResolutionDefaultRule].name,
                        writtenResolutionDefaultMajority = before[CommitteeTable.writtenResolutionDefaultMajority]?.name,
                    ),
                ),
            after =
                encode(
                    CommitteeDecisionSettingsSnapshot(
                        proxyEnabled = dto.proxyEnabled,
                        proxyMaxPerHolder = dto.proxyMaxPerHolder,
                        proxyAdmission = dto.proxyAdmission.name,
                        writtenResolutionEnabled = dto.writtenResolutionEnabled,
                        writtenResolutionDefaultRule = dto.writtenResolutionDefaultRule.name,
                        writtenResolutionDefaultMajority = dto.writtenResolutionDefaultMajority?.name,
                    ),
                ),
        )
        return dto
    }

    private fun encode(snapshot: CommitteeDecisionSettingsSnapshot) =
        Json.encodeToString(CommitteeDecisionSettingsSnapshot.serializer(), snapshot)

    private fun hasOpenProxies(committeeId: Uuid): Boolean {
        val meetingIds =
            MeetingTable.selectAll().where { MeetingTable.committeeId eq committeeId }.map { it[MeetingTable.id] }
        return meetingIds.chunked(500).any { chunk ->
            VotingProxyTable
                .selectAll()
                .where { (VotingProxyTable.meetingId inList chunk) and (VotingProxyTable.status inList VotingProxyStore.OPEN_STATUSES) }
                .limit(1)
                .count() > 0
        }
    }
}
