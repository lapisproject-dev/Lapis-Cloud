package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

/**
 * V1.9.388 downgrade check: a bundle of format 1/2 is plain by definition, so a private column whose text merely LOOKS like a seal
 * (a chat line reading "v1:ok:danke") is ordinary data and must restore as it is, never be refused or opened as a sealed value.
 */
class SealShapedPlainValueRestoreTest :
    FunSpec({
        test("a format 2 bundle whose chat message reads like a seal restores successfully and keeps the text") {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("sealshape-source-${Uuid.random()}")
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("sealshape-target-${Uuid.random()}")
            val sourceRoot = Files.createTempDirectory("sealshape-source").toFile()
            val targetRoot = Files.createTempDirectory("sealshape-target").toFile()
            val admin = Uuid.random()
            val group = Uuid.random()
            val message = Uuid.random()
            val at = LocalDateTime(2027, 1, 2, 9, 0)
            val sealShaped = "v1:ok:danke"

            transaction(sourceDb) {
                MemberTable.insert {
                    it[id] = admin
                    it[displayName] = "Seal Shape Admin"
                    it[email] = "seal-shape-admin@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2027, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = admin
                    it.legacyAccountRole(role = AccountRole.ADMIN)
                }
                ChatGroupTable.insert {
                    it[id] = group
                    it[name] = "Siegel"
                    it[createdBy] = admin
                    it[createdAt] = at
                }
                ChatGroupMessageTable.insert {
                    it[id] = message
                    it[groupId] = group
                    it[senderId] = admin
                    it[kind] = "TEXT"
                    it[body] = sealShaped
                    it[sentAt] = at
                }
            }

            // A format 3 OMITTED export is the closest real bundle; the manifest is then rewritten to what a format 2 writer produced.
            val original = File.createTempFile("sealshape-original-", ".zip")
            val legacy = File.createTempFile("sealshape-legacy-", ".zip")
            try {
                original.outputStream().use { out ->
                    OrganizationExportService(database = sourceDb, documentStorageRoot = sourceRoot, contentKeys = null).streamExport(
                        actor = CurrentMember(memberId = admin, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                        sink = out,
                    )
                }
                ZipFile(original).use { source ->
                    val manifest =
                        Json.decodeFromString<BackupManifest>(
                            source.getInputStream(source.getEntry(MANIFEST_ENTRY_NAME)).readBytes().decodeToString(),
                        )
                    val messageEntry = DATA_ENTRY_PREFIX + "chat_group_message.jsonl"
                    // The data entry is rewritten so that the plain, seal-shaped text is in the file and the checksum matches again.
                    val rewrittenLines =
                        source
                            .getInputStream(source.getEntry(messageEntry))
                            .bufferedReader()
                            .readLines()
                            .filter { it.isNotBlank() }
                            .map { line ->
                                val row = Json.parseToJsonElement(line) as JsonObject
                                Json.encodeToString(
                                    JsonObject.serializer(),
                                    JsonObject(
                                        row +
                                            mapOf(
                                                "body" to JsonPrimitive(sealShaped),
                                                "redacted_at" to JsonNull,
                                                "redaction" to JsonNull,
                                            ),
                                    ),
                                )
                            }
                    val rewritten = rewrittenLines.joinToString(separator = "") { it + "\n" }.toByteArray(Charsets.UTF_8)
                    val sha = MessageDigest.getInstance("SHA-256").digest(rewritten).toHexLower()
                    val legacyManifest =
                        manifest.copy(
                            formatVersion = 2,
                            privateContent = null,
                            contentKeyId = null,
                            sealedColumns = emptyMap(),
                            sealedBlobCount = 0,
                            tables = manifest.tables.map { if (it.tableName == "chat_group_message") it.copy(contentSha256 = sha) else it },
                        )
                    ZipOutputStream(legacy.outputStream()).use { out ->
                        source.entries().asSequence().forEach { entry ->
                            out.putNextEntry(ZipEntry(entry.name))
                            when (entry.name) {
                                MANIFEST_ENTRY_NAME ->
                                    out.write(
                                        Json.encodeToString(BackupManifest.serializer(), legacyManifest).toByteArray(Charsets.UTF_8),
                                    )
                                messageEntry -> out.write(rewritten)
                                else -> source.getInputStream(entry).copyTo(out)
                            }
                            out.closeEntry()
                        }
                    }
                }

                OrganizationRestoreService(
                    database = targetDb,
                    documentStorageRoot = targetRoot,
                    contentKeys = TestBackupKeys.keys,
                ).restore(
                    actor = CurrentMember(memberId = admin, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                    bundleFile = legacy,
                )

                transaction(targetDb) {
                    ChatGroupMessageTable.selectAll().map { it[ChatGroupMessageTable.body] }
                } shouldBe listOf(sealShaped)
            } finally {
                original.delete()
                legacy.delete()
            }
        }
    })
