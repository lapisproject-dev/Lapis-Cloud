package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MotionAttachmentTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MotionStatus
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * V1.9.369 -- `motion_attachment` is a blob table of the organization backup: row AND file travel in the bundle and come back byte for
 * byte, for a SUBMITTED attachment (motion FK) as well as for a still PENDING one (motion_id NULL). The restore order follows the FK, so
 * the motion exists before its attachment.
 */
class MotionAttachmentBackupTest :
    FunSpec({
        test("a submitted and a pending motion attachment round-trip with their files") {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("motion-att-backup-source-${Uuid.random()}")
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("motion-att-backup-target-${Uuid.random()}")
            val sourceRoot = Files.createTempDirectory("motion-att-source").toFile()
            val targetRoot = Files.createTempDirectory("motion-att-target").toFile()
            val adminId = Uuid.random()
            val committeeId = Uuid.random()
            val motionId = Uuid.random()
            val submittedId = Uuid.random()
            val pendingId = Uuid.random()
            val bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x34, 0x0A, 0x01, 0x02, 0x03)
            val submittedKey = "motion/$adminId/$submittedId.bin"
            val pendingKey = "motion/$adminId/$pendingId.bin"

            transaction(sourceDb) {
                MemberTable.insert {
                    it[id] = adminId
                    it[displayName] = "Motion Attachment Backup"
                    it[email] = "motion-att-backup@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2027, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = adminId
                    it[passwordHash] = "a-fake-bcrypt-hash-for-backup-verification-only"
                    it.legacyAccountRole(role = AccountRole.ADMIN)
                }
                CommitteeTable.insert {
                    it[id] = committeeId
                    it[name] = "Backup assembly"
                    it[type] = CommitteeType.GENERAL_ASSEMBLY
                    it[description] = "Test"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2027, 1, 1, 0, 0)
                }
                MotionTable.insert {
                    it[id] = motionId
                    it[targetCommitteeId] = committeeId
                    it[title] = "Antrag"
                    it[rationale] = "R"
                    it[text] = "T"
                    it[submitterMemberId] = adminId
                    it[status] = MotionStatus.SUBMITTED
                    it[submittedAt] = LocalDateTime(2027, 1, 2, 9, 0)
                    it[reviewedBy] = null
                    it[reviewedAt] = null
                    it[reviewNote] = null
                    it[meetingId] = null
                    it[agendaItemId] = null
                    it[resolutionId] = null
                    it[withdrawnAt] = null
                    it[amendsMotionId] = null
                    it[currentText] = null
                }
                listOf(submittedId to submittedKey, pendingId to pendingKey).forEach { (attachmentId, key) ->
                    MotionAttachmentTable.insert {
                        it[id] = attachmentId
                        it[MotionAttachmentTable.motionId] = if (attachmentId == submittedId) motionId else null
                        it[uploaderId] = adminId
                        it[storageKey] = key
                        it[originalFilename] = "Datei-$attachmentId.pdf"
                        it[nameKey] = "datei-$attachmentId.pdf"
                        it[mimeType] = "application/pdf"
                        it[textCharset] = null
                        it[sizeBytes] = bytes.size.toLong()
                        it[sha256] = "0".repeat(64)
                        it[createdAt] = LocalDateTime(2027, 1, 2, 8, 0)
                    }
                }
            }
            listOf(submittedKey, pendingKey).forEach { sourceRoot.resolve(it).apply { parentFile.mkdirs() }.writeBytes(bytes) }

            val bundle = File.createTempFile("motion-att-bundle-", ".zip")
            try {
                val actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)
                bundle.outputStream().use { out ->
                    OrganizationExportService(
                        contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                        database = sourceDb,
                        documentStorageRoot = sourceRoot,
                    ).streamExport(actor = actor, sink = out)
                }
                OrganizationRestoreService(
                    contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                    database = targetDb,
                    documentStorageRoot = targetRoot,
                ).restore(actor = actor, bundleFile = bundle, allowNonEmptyTarget = false)

                val rows = transaction(targetDb) { MotionAttachmentTable.selectAll().associateBy { it[MotionAttachmentTable.id] } }
                rows.keys shouldBe setOf(submittedId, pendingId)
                rows.getValue(submittedId)[MotionAttachmentTable.motionId] shouldBe motionId
                rows.getValue(pendingId)[MotionAttachmentTable.motionId] shouldBe null
                rows.getValue(submittedId)[MotionAttachmentTable.storageKey] shouldBe submittedKey
                targetRoot.resolve(submittedKey).readBytes() shouldBe bytes
                targetRoot.resolve(pendingKey).readBytes() shouldBe bytes
            } finally {
                bundle.delete()
                sourceRoot.deleteRecursively()
                targetRoot.deleteRecursively()
            }
        }
    })
