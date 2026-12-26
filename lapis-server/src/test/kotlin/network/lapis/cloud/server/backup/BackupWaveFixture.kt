package network.lapis.cloud.server.backup

import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.PostgresTestSupport
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

/** One migrated database for a test, H2 or PostgreSQL; [close] drops what has to be dropped. */
internal class WaveDatabase(
    val database: Database,
    val close: () -> Unit,
)

internal fun newWaveDatabase(postgres: Boolean): WaveDatabase {
    if (!postgres) return WaveDatabase(database = TestDatabaseFactory.freshMigratedH2Database("wave8-${Uuid.random()}")) {}
    DatabaseConfig.connect()
    val ambient = TransactionManager.defaultDatabase
    val pg = PostgresTestSupport.createDatabase()
    TransactionManager.defaultDatabase = ambient
    return WaveDatabase(database = pg.database) { pg.close() }
}

internal fun seedWaveAdmin(database: Database): CurrentMember {
    val adminId = Uuid.random()
    transaction(database) {
        MemberTable.insert {
            it[id] = adminId
            it[displayName] = "Wave Admin"
            it[email] = "wave-admin-$adminId@example.org"
            it[status] = MemberStatus.ACTIVE
            it[joinedAt] = LocalDate(2027, 1, 1)
            it[membershipTierId] = null
        }
        AccountTable.insert {
            it[id] = Uuid.random()
            it[memberId] = adminId
            it.legacyAccountRole(role = AccountRole.ADMIN)
        }
    }
    return CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)
}

internal fun recordAudit(
    database: Database,
    actor: CurrentMember,
    note: String,
) {
    transaction(database) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.ORGANIZATION_SETTINGS,
            entityId = Uuid.random(),
            action = AuditAction.UPDATE,
            after = note,
        )
    }
}

internal fun exportBundle(
    database: Database,
    actor: CurrentMember,
    afterTableWritten: (String) -> Unit = {},
): File {
    val file = File.createTempFile("wave8-bundle-", ".zip")
    file.outputStream().use { out ->
        OrganizationExportService(
            database = database,
            documentStorageRoot = Files.createTempDirectory("wave8-src").toFile(),
            contentKeys = TestBackupKeys.keys,
            afterTableWritten = afterTableWritten,
        ).streamExport(actor = actor, sink = out)
    }
    return file
}

internal fun restoreService(
    database: Database,
    gate: MaintenanceGate = MaintenanceGate(),
    afterTableRestored: (String) -> Unit = {},
): OrganizationRestoreService =
    OrganizationRestoreService(
        database = database,
        documentStorageRoot = Files.createTempDirectory("wave8-dst").toFile(),
        contentKeys = TestBackupKeys.keys,
        gate = gate,
        afterTableRestored = afterTableRestored,
    )

internal fun bundleRows(
    bundle: File,
    table: String,
): List<JsonObject> =
    ZipFile(bundle).use { zip ->
        zip
            .getInputStream(zip.getEntry("$DATA_ENTRY_PREFIX$table.jsonl"))
            .bufferedReader()
            .readLines()
            .map { Json.parseToJsonElement(it).jsonObject }
    }

/** A copy of [bundle] with the rows of [table] replaced; the manifest's digest and row count are made to fit again. */
internal fun rewriteBundle(
    bundle: File,
    table: String,
    formatVersion: Int? = null,
    transform: (List<JsonObject>) -> List<JsonObject>,
): File {
    val rows = transform(bundleRows(bundle = bundle, table = table))
    val data =
        rows
            .joinToString("") { Json.encodeToString(JsonObject.serializer(), it) + "\n" }
            .toByteArray(Charsets.UTF_8)
    val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    val target = File.createTempFile("wave8-rewritten-", ".zip")
    ZipFile(bundle).use { source ->
        ZipOutputStream(target.outputStream()).use { out ->
            source.entries().asSequence().forEach { entry ->
                out.putNextEntry(ZipEntry(entry.name))
                when (entry.name) {
                    "$DATA_ENTRY_PREFIX$table.jsonl" -> out.write(data)
                    MANIFEST_ENTRY_NAME -> {
                        val manifest =
                            Json.decodeFromString(
                                BackupManifest.serializer(),
                                source.getInputStream(entry).readBytes().toString(Charsets.UTF_8),
                            )
                        val changed =
                            manifest.copy(
                                formatVersion = formatVersion ?: manifest.formatVersion,
                                tables =
                                    manifest.tables.map {
                                        if (it.tableName == table) it.copy(rowCount = rows.size.toLong(), contentSha256 = digest) else it
                                    },
                            )
                        out.write(Json.encodeToString(BackupManifest.serializer(), changed).toByteArray(Charsets.UTF_8))
                    }
                    else -> source.getInputStream(entry).use { it.copyTo(out) }
                }
                out.closeEntry()
            }
        }
    }
    return target
}

internal fun countRows(
    database: Database,
    table: String,
): Long =
    transaction(database) {
        exec("SELECT COUNT(*) FROM $table") { rs ->
            rs.next()
            rs.getLong(1)
        }!!
    }

/** The same bundle declared as format 2: plain private content, no declaration, no sealed values (the chat tables are not used here). */
internal fun asFormatTwo(bundle: File): File {
    val target = File.createTempFile("wave8-format2-", ".zip")
    ZipFile(bundle).use { source ->
        ZipOutputStream(target.outputStream()).use { out ->
            source.entries().asSequence().forEach { entry ->
                out.putNextEntry(ZipEntry(entry.name))
                if (entry.name == MANIFEST_ENTRY_NAME) {
                    val manifest =
                        Json.decodeFromString(
                            BackupManifest.serializer(),
                            source.getInputStream(entry).readBytes().toString(Charsets.UTF_8),
                        )
                    val changed =
                        manifest.copy(
                            formatVersion = 2,
                            privateContent = null,
                            contentKeyId = null,
                            sealedColumns = emptyMap(),
                        )
                    out.write(Json.encodeToString(BackupManifest.serializer(), changed).toByteArray(Charsets.UTF_8))
                } else {
                    source.getInputStream(entry).use { it.copyTo(out) }
                }
                out.closeEntry()
            }
        }
    }
    return target
}
