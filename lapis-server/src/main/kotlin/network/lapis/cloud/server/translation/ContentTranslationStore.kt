package network.lapis.cloud.server.translation

import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.db.generated.PartnerEventTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.time.ServerClock
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * The ONLY reader and writer of `content_translation` (tripwire: `TranslationStructureTest`). Opens NO transaction itself; the callers do.
 * Typed Exposed builders only.
 */
internal object ContentTranslationStore {
    /** Exact hash matches only: a row whose source hash differs from the current text is never returned. */
    fun findAll(
        type: TranslatableContentType,
        id: Uuid,
        sourceLang: String,
        targetLang: String,
        hashes: Map<TranslatableField, String>,
    ): Map<TranslatableField, String> {
        if (hashes.isEmpty()) return emptyMap()
        val rows =
            ContentTranslationTable
                .selectAll()
                .where {
                    (ContentTranslationTable.contentType eq type.name) and
                        (ContentTranslationTable.contentId eq id) and
                        (ContentTranslationTable.sourceLang eq sourceLang) and
                        (ContentTranslationTable.targetLang eq targetLang) and
                        (ContentTranslationTable.sourceSha256 inList hashes.values.toSet())
                }.toList()
        val result = LinkedHashMap<TranslatableField, String>()
        for (row in rows) {
            val field = TranslatableField.entries.firstOrNull { it.name == row[ContentTranslationTable.field] } ?: continue
            if (hashes[field] == row[ContentTranslationTable.sourceSha256]) result[field] = row[ContentTranslationTable.translatedText]
        }
        return result
    }

    /**
     * [findAll] for many contents of one type in ONE query (feeds). Same exact-hash rule per content and field; contents without any hit are
     * absent from the map. Callers pass a bounded id list (the feeds cap at 50).
     */
    fun findAllForMany(
        type: TranslatableContentType,
        hashesById: Map<Uuid, Map<TranslatableField, String>>,
        sourceLang: String,
        targetLang: String,
    ): Map<Uuid, Map<TranslatableField, String>> {
        val wanted = hashesById.filterValues { it.isNotEmpty() }
        if (wanted.isEmpty()) return emptyMap()
        val allHashes = wanted.values.flatMap { it.values }.toSet()
        val rows =
            ContentTranslationTable
                .selectAll()
                .where {
                    (ContentTranslationTable.contentType eq type.name) and
                        (ContentTranslationTable.contentId inList wanted.keys) and
                        (ContentTranslationTable.sourceLang eq sourceLang) and
                        (ContentTranslationTable.targetLang eq targetLang) and
                        (ContentTranslationTable.sourceSha256 inList allHashes)
                }.toList()
        val result = LinkedHashMap<Uuid, LinkedHashMap<TranslatableField, String>>()
        for (row in rows) {
            val id = row[ContentTranslationTable.contentId]
            val field = TranslatableField.entries.firstOrNull { it.name == row[ContentTranslationTable.field] } ?: continue
            if (wanted[id]?.get(field) == row[ContentTranslationTable.sourceSha256]) {
                result.getOrPut(id) { LinkedHashMap() }[field] = row[ContentTranslationTable.translatedText]
            }
        }
        return result
    }

    /**
     * Inserts each row under its own savepoint and swallows ONLY a unique violation (a concurrent writer produced the same row). On Postgres a
     * failed statement would otherwise poison the whole transaction.
     */
    fun insertIgnoringDuplicates(rows: List<ContentTranslationRow>) {
        val createdAt = ServerClock.now()
        for (row in rows) {
            try {
                withSavepoint(name = "content_translation_insert") {
                    ContentTranslationTable.insert {
                        it[contentType] = row.contentType.name
                        it[contentId] = row.contentId
                        it[field] = row.field.name
                        it[sourceSha256] = row.sourceSha256
                        it[sourceLang] = row.sourceLang
                        it[targetLang] = row.targetLang
                        it[translatedText] = row.translatedText
                        it[modelProfile] = row.modelProfile
                        it[ContentTranslationTable.createdAt] = createdAt
                    }
                }
            } catch (e: Exception) {
                if (!e.isUniqueViolation()) throw e
            }
        }
    }

    /**
     * V1.9.356 -- copies the stored translations of [fromId] to [toId] (all language pairs) where the source hash of a field is EXACTLY the
     * current one of the target. Duplicates are ignored. The caller has established that both may be translated.
     */
    fun copyMatching(
        type: TranslatableContentType,
        fromId: Uuid,
        toId: Uuid,
        hashes: Map<TranslatableField, String>,
    ) {
        if (hashes.isEmpty()) return
        val matching = listForContents(type = type, ids = listOf(fromId)).filter { hashes[it.field] == it.sourceSha256 }
        insertIgnoringDuplicates(matching.map { it.copy(contentId = toId) })
    }

    fun deleteForContent(
        type: TranslatableContentType,
        id: Uuid,
    ): Int =
        ContentTranslationTable.deleteWhere {
            (ContentTranslationTable.contentType eq type.name) and (ContentTranslationTable.contentId eq id)
        }

    /** Deletes every row whose (field, hash) is not current any more -- also fields that are empty now. */
    fun deleteStale(
        type: TranslatableContentType,
        id: Uuid,
        currentHashes: Map<TranslatableField, String>,
    ): Int {
        val existing =
            ContentTranslationTable
                .selectAll()
                .where { (ContentTranslationTable.contentType eq type.name) and (ContentTranslationTable.contentId eq id) }
                .map { it[ContentTranslationTable.field] to it[ContentTranslationTable.sourceSha256] }
                .toSet()
        var deleted = 0
        for ((fieldName, hash) in existing) {
            val field = TranslatableField.entries.firstOrNull { it.name == fieldName }
            if (field == null || currentHashes[field] != hash) {
                deleted +=
                    ContentTranslationTable.deleteWhere {
                        (contentType eq type.name) and (contentId eq id) and
                            (ContentTranslationTable.field eq fieldName) and (sourceSha256 eq hash)
                    }
            }
        }
        return deleted
    }

    /** V1.9.345: deletes every row of [type] whose content id is in [ids] (chunked `IN` lists). */
    fun deleteForContents(
        type: TranslatableContentType,
        ids: Collection<Uuid>,
    ): Int {
        var deleted = 0
        ids.distinct().chunked(IN_CHUNK).forEach { chunk ->
            deleted +=
                ContentTranslationTable.deleteWhere {
                    (ContentTranslationTable.contentType eq type.name) and (ContentTranslationTable.contentId inList chunk)
                }
        }
        return deleted
    }

    /**
     * V1.9.345: deletes the `PARTNER_EVENT` rows that no cached partner event with the effective consent refers to any more (the event left the
     * feed, expired, was blocked, lost the consent or was removed). Selects in Kotlin (a bounded cache) so no `NOT IN` over a nullable column.
     */
    fun deletePartnerOrphans(): Int {
        val stored =
            ContentTranslationTable
                .select(ContentTranslationTable.contentId)
                .where { ContentTranslationTable.contentType eq TranslatableContentType.PARTNER_EVENT.name }
                .withDistinct()
                .map { it[ContentTranslationTable.contentId] }
        if (stored.isEmpty()) return 0
        val live =
            PartnerEventTable
                .select(PartnerEventTable.translationKey)
                .where { PartnerEventTable.translationConsent eq true and PartnerEventTable.translationKey.isNotNull() }
                .mapNotNull { it[PartnerEventTable.translationKey] }
                .toSet()
        return deleteForContents(type = TranslatableContentType.PARTNER_EVENT, ids = stored.filter { it !in live })
    }

    /** V1.9.347: the distinct content ids that have at least one row of [type]. */
    fun storedContentIds(type: TranslatableContentType): List<Uuid> =
        ContentTranslationTable
            .select(ContentTranslationTable.contentId)
            .where { ContentTranslationTable.contentType eq type.name }
            .withDistinct()
            .map { it[ContentTranslationTable.contentId] }

    /** V1.9.347: deletes every row of [type] whose content id is NOT in [liveIds] (the content is gone, or past -- the caller decides what "live" means). */
    fun deleteOrphansAndExpired(
        type: TranslatableContentType,
        liveIds: Set<Uuid>,
    ): Int = deleteForContents(type = type, ids = storedContentIds(type).filter { it !in liveIds })

    /** V1.9.347: every stored row of [type] for the contents [ids] (the data export of the author; chunked `IN` lists). */
    fun listForContents(
        type: TranslatableContentType,
        ids: Collection<Uuid>,
    ): List<ContentTranslationRow> {
        val result = ArrayList<ContentTranslationRow>()
        ids.distinct().chunked(IN_CHUNK).forEach { chunk ->
            ContentTranslationTable
                .selectAll()
                .where { (ContentTranslationTable.contentType eq type.name) and (ContentTranslationTable.contentId inList chunk) }
                .forEach { row ->
                    val field = TranslatableField.entries.firstOrNull { it.name == row[ContentTranslationTable.field] } ?: return@forEach
                    result +=
                        ContentTranslationRow(
                            contentType = type,
                            contentId = row[ContentTranslationTable.contentId],
                            field = field,
                            sourceSha256 = row[ContentTranslationTable.sourceSha256],
                            sourceLang = row[ContentTranslationTable.sourceLang],
                            targetLang = row[ContentTranslationTable.targetLang],
                            translatedText = row[ContentTranslationTable.translatedText],
                            modelProfile = row[ContentTranslationTable.modelProfile],
                            createdAt = row[ContentTranslationTable.createdAt],
                        )
                }
        }
        return result
    }

    /**
     * V1.9.345: [deleteStale] for many contents with ONE select per chunk. ONLY the contents named in [currentHashesById] are looked at: a
     * content that is not in the map is NOT touched (contents of other partners must survive the refetch of one partner; rows of events that
     * left the feed are the job of [deletePartnerOrphans]). For a content in the map, a row whose (field, hash) is not current goes.
     */
    fun deleteStaleForMany(
        type: TranslatableContentType,
        currentHashesById: Map<Uuid, Map<TranslatableField, String>>,
    ): Int {
        var deleted = 0
        currentHashesById.keys.chunked(IN_CHUNK).forEach { ids ->
            val existing =
                ContentTranslationTable
                    .select(ContentTranslationTable.contentId, ContentTranslationTable.field, ContentTranslationTable.sourceSha256)
                    .where { (ContentTranslationTable.contentType eq type.name) and (ContentTranslationTable.contentId inList ids) }
                    .map {
                        Triple(
                            it[ContentTranslationTable.contentId],
                            it[ContentTranslationTable.field],
                            it[ContentTranslationTable.sourceSha256],
                        )
                    }.toSet()
            for ((id, fieldName, hash) in existing) {
                val field = TranslatableField.entries.firstOrNull { it.name == fieldName }
                if (field == null || currentHashesById[id]?.get(field) != hash) {
                    deleted +=
                        ContentTranslationTable.deleteWhere {
                            (contentType eq type.name) and (contentId eq id) and
                                (ContentTranslationTable.field eq fieldName) and (sourceSha256 eq hash)
                        }
                }
            }
        }
        return deleted
    }

    private const val IN_CHUNK = 500
}
