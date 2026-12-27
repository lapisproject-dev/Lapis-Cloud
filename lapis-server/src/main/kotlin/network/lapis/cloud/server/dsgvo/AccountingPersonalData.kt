package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.accounting.audit.CashAuditGrantTable
import network.lapis.cloud.server.accounting.fiscal.FiscalYearCloseEventTable
import network.lapis.cloud.server.accounting.fiscal.FiscalYearCloseTable
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptRunTable
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptTable
import network.lapis.cloud.server.accounting.receipts.DonationReceiptRegisterTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * Owns [JournalEntryTable] -- the only member-FK-bearing table of the accounting domain
 * (V0.3.1): `journal_entry.created_by`. `ledger_account` and `posting` have no member FK at all
 * (an account/posting is never tied to a specific member) and therefore need no
 * [PersonalDataRegistry.noPersonalDataAllowlist] entry either -- `PersonalDataCoverageTest`'s
 * `information_schema` walk only ever inspects FKs that reference `member(id)`.
 *
 * **Retained unconditionally, regardless of [ErasureMode] -- no field is ever cleared.** This is
 * a stronger retain-with-reason than [ContributionPersonalData]'s own (which still clears the
 * free-text `note` column): every field of a posted journal entry is *itself* the material legal
 * record. Accounting records fall under GoBD (Grundsätze zur ordnungsmäßigen Führung und
 * Aufbewahrung von Büchern) / §257 HGB / §147 AO, all of which mandate a minimum ten-year
 * retention that is immune to a DSGVO erasure request (Art. 17(3)(b) DSGVO -- erasure does not
 * apply where processing is necessary for compliance with a legal obligation). `created_by` stays
 * intact and now resolves to the anonymized [network.lapis.cloud.server.db.generated.MemberTable]
 * row post-erasure, same as every other retain-with-reason contributor (display anonymized via
 * `member.anonymized_at`, the journal FK itself retained) -- see [FoundationPersonalData].
 *
 * V0.4.1: [JournalEntryTable.donorMemberId] (nullable donor attribution, see
 * `10-accounting.kuml.kts` file header) is matched here too, alongside `created_by` -- a donor
 * whose donation is booked by a *different* treasurer must still see that entry in their own
 * export, and it must still be counted as retained on erasure, for the same GoBD/§257 HGB/§147 AO
 * reasoning as every other field of a posted journal entry.
 */
object AccountingPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "accounting"
    override val displayName = "Buchhaltung"

    // V1.9.399: the reversal links and the fiscal-year close history name the acting members; retained like the journal itself.
    // V1.9.400: cash audit grants, the receipt register and the collective receipts (the audit note and receipt data stay as evidence).
    override val coveredTables =
        setOf(
            JournalEntryTable,
            JournalEntryReversalTable,
            FiscalYearCloseTable,
            FiscalYearCloseEventTable,
            CashAuditGrantTable,
            DonationReceiptRegisterTable,
            CollectiveReceiptRunTable,
            CollectiveReceiptTable,
        )

    override fun exportMember(memberId: Uuid) =
        buildJsonArray {
            JournalEntryTable
                .selectAll()
                .where { (JournalEntryTable.createdBy eq memberId) or (JournalEntryTable.donorMemberId eq memberId) }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[JournalEntryTable.id].toString())
                            put("entryDate", row[JournalEntryTable.entryDate].toString())
                            put("description", row[JournalEntryTable.description])
                            put("voucherReference", row[JournalEntryTable.voucherReference])
                            put("status", row[JournalEntryTable.status].name)
                            put("postedAt", row[JournalEntryTable.postedAt]?.toString())
                            put("role", if (row[JournalEntryTable.createdBy] == memberId) "createdBy" else "donorMemberId")
                        },
                    )
                }
            JournalEntryReversalTable
                .selectAll()
                .where { JournalEntryReversalTable.createdBy eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("reversalEntryId", row[JournalEntryReversalTable.reversalEntryId].toString())
                            put("reversedEntryId", row[JournalEntryReversalTable.reversedEntryId].toString())
                            put("reason", row[JournalEntryReversalTable.reason])
                            put("createdAt", row[JournalEntryReversalTable.createdAt].toString())
                            put("role", "reversalCreatedBy")
                        },
                    )
                }
            FiscalYearCloseEventTable
                .selectAll()
                .where { FiscalYearCloseEventTable.actorMemberId eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("fiscalYear", row[FiscalYearCloseEventTable.fiscalYear])
                            put("event", row[FiscalYearCloseEventTable.event])
                            put("occurredAt", row[FiscalYearCloseEventTable.occurredAt].toString())
                            put("note", row[FiscalYearCloseEventTable.note])
                            put("role", "fiscalYearCloseActor")
                        },
                    )
                }
            CashAuditGrantTable
                .selectAll()
                .where { CashAuditGrantTable.memberId eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("fiscalYear", row[CashAuditGrantTable.fiscalYear])
                            put("validFrom", row[CashAuditGrantTable.validFrom].toString())
                            put("validUntil", row[CashAuditGrantTable.validUntil].toString())
                            put("revokedAt", row[CashAuditGrantTable.revokedAt]?.toString())
                            put("signedOffAt", row[CashAuditGrantTable.signedOffAt]?.toString())
                            put("role", "cashAuditor")
                        },
                    )
                }
            CollectiveReceiptTable
                .selectAll()
                .where { CollectiveReceiptTable.donorMemberId eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("calendarYear", row[CollectiveReceiptTable.calendarYear])
                            put("state", row[CollectiveReceiptTable.state])
                            put("totalAmount", row[CollectiveReceiptTable.totalAmount].toPlainString())
                            put("issuedAt", row[CollectiveReceiptTable.issuedAt]?.toString())
                            put("role", "collectiveReceiptDonor")
                        },
                    )
                }
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val total =
            JournalEntryTable
                .selectAll()
                .where { (JournalEntryTable.createdBy eq memberId) or (JournalEntryTable.donorMemberId eq memberId) }
                .count()
        val reason =
            "GoBD/§257 HGB/§147 AO: Storno und Geschaeftsjahresabschluss sind Teil der Buchfuehrung und werden 10 Jahre aufbewahrt."
        val others =
            listOf(
                "journal_entry_reversal" to
                    JournalEntryReversalTable.selectAll().where { JournalEntryReversalTable.createdBy eq memberId }.count(),
                "fiscal_year_close" to
                    FiscalYearCloseTable
                        .selectAll()
                        .where {
                            (FiscalYearCloseTable.requestedBy eq memberId) or
                                (FiscalYearCloseTable.confirmedBy eq memberId) or
                                (FiscalYearCloseTable.reopenedBy eq memberId)
                        }.count(),
                "fiscal_year_close_event" to
                    FiscalYearCloseEventTable.selectAll().where { FiscalYearCloseEventTable.actorMemberId eq memberId }.count(),
            ).map { (table, count) -> TableErasureOutcome(table = table, rowsRetained = count.toInt(), retentionReason = reason) }
        val receiptReason = "GoBD/§147 AO: Nachweis ausgestellter Zuwendungsbestaetigungen, 10 Jahre."
        val cashAuditReason = "Nachweis der Kassenpruefung, 10 Jahre."
        val v1400 =
            listOf(
                Triple(
                    "cash_audit_grant",
                    CashAuditGrantTable
                        .selectAll()
                        .where {
                            (CashAuditGrantTable.memberId eq memberId) or (CashAuditGrantTable.grantedBy eq memberId) or
                                (CashAuditGrantTable.revokedBy eq memberId)
                        }.count(),
                    cashAuditReason,
                ),
                Triple(
                    "donation_receipt_register",
                    DonationReceiptRegisterTable.selectAll().where { DonationReceiptRegisterTable.issuedBy eq memberId }.count(),
                    receiptReason,
                ),
                Triple(
                    "collective_receipt_run",
                    CollectiveReceiptRunTable.selectAll().where { CollectiveReceiptRunTable.startedBy eq memberId }.count(),
                    receiptReason,
                ),
                Triple(
                    "collective_receipt",
                    CollectiveReceiptTable.selectAll().where { CollectiveReceiptTable.donorMemberId eq memberId }.count(),
                    receiptReason,
                ),
            ).map { (table, count, why) -> TableErasureOutcome(table = table, rowsRetained = count.toInt(), retentionReason = why) }
        return others + v1400 +
            TableErasureOutcome(
                table = "journal_entry",
                rowsRetained = total.toInt(),
                retentionReason =
                    "GoBD/§257 HGB/§147 AO handelsrechtliche Aufbewahrungspflicht (10 Jahre) -- " +
                        "Buchungssaetze sind der materielle Rechnungslegungsnachweis selbst, kein Feld " +
                        "wird geloescht oder anonymisiert.",
            )
    }
}
