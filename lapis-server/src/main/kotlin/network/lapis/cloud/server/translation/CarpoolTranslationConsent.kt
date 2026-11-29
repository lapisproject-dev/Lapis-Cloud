package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/**
 * V1.9.347 (T6) -- the ONLY writer of `carpool_posting.translation_consent` / `_by` / `_at` (tripwire: `TranslationStructureTest`).
 *
 * `_by`/`_at` hold the LAST decision (grant or revoke) and are the "generation" a running job compares against when it stores its result: a revoke
 * followed by a re-grant always produces a strictly later `_at`, so a job started before the revoke can never store (same rule as
 * [EventTranslationConsent]).
 */
internal object CarpoolTranslationConsent {
    /**
     * Runs in the caller's transaction, with the trip row ALREADY locked by the caller (`CarpoolParticipations.lockPosting`). Sets value, decider
     * and time and -- on revoke -- deletes every cached translation of the trip in the SAME transaction. Returns whether the stored value changed.
     */
    fun set(
        postingId: Uuid,
        consent: Boolean,
        actorId: Uuid,
        now: LocalDateTime,
    ): Boolean {
        val row =
            CarpoolPostingTable
                .select(CarpoolPostingTable.translationConsent, CarpoolPostingTable.translationConsentAt)
                .where { CarpoolPostingTable.id eq postingId }
                .singleOrNull() ?: throw NotFoundException("Carpool posting not found")
        val changed = row[CarpoolPostingTable.translationConsent] != consent
        if (changed) {
            val previousAt = row[CarpoolPostingTable.translationConsentAt]
            val at = if (previousAt != null && now <= previousAt) previousAt.plusMillisecond() else now
            CarpoolPostingTable.update({ CarpoolPostingTable.id eq postingId }) {
                it[translationConsent] = consent
                it[translationConsentBy] = actorId
                it[translationConsentAt] = at
            }
        }
        if (!consent) ContentTranslationStore.deleteForContent(type = TranslatableContentType.CARPOOL, id = postingId)
        return changed
    }

    private fun LocalDateTime.plusMillisecond(): LocalDateTime = toInstant(TimeZone.UTC).plus(1.milliseconds).toLocalDateTime(TimeZone.UTC)
}
