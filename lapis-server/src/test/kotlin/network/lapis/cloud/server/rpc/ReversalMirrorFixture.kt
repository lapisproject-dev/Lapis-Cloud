package network.lapis.cloud.server.rpc

import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.db.generated.CostCenterTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.VatRate
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.uuid.Uuid

/**
 * V1.9.399: a reversal made by an open-item workflow copies cost center, VAT values and regional chapter of the original. The workflows
 * themselves never set these, so the test puts them on the original row first. Call [cleanUp] AFTER the journal entries are deleted.
 */
internal class ReversalMirrorFixture {
    private val costCenters = mutableListOf<Uuid>()
    private val chapters = mutableListOf<Uuid>()

    fun decorate(originalEntryId: Uuid) {
        val costCenterId = Uuid.random()
        val chapterId = Uuid.random()
        transaction {
            CostCenterTable.insert {
                it[id] = costCenterId
                it[code] = "RM-${costCenterId.toString().take(8)}"
                it[name] = "Reversal mirror"
                it[description] = null
                it[active] = true
            }
            RegionalChapterTable.insert {
                it[id] = chapterId
                it[name] = "Mirror ${chapterId.toString().take(8)}"
                it[nameKey] = "mirror ${chapterId.toString().take(8)}"
                it[createdAt] = LocalDateTime(2020, 1, 1, 0, 0)
            }
            PostingTable.update({ PostingTable.journalEntryId eq originalEntryId }) {
                it[PostingTable.costCenterId] = costCenterId
                it[vatRate] = VatRate.STANDARD
                it[vatAmount] = BigDecimal("1.23")
            }
            JournalEntryTable.update({ JournalEntryTable.id eq originalEntryId }) {
                it[regionalChapterId] = chapterId
            }
        }
        costCenters += costCenterId
        chapters += chapterId
    }

    /** The one reversal of [originalEntryId] is linked and mirrors every posting with swapped side. */
    fun assertMirrored(originalEntryId: Uuid) {
        transaction {
            val link =
                JournalEntryReversalTable
                    .selectAll()
                    .where { JournalEntryReversalTable.reversedEntryId eq originalEntryId }
                    .single()
            val reversalId = link[JournalEntryReversalTable.reversalEntryId]

            fun chapterOf(entryId: Uuid) =
                JournalEntryTable.selectAll().where { JournalEntryTable.id eq entryId }.single()[JournalEntryTable.regionalChapterId]

            fun lines(
                entryId: Uuid,
                swap: Boolean,
            ) = PostingTable
                .selectAll()
                .where { PostingTable.journalEntryId eq entryId }
                .map { row ->
                    val side = row[PostingTable.side]
                    val effective =
                        if (!swap) {
                            side
                        } else if (side == PostingSide.DEBIT) {
                            PostingSide.CREDIT
                        } else {
                            PostingSide.DEBIT
                        }
                    listOf(
                        row[PostingTable.ledgerAccountId],
                        effective,
                        row[PostingTable.amount].stripTrailingZeros(),
                        row[PostingTable.sphere],
                        row[PostingTable.costCenterId],
                        row[PostingTable.vatRate],
                        row[PostingTable.vatAmount]?.stripTrailingZeros(),
                    ).toString()
                }.sorted()

            chapterOf(reversalId) shouldBe chapterOf(originalEntryId)
            lines(reversalId, swap = true) shouldBe lines(originalEntryId, swap = false)
        }
    }

    fun cleanUp() {
        transaction {
            costCenters.forEach { id -> CostCenterTable.deleteWhere { CostCenterTable.id eq id } }
            chapters.forEach { id -> RegionalChapterTable.deleteWhere { RegionalChapterTable.id eq id } }
        }
        costCenters.clear()
        chapters.clear()
    }
}
