package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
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
 * V1.9.387 -- the preparation notes are part of the whole-organisation backup (an explicit decision, see the comment in
 * [OrganizationSchemaCatalog]): the table is not excluded, and a note round-trips with its version and its (possibly erased) author.
 */
class MeetingPreparationNoteBackupTest :
    FunSpec({
        beforeSpec {
            network.lapis.cloud.server.db.DatabaseConfig
                .connect()
        }

        test("meeting_preparation_note is exported (not in EXCLUDED_TABLES)") {
            OrganizationSchemaCatalog.EXCLUDED_TABLES.containsKey("meeting_preparation_note") shouldBe false
            val exported = transaction { OrganizationSchemaCatalog.exportableTables(this).map { it.tableName } }
            ("meeting_preparation_note" in exported) shouldBe true
        }

        class Source(
            val db: org.jetbrains.exposed.v1.jdbc.Database,
            val root: File,
            val adminId: Uuid,
            val noteId: Uuid,
            val itemId: Uuid,
        )

        fun newSource(): Source {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("prepnote-backup-source-${Uuid.random()}")
            val sourceRoot = Files.createTempDirectory("prepnote-source").toFile()
            val adminId = Uuid.random()
            val committeeId = Uuid.random()
            val meetingId = Uuid.random()
            val itemId = Uuid.random()
            val noteId = Uuid.random()
            val at = LocalDateTime(2027, 1, 2, 8, 0)

            transaction(sourceDb) {
                MemberTable.insert {
                    it[id] = adminId
                    it[displayName] = "Prep Note Backup"
                    it[email] = "prepnote-backup@example.org"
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
                    it[createdAt] = at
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
                    it[chairMemberId] = adminId
                    it[minuteTakerMemberId] = null
                    it[protocolDocumentId] = null
                    it[createdAt] = at
                }
                AgendaItemTable.insert {
                    it[id] = itemId
                    it[AgendaItemTable.meetingId] = meetingId
                    it[position] = 1
                    it[title] = "Punkt"
                    it[description] = null
                    it[presenterMemberId] = null
                }
                MeetingPreparationNoteTable.insert {
                    it[id] = noteId
                    it[MeetingPreparationNoteTable.meetingId] = meetingId
                    it[agendaItemId] = itemId
                    it[body] = "Notiz fuer die Sicherung"
                    it[version] = 3L
                    it[lastAuthorMemberId] = null
                    it[createdAt] = at
                    it[updatedAt] = at
                }
            }

            return Source(sourceDb, sourceRoot, adminId, noteId, itemId)
        }

        test("a note round-trips through export and restore") {
            val src = newSource()
            val sourceDb = src.db
            val sourceRoot = src.root
            val adminId = src.adminId
            val noteId = src.noteId
            val itemId = src.itemId
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("prepnote-backup-target-${Uuid.random()}")
            val targetRoot = Files.createTempDirectory("prepnote-target").toFile()
            val bundle = File.createTempFile("prepnote-bundle-", ".zip")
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
                val row = transaction(targetDb) { MeetingPreparationNoteTable.selectAll().single() }
                row[MeetingPreparationNoteTable.id] shouldBe noteId
                row[MeetingPreparationNoteTable.agendaItemId] shouldBe itemId
                row[MeetingPreparationNoteTable.body] shouldBe "Notiz fuer die Sicherung"
                row[MeetingPreparationNoteTable.version] shouldBe 3L
                row[MeetingPreparationNoteTable.lastAuthorMemberId] shouldBe null
            } finally {
                bundle.delete()
                sourceRoot.deleteRecursively()
                targetRoot.deleteRecursively()
            }
        }

        test("the bundle holds the note only sealed; a wrong key and an OMITTED bundle behave as documented") {
            val src = newSource()
            val actor = CurrentMember(memberId = src.adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)
            val sealed = File.createTempFile("prepnote-sealed-", ".zip")
            val omitted = File.createTempFile("prepnote-omitted-", ".zip")
            val targetRoot = Files.createTempDirectory("prepnote-target2").toFile()
            try {
                sealed.outputStream().use { out ->
                    OrganizationExportService(contentKeys = TestBackupKeys.keys, database = src.db, documentStorageRoot = src.root)
                        .streamExport(actor = actor, sink = out)
                }
                omitted.outputStream().use { out ->
                    OrganizationExportService(database = src.db, documentStorageRoot = src.root).streamExport(actor = actor, sink = out)
                }

                fun text(file: File): String =
                    java.util.zip.ZipFile(file).use { zip ->
                        zip.entries().asSequence().joinToString("\n") { String(zip.getInputStream(it).readBytes(), Charsets.ISO_8859_1) }
                    }
                (text(sealed).contains("Notiz fuer die Sicherung")) shouldBe false
                (text(omitted).contains("Notiz fuer die Sicherung")) shouldBe false

                // wrong key: refused before anything is written
                val wrongTarget = TestDatabaseFactory.freshMigratedH2Database("prepnote-wrongkey-${Uuid.random()}")
                val wrong =
                    runCatching {
                        OrganizationRestoreService(
                            contentKeys = TestBackupKeys.otherKeys,
                            database = wrongTarget,
                            documentStorageRoot = targetRoot,
                        ).restore(actor = actor, bundleFile = sealed)
                    }.exceptionOrNull()
                (wrong is IncompatibleBundleException) shouldBe true
                transaction(wrongTarget) { MeetingPreparationNoteTable.selectAll().count() } shouldBe 0L
                transaction(wrongTarget) { MemberTable.selectAll().count() } shouldBe 0L
                // no key at all: also refused
                val keyless =
                    runCatching {
                        OrganizationRestoreService(
                            database = wrongTarget,
                            documentStorageRoot = targetRoot,
                        ).restore(actor = actor, bundleFile = sealed)
                    }.exceptionOrNull()
                (keyless is IncompatibleBundleException) shouldBe true

                // OMITTED: needs the acknowledgement, then restores without the note
                val omitTarget = TestDatabaseFactory.freshMigratedH2Database("prepnote-omit-${Uuid.random()}")
                val notAcked =
                    runCatching {
                        OrganizationRestoreService(
                            database = omitTarget,
                            documentStorageRoot = targetRoot,
                        ).restore(actor = actor, bundleFile = omitted)
                    }.exceptionOrNull()
                (notAcked is OmittedContentNotAcknowledgedException) shouldBe true
                transaction(omitTarget) { MemberTable.selectAll().count() } shouldBe 0L
                OrganizationRestoreService(database = omitTarget, documentStorageRoot = targetRoot)
                    .restore(actor = actor, bundleFile = omitted, acknowledgeOmitted = true)
                transaction(omitTarget) { MeetingPreparationNoteTable.selectAll().count() } shouldBe 0L
                transaction(omitTarget) { MemberTable.selectAll().count() > 0L } shouldBe true
            } finally {
                sealed.delete()
                omitted.delete()
                src.root.deleteRecursively()
                targetRoot.deleteRecursively()
            }
        }
    })
