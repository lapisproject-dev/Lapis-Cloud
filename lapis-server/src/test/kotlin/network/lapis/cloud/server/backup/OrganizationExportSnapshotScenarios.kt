package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import network.lapis.cloud.server.audit.AuditChainVerifier
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.PostingSide
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.IOException
import java.io.OutputStream
import java.math.BigDecimal
import java.nio.file.Files
import kotlin.uuid.Uuid

/** A booking and a chat message with their parents: the rows an export under load could tear apart. */
internal fun seedConcurrentRows(
    database: Database,
    actor: CurrentMember,
    number: String,
) {
    val account = Uuid.random()
    val entry = Uuid.random()
    val group = Uuid.random()
    val at = nowLocalDateTime()
    transaction(database) {
        LedgerAccountTable.insert {
            it[id] = account
            it[accountNumber] = number
            it[name] = "Snapshot-Konto $number"
            it[accountClass] = 4
            it[type] = LedgerAccountType.INCOME
            it[active] = true
            it[reserveType] = null
            it[isCashRegister] = false
        }
        JournalEntryTable.insert {
            it[id] = entry
            it[entryDate] = at.date
            it[description] = "Snapshot-Buchung"
            it[voucherReference] = null
            it[createdBy] = actor.memberId
            it[status] = JournalEntryStatus.POSTED
            it[postedAt] = at
            it[createdAt] = at
            it[donorMemberId] = null
            it[donorCategory] = null
            it[externalDonorId] = null
        }
        PostingTable.insert {
            it[id] = Uuid.random()
            it[side] = PostingSide.CREDIT
            it[amount] = BigDecimal("1.00")
            it[sphere] = GemeinnuetzigkeitSphere.IDEELLER_BEREICH
            it[journalEntryId] = entry
            it[ledgerAccountId] = account
            it[costCenterId] = null
        }
        ChatGroupTable.insert {
            it[id] = group
            it[name] = "Snapshot $number"
            it[createdBy] = actor.memberId
            it[createdAt] = at
        }
        ChatGroupMessageTable.insert {
            it[id] = Uuid.random()
            it[groupId] = group
            it[senderId] = actor.memberId
            it[kind] = "TEXT"
            it[body] = "während des Exports"
            it[sentAt] = at
        }
    }
    recordAudit(database = database, actor = actor, note = "snapshot-$number")
}

/** V1.9.395 (REL-02): the export is one snapshot. Sequential part (H2 and PostgreSQL); concurrency is proven in the PostgreSQL twin. */
abstract class OrganizationExportSnapshotScenarios(
    postgres: Boolean,
    extra: FunSpec.() -> Unit = {},
) : FunSpec({
        test("a bundle restores into a fresh database with a consistent, valid audit chain") {
            val source = newWaveDatabase(postgres)
            val target = newWaveDatabase(postgres)
            try {
                val admin = seedWaveAdmin(source.database)
                seedConcurrentRows(database = source.database, actor = admin, number = "40001")
                val bundle = exportBundle(database = source.database, actor = admin)

                val state = bundleRows(bundle = bundle, table = "audit_log_chain_state").single()
                val newest =
                    bundleRows(bundle = bundle, table = "audit_log_entry").maxOf { it.getValue("sequence_number").toString().toLong() }
                state.getValue("last_sequence_number").toString() shouldBe newest.toString()

                restoreService(database = target.database).restore(actor = admin, bundleFile = bundle).warnings shouldBe emptyList()
                transaction(target.database) { AuditChainVerifier.verifyAll().valid } shouldBe true
            } finally {
                source.close()
                target.close()
            }
        }

        test("a failure mid-stream records FAILED and is never retried") {
            val source = newWaveDatabase(postgres)
            try {
                val admin = seedWaveAdmin(source.database)
                var tablesWritten = 0
                val failingSink =
                    object : OutputStream() {
                        private var bytes = 0

                        override fun write(b: Int) {
                            if (++bytes > 200) throw IOException("client went away")
                        }
                    }
                val failure =
                    runCatching {
                        OrganizationExportService(
                            database = source.database,
                            documentStorageRoot = Files.createTempDirectory("snapshot-fail").toFile(),
                            contentKeys = TestBackupKeys.keys,
                            afterTableWritten = { tablesWritten++ },
                        ).streamExport(actor = admin, sink = failingSink)
                    }.exceptionOrNull()
                failure!!.message!! shouldContain "client went away"
                countRows(database = source.database, table = "backup_operation_log") shouldBe 1L
                transaction(source.database) {
                    exec("SELECT status FROM backup_operation_log") { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                } shouldBe "FAILED"
            } finally {
                source.close()
            }
        }

        extra()
    })
