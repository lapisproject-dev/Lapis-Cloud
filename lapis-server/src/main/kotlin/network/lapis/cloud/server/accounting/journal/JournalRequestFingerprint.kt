package network.lapis.cloud.server.accounting.journal

import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import java.security.MessageDigest

/**
 * V1.9.399: SHA-256 over the normalised content of a booking request, so a repeated request id is only answered with the first entry
 * when the content is the same. Every value is length prefixed, so no two different inputs give the same byte stream.
 */
internal object JournalRequestFingerprint {
    fun of(input: JournalEntryInput): String =
        hash(
            listOf(
                "post",
                input.entryDate.toString(),
                input.description,
                input.voucherReference,
                input.donorMemberId,
                input.externalDonorId,
                input.donorCategory?.name,
                input.regionalChapterId,
                input.postings.size.toString(),
            ) +
                input.postings.flatMap {
                    listOf(
                        it.ledgerAccountId,
                        it.side.name,
                        it.amount.stripTrailingZeros().toPlainString(),
                        it.sphere.name,
                        it.costCenterId,
                        it.vatRate.name,
                    )
                },
        )

    fun of(input: JournalEntryReversalInput): String =
        hash(listOf("reverse", input.entryId, input.reversalDate.toString(), input.reason.trim()))

    private fun hash(parts: List<String?>): String {
        val text = parts.joinToString(separator = "") { if (it == null) "-;" else "${it.length}:$it;" }
        // A new instance per call: MessageDigest is not thread safe.
        return MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
