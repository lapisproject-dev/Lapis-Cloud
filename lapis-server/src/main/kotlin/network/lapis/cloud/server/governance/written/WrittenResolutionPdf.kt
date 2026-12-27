package network.lapis.cloud.server.governance.written

import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.pdf.WrittenResolutionPdfData
import network.lapis.cloud.server.pdf.WrittenResolutionPdfGenerator
import network.lapis.cloud.server.pdf.addressLines
import network.lapis.cloud.server.rpc.toOrganizationSettingsDto
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** The PDF bytes, or `null` for an unknown, unreadable or still open written resolution (one answer for all, no oracle). */
internal fun writtenResolutionPdf(
    current: CurrentMember,
    rawId: String,
    policy: VotingRightPolicy,
): ByteArray? {
    val id = runCatching { Uuid.parse(rawId) }.getOrNull() ?: return null
    val loaded =
        transaction {
            val operations = WrittenResolutionOperations(policy)
            val row =
                WrittenResolutionTable.selectAll().where { WrittenResolutionTable.id eq id }.singleOrNull()
                    ?: return@transaction null
            val status = row[WrittenResolutionTable.status]
            if (status == WrittenResolutionStatus.OPEN || !operations.mayRead(current = current, row = row)) return@transaction null
            val committee =
                CommitteeTable.selectAll().where { CommitteeTable.id eq row[WrittenResolutionTable.committeeId] }.single()
            val data =
                WrittenResolutionPdfData(
                    committeeName = committee[CommitteeTable.name],
                    title = row[WrittenResolutionTable.title],
                    text = row[WrittenResolutionTable.text],
                    rule = row[WrittenResolutionTable.rule],
                    majority = row[WrittenResolutionTable.majority],
                    startedAt = OrganizationTimeZone.wallNowOf(row[WrittenResolutionTable.startedAt]),
                    closesAt = row[WrittenResolutionTable.closesAt],
                    electorateCount = row[WrittenResolutionTable.electorateCount],
                    electorateFrozenAt = OrganizationTimeZone.wallNowOf(row[WrittenResolutionTable.electorateFrozenAt]),
                    decidedAt = OrganizationTimeZone.wallNowOf(checkNotNull(row[WrittenResolutionTable.decidedAt])),
                    status = status,
                    reason = row[WrittenResolutionTable.notReachedReason],
                    votesYes = row[WrittenResolutionTable.votesYes] ?: 0,
                    votesNo = row[WrittenResolutionTable.votesNo] ?: 0,
                    votesAbstain = row[WrittenResolutionTable.votesAbstain] ?: 0,
                    votesMissing = row[WrittenResolutionTable.votesMissing] ?: 0,
                    resolutionNumber =
                        row[WrittenResolutionTable.resolutionId]?.let { resolutionId ->
                            ResolutionTable
                                .selectAll()
                                .where { ResolutionTable.id eq resolutionId }
                                .singleOrNull()
                                ?.get(ResolutionTable.number)
                        },
                )
            data to
                OrganizationSettingsTable
                    .selectAll()
                    .limit(1)
                    .singleOrNull()
                    ?.toOrganizationSettingsDto()
        } ?: return null
    // Rendering happens outside the transaction.
    return WrittenResolutionPdfGenerator.generate(
        data = loaded.first,
        organizationName = loaded.second?.name.orEmpty(),
        organizationAddressLines = loaded.second?.addressLines().orEmpty(),
    )
}
