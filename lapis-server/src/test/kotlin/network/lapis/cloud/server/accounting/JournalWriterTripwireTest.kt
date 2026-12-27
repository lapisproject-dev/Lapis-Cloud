package network.lapis.cloud.server.accounting

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan

private const val WRITER = "JournalEntryWriter.kt"

private val INSERT_PATTERNS =
    listOf(
        Regex("""\b(JournalEntryTable|PostingTable|JournalEntryReversalTable)\s*\.\s*(insert\w*|batchInsert|upsert)\b"""),
        Regex("""(?i)insert\s+into\s+(journal_entry|posting|journal_entry_reversal)\b"""),
    )

/**
 * V1.9.399 (REL-10): every journal entry goes through [network.lapis.cloud.server.accounting.journal.JournalEntryWriter], so the
 * closed-year lock, the balance rule and the amount rules hold for every path. (Backup and restore work generically and name no table.)
 */
class JournalWriterTripwireTest :
    FunSpec({
        test("only the writer inserts journal entries, postings and reversal links") {
            val offenders =
                SourceScan.mainFiles().filter { file ->
                    val text = file.readText()
                    // The table pattern looks at code only (comments mention it); raw SQL lives inside string literals.
                    file.name != WRITER &&
                        (INSERT_PATTERNS[0].containsMatchIn(SourceScan.blank(text)) || INSERT_PATTERNS[1].containsMatchIn(text))
                }
            offenders.map { it.name }.shouldBeEmpty()
        }

        test("the only update of a journal entry is the draft posting, which checks the lock first") {
            val updates =
                SourceScan.mainFiles().filter {
                    Regex("""\bJournalEntryTable\s*\.\s*(update|deleteWhere)\b""").containsMatchIn(it.readText())
                }
            updates.map { it.name } shouldBe listOf("AccountingService.kt")
            val source = updates.single().readText()
            Regex("""\bJournalEntryTable\s*\.\s*update\b""").findAll(source).count() shouldBe 1
            val body = source.substringAfter("override suspend fun postDraftEntry")
            (body.indexOf("FiscalPeriodLock.requireOpen") in 0 until body.indexOf("JournalEntryTable.update")) shouldBe true
        }
    })
