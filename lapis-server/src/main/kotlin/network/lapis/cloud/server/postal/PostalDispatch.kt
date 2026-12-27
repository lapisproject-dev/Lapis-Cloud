package network.lapis.cloud.server.postal

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.PostalDeliveryLogTable
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.MemberNames
import network.lapis.cloud.shared.domain.PostalDeliveryLogDto
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * The provider call plus the delivery-log row, shared by `PostalMailService` and the collective receipts (V1.9.400 moved it here unchanged).
 * The provider call runs with NO transaction open; the row is written in a short transaction afterwards. A failed outcome is a business
 * result (`FAILED` row), not an exception.
 */
internal object PostalDispatch {
    suspend fun dispatchAndLog(
        provider: PostalMailProvider,
        pdfBytes: ByteArray,
        recipient: MemberDto,
        documentReference: String,
    ): PostalDeliveryLogDto {
        val outcome =
            provider.dispatchLetter(
                pdfBytes = pdfBytes,
                recipientName = MemberNames.withTitle(title = recipient.title, displayName = recipient.displayName),
                recipientStreet = recipient.street.orEmpty(),
                recipientPostalCode = recipient.postalCode.orEmpty(),
                recipientCity = recipient.city.orEmpty(),
                recipientCountry = recipient.country.orEmpty(),
            )
        return transaction {
            val id = Uuid.random()
            val now = DbClock.nowLocalDateTime()
            val status: PostalDeliveryStatus
            val providerReference: String?
            val errorMessage: String?
            when (outcome) {
                is PostalDispatchOutcome.Dispatched -> {
                    status = PostalDeliveryStatus.SENT
                    providerReference = outcome.providerReference
                    errorMessage = null
                }
                is PostalDispatchOutcome.Failed -> {
                    status = PostalDeliveryStatus.FAILED
                    providerReference = null
                    errorMessage = outcome.sanitizedErrorMessage
                }
            }
            PostalDeliveryLogTable.insert {
                it[PostalDeliveryLogTable.id] = id
                it[PostalDeliveryLogTable.recipientMemberId] = Uuid.parse(recipient.id)
                it[PostalDeliveryLogTable.documentReference] = documentReference
                it[PostalDeliveryLogTable.dispatchedAt] = now
                it[PostalDeliveryLogTable.status] = status
                it[PostalDeliveryLogTable.providerReference] = providerReference
                it[PostalDeliveryLogTable.errorMessage] = errorMessage
            }
            PostalDeliveryLogDto(
                id = id.toString(),
                recipientMemberId = recipient.id,
                recipientDisplayName = recipient.displayName,
                documentReference = documentReference,
                dispatchedAt = now,
                status = status,
                providerReference = providerReference,
                errorMessage = errorMessage,
            )
        }
    }
}
