package network.lapis.cloud.server.accounting.audit

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.serializer
import network.lapis.cloud.shared.domain.CashAuditAccountDto
import network.lapis.cloud.shared.domain.CashAuditBankLineDto
import network.lapis.cloud.shared.domain.CashAuditChainWindowDto
import network.lapis.cloud.shared.domain.CashAuditCostCenterDto
import network.lapis.cloud.shared.domain.CashAuditJournalEntryDto
import network.lapis.cloud.shared.domain.CashAuditLogEntryDto
import network.lapis.cloud.shared.domain.CashAuditOpenItemDto
import network.lapis.cloud.shared.domain.CashAuditPostingDto

private fun SerialDescriptor.fields(): List<String> = (0 until elementsCount).map { getElementName(it) }

/**
 * V1.9.400 -- the data minimisation of the auditor's view: no acting person, no counterparty (except the narrow open item label), no IBAN, no
 * purpose text, no audit snapshot. A new field needs a conscious edit here.
 */
class CashAuditDtoFieldAllowlistTest :
    FunSpec({
        test("auditor DTOs carry exactly the allowed fields") {
            serializer<CashAuditJournalEntryDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("id", "entryDate", "description", "voucherReference", "reversedByEntryId", "reversalOfEntryId", "postings")
            serializer<CashAuditPostingDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("accountNumber", "accountName", "side", "amount", "sphere", "costCenterName")
            serializer<CashAuditAccountDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("accountNumber", "name", "type", "active", "openingBalance", "closingBalance", "debitTotal", "creditTotal")
            serializer<CashAuditCostCenterDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("code", "name", "debitTotal", "creditTotal")
            serializer<CashAuditBankLineDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("id", "bookingDate", "bankAccountLabel", "amount", "assigned", "voucherReference")
            serializer<CashAuditOpenItemDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf(
                    "id",
                    "documentDate",
                    "dueDate",
                    "amount",
                    "remainingAmount",
                    "status",
                    "voucherReference",
                    "counterpartyLabel",
                )
            serializer<CashAuditLogEntryDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("sequenceNumber", "occurredAt", "entityType", "action", "reference")
            serializer<CashAuditChainWindowDto>().descriptor.fields() shouldContainExactlyInAnyOrder
                listOf("checked", "total", "nextCursor", "outcome")
        }
    })
