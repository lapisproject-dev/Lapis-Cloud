package network.lapis.cloud.client

import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import kotlin.uuid.Uuid

/**
 * V1.9.399 -- the request id of the new-booking form. One id per booked content: the same content keeps its id (so a retry after a
 * timeout or a cancelled dialog cannot book twice), changed content or [reset] gives a new one.
 */
internal class JournalRequestIds(
    private val newId: () -> String = { Uuid.random().toString() },
) {
    private var id: String? = null
    private var content: JournalEntryInput? = null

    fun forContent(input: JournalEntryInput): String {
        val normalised = input.copy(requestId = null)
        val current = id
        if (current != null && content == normalised) return current
        content = normalised
        return newId().also { id = it }
    }

    private var reversalId: String? = null
    private var reversalContent: JournalEntryReversalInput? = null

    /** V1.9.404: the same idea for a reversal (entry, date and reason). */
    fun forReversal(input: JournalEntryReversalInput): String {
        val normalised = input.copy(requestId = null)
        val current = reversalId
        if (current != null && reversalContent == normalised) return current
        reversalContent = normalised
        return newId().also { reversalId = it }
    }

    fun reset() {
        id = null
        content = null
    }
}
