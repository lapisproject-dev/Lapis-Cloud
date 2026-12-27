package network.lapis.cloud.server.accounting.receipts

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.generated.DocumentFolderTable
import network.lapis.cloud.server.db.generated.DocumentTable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.uuid.Uuid

private const val CHUNK = 500

/** The archive folder and title of an individual receipt (see `generateSpendenbescheinigung`). */
private const val SINGLE_RECEIPT_FOLDER = "Spendenbescheinigungen"

/**
 * V1.9.400 -- individual receipts issued BEFORE the register existed leave only an archived document. This finds candidates whose archive title
 * "Spendenbescheinigung <name> <date>" matches. It is deliberately fuzzy (today's name, same date), so it only WARNS: a person decides per donor.
 */
internal object LegacySingleReceiptDetector {
    fun warnedDonors(
        candidates: CandidateResult,
        displayNames: Map<Uuid, String>,
    ): Set<Uuid> {
        // Donors may share a display name: one title then stands for all of them, and every one is warned.
        val titles: Map<String, Set<Uuid>> =
            candidates.byDonor
                .flatMap { (donor, entries) ->
                    entries.map { archiveTitle(donorName = displayNames[donor], entryDate = it.entryDate) to donor }
                }.groupBy(keySelector = { it.first }, valueTransform = { it.second })
                .mapValues { it.value.toSet() }
        return archived(titles.keys).flatMap { titles[it].orEmpty() }.toSet()
    }

    /** V1.9.404: the donation entries (id to donor name and date) a fuzzy archive match exists for. Same caveat: a warning only. */
    fun warnedEntries(entries: Map<Uuid, Pair<String, LocalDate>>): Set<Uuid> {
        val titles = entries.mapValues { (_, donation) -> archiveTitle(donorName = donation.first, entryDate = donation.second) }
        val found = archived(titles.values.toSet())
        return titles.filterValues { it in found }.keys
    }

    private fun archiveTitle(
        donorName: String?,
        entryDate: LocalDate,
    ): String = "Spendenbescheinigung $donorName $entryDate"

    private fun archived(titles: Set<String>): Set<String> =
        titles
            .toList()
            .chunked(CHUNK)
            .flatMap { chunk ->
                (DocumentTable innerJoin DocumentFolderTable)
                    .select(DocumentTable.title)
                    .where { (DocumentFolderTable.name inList listOf(SINGLE_RECEIPT_FOLDER)) and (DocumentTable.title inList chunk) }
                    .map { it[DocumentTable.title] }
            }.toSet()
}
