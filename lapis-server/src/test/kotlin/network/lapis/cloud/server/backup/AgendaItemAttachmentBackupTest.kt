package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AgendaItemAttachmentTable
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * V1.9.377 -- `agenda_item_attachment` is a blob table of the organization backup: row AND file travel in the bundle and come back byte
 * for byte. The restore order follows the FK, so the agenda item exists before its attachment.
 */
class AgendaItemAttachmentBackupTest :
    FunSpec({
        test("an agenda item attachment round-trips with its file") {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("agenda-att-backup-source-${Uuid.random()}")
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("agenda-att-backup-target-${Uuid.random()}")
            val sourceRoot = Files.createTempDirectory("agenda-att-source").toFile()
            val targetRoot = Files.createTempDirectory("agenda-att-target").toFile()
            val adminId = Uuid.random()
            val committeeId = Uuid.random()
            val meetingId = Uuid.random()
            val itemId = Uuid.random()
            val attachmentId = Uuid.random()
            val bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x34, 0x0A, 0x01, 0x02, 0x03)
            val key = "agenda/$itemId/$attachmentId.bin"

            transaction(sourceDb) {
                MemberTable.insert {
                    it[id] = adminId
                    it[displayName] = "Agenda Attachment Backup"
                    it[email] = "agenda-att-backup@example.org"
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
                    it[name] = "Backup committee"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "Test"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2027, 1, 1, 0, 0)
                }
                MeetingTable.insert {
                    it[id] = meetingId
                    it[MeetingTable.committeeId] = committeeId
                    it[title] = "Sitzung"
                    it[scheduledAt] = LocalDateTime(2027, 2, 1, 18, 0)
                    it[location] = null
                    it[format] = MeetingFormat.IN_PERSON
                    it[status] = MeetingStatus.PLANNED
                    it[calledBy] = null
                    it[calledAt] = null
                    it[chairMemberId] = null
                    it[minuteTakerMemberId] = null
                    it[protocolDocumentId] = null
                    it[createdAt] = LocalDateTime(2027, 1, 1, 0, 0)
                }
                AgendaItemTable.insert {
                    it[id] = itemId
                    it[AgendaItemTable.meetingId] = meetingId
                    it[position] = 1
                    it[title] = "Punkt"
                    it[description] = null
                    it[presenterMemberId] = null
                }
                AgendaItemAttachmentTable.insert {
                    it[id] = attachmentId
                    it[agendaItemId] = itemId
                    it[uploaderId] = adminId
                    it[storageKey] = key
                    it[originalFilename] = "Vorlage.pdf"
                    it[nameKey] = "vorlage.pdf"
                    it[mimeType] = "application/pdf"
                    it[textCharset] = null
                    it[sizeBytes] = bytes.size.toLong()
                    it[sha256] = "0".repeat(64)
                    it[createdAt] = LocalDateTime(2027, 1, 2, 8, 0)
                }
            }
            sourceRoot.resolve(key).apply { parentFile.mkdirs() }.writeBytes(bytes)

            val bundle = File.createTempFile("agenda-att-bundle-", ".zip")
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

                val rows = transaction(targetDb) { AgendaItemAttachmentTable.selectAll().toList() }
                rows.map { it[AgendaItemAttachmentTable.id] } shouldBe listOf(attachmentId)
                rows.single()[AgendaItemAttachmentTable.agendaItemId] shouldBe itemId
                rows.single()[AgendaItemAttachmentTable.storageKey] shouldBe key
                targetRoot.resolve(key).readBytes() shouldBe bytes
            } finally {
                bundle.delete()
                sourceRoot.deleteRecursively()
                targetRoot.deleteRecursively()
            }
        }
    })
