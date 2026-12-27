package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.accounting.fiscal.FiscalYearCloseEventTable
import network.lapis.cloud.server.accounting.fiscal.FiscalYearCloseTable
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * V1.9.399 -- the close workflow, the lock date, a reversal pair and the request id travel in the organisation backup. The reversal's
 * primary key sorts BEFORE the original's: with a self reference on `journal_entry` the restore would fail, the link table does not care.
 */
class FiscalCloseBackupTest :
    FunSpec({
        test("lock date, close rows, reversal pair and request id round-trip through export and restore") {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("fiscal-backup-source-${Uuid.random()}")
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("fiscal-backup-target-${Uuid.random()}")
            val sourceRoot = Files.createTempDirectory("fiscal-source").toFile()
            val targetRoot = Files.createTempDirectory("fiscal-target").toFile()
            val adminId = Uuid.random()
            val originalId = Uuid.parse("ffffffff-ffff-4fff-8fff-ffffffffffff")
            val reversalId = Uuid.parse("00000000-0000-4000-8000-000000000001")
            val requestId = Uuid.random()
            val at = LocalDateTime(2026, 2, 1, 9, 0)

            transaction(sourceDb) {
                MemberTable.insert {
                    it[id] = adminId
                    it[displayName] = "Fiscal Backup Admin"
                    it[email] = "fiscal-backup-admin@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2025, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = adminId
                    it[passwordHash] = "a-fake-bcrypt-hash-for-backup-verification-only"
                    it.legacyAccountRole(role = AccountRole.ADMIN)
                }
                listOf(originalId, reversalId).forEach { entryId ->
                    JournalEntryTable.insert {
                        it[id] = entryId
                        it[entryDate] = LocalDate(2026, 1, 5)
                        it[description] = "fiscal backup"
                        it[createdBy] = adminId
                        it[status] = JournalEntryStatus.POSTED
                        it[createdAt] = at
                        it[origin] = if (entryId == reversalId) "REVERSAL" else "MANUAL"
                        it[clientRequestId] = if (entryId == originalId) requestId else null
                    }
                }
                JournalEntryReversalTable.insert {
                    it[reversalEntryId] = reversalId
                    it[reversedEntryId] = originalId
                    it[reason] = "Falsch gebucht"
                    it[createdBy] = adminId
                    it[createdAt] = at
                }
                OrganizationSettingsTable.update { it[fiscalLockedThrough] = LocalDate(2025, 12, 31) }
                FiscalYearCloseTable.insert {
                    it[id] = Uuid.random()
                    it[fiscalYear] = 2025
                    it[state] = "CLOSED"
                    it[requestedBy] = adminId
                    it[requestedAt] = at
                    it[confirmedBy] = adminId
                    it[confirmedAt] = at
                    it[version] = 2
                }
                FiscalYearCloseEventTable.insert {
                    it[id] = Uuid.random()
                    it[fiscalYear] = 2025
                    it[event] = "CONFIRMED"
                    it[actorMemberId] = adminId
                    it[actorRole] = "ADMIN"
                    it[occurredAt] = at
                }
            }

            val bundle = File.createTempFile("fiscal-bundle-", ".zip")
            try {
                val actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)
                bundle.outputStream().use { out ->
                    OrganizationExportService(
                        contentKeys = TestBackupKeys.keys,
                        database = sourceDb,
                        documentStorageRoot = sourceRoot,
                    ).streamExport(actor = actor, sink = out)
                }
                OrganizationRestoreService(
                    contentKeys = TestBackupKeys.keys,
                    database = targetDb,
                    documentStorageRoot = targetRoot,
                ).restore(actor = actor, bundleFile = bundle, allowNonEmptyTarget = false)

                transaction(targetDb) {
                    OrganizationSettingsTable.selectAll().single()[OrganizationSettingsTable.fiscalLockedThrough] shouldBe
                        LocalDate(2025, 12, 31)
                    val link = JournalEntryReversalTable.selectAll().single()
                    link[JournalEntryReversalTable.reversalEntryId] shouldBe reversalId
                    link[JournalEntryReversalTable.reversedEntryId] shouldBe originalId
                    JournalEntryTable
                        .selectAll()
                        .where { JournalEntryTable.id eq originalId }
                        .single()[JournalEntryTable.clientRequestId] shouldBe requestId
                    FiscalYearCloseTable.selectAll().single()[FiscalYearCloseTable.state] shouldBe "CLOSED"
                    FiscalYearCloseEventTable.selectAll().single()[FiscalYearCloseEventTable.event] shouldBe "CONFIRMED"
                }
            } finally {
                bundle.delete()
                sourceRoot.deleteRecursively()
                targetRoot.deleteRecursively()
            }
        }
    })
