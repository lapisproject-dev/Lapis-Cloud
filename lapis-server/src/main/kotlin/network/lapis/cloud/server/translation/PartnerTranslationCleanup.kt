package network.lapis.cloud.server.translation

import network.lapis.cloud.server.db.generated.PartnerEventTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.uuid.Uuid

/**
 * V1.9.345 (T4) -- the ONE place that removes cached translations of partner events when the partner data around them changes. Opens NO
 * transaction itself and is only called inside the transaction of the writer, with the root partner row ALREADY locked
 * (lock order: partner_server -> partner_discovered_server -> partner_event -> content_translation LAST).
 *
 * Every code path that deletes or replaces `partner_event` rows calls it (`PartnerServerTripwireTest` pins that), so there is no background sweep:
 * an event that left the feed, an expired or blocked one, a revoked consent, a changed text, a removed or deactivated partner and the switch
 * `translation_allowed = false` all end here.
 */
internal object PartnerTranslationCleanup {
    /**
     * After the events of a source were replaced: drops the rows of THESE events whose (field, hash) is not current any more, and -- through the
     * orphan sweep -- the rows of events that are gone or lost the consent. Rows of other partners are never touched.
     */
    fun afterReplace(rows: List<ReplacedEvent>): Int {
        val current =
            rows
                .filter { it.consent }
                .associate { it.key to PartnerEventTranslationSource.hashes(title = it.title, summary = it.summary) }
        return ContentTranslationStore.deleteStaleForMany(type = TranslatableContentType.PARTNER_EVENT, currentHashesById = current) +
            ContentTranslationStore.deletePartnerOrphans()
    }

    /** What [afterReplace] needs of one stored row. */
    class ReplacedEvent(
        val key: Uuid,
        val consent: Boolean,
        val title: String,
        val summary: String?,
    )

    /** After any delete of `partner_event` rows (expiry, block, housekeeping, clear): drops what no consented cached event refers to. */
    fun sweepOrphans(): Int = ContentTranslationStore.deletePartnerOrphans()

    /** Before the events of a root partner (all hops) go, or when its translation is switched off / it is deactivated: drops all its translations. */
    fun deleteForPartner(rootPartnerId: Uuid): Int {
        val keys = keysOfPartner(rootPartnerId)
        return ContentTranslationStore.deleteForContents(type = TranslatableContentType.PARTNER_EVENT, ids = keys)
    }

    /** The translation keys of every cached event of the root partner [rootPartnerId] (direct and discovered). */
    fun keysOfPartner(rootPartnerId: Uuid): List<Uuid> =
        PartnerEventTable
            .select(PartnerEventTable.translationKey)
            .where { PartnerEventTable.partnerServerId eq rootPartnerId }
            .mapNotNull { it[PartnerEventTable.translationKey] }

    /** The keys of the cached events of the discovered server [discoveredId]. */
    fun keysOfDiscovered(discoveredId: Uuid): List<Uuid> =
        PartnerEventTable
            .select(PartnerEventTable.translationKey)
            .where { PartnerEventTable.discoveredServerId eq discoveredId }
            .mapNotNull { it[PartnerEventTable.translationKey] }

    /** [deleteForPartner] for several root partners (a block that matches several hosts). */
    fun deleteForPartners(rootPartnerIds: Collection<Uuid>): Int {
        if (rootPartnerIds.isEmpty()) return 0
        val keys =
            PartnerEventTable
                .select(PartnerEventTable.translationKey)
                .where { PartnerEventTable.partnerServerId inList rootPartnerIds.toList() }
                .mapNotNull { it[PartnerEventTable.translationKey] }
        return ContentTranslationStore.deleteForContents(type = TranslatableContentType.PARTNER_EVENT, ids = keys)
    }
}
