package network.lapis.cloud.server.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import network.lapis.cloud.server.backup.OrganizationSchemaCatalog.TableMetadata
import network.lapis.cloud.server.db.relaxSessionTimeouts
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.BackupOperationStatus
import network.lapis.cloud.shared.domain.BackupOperationType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.sql.Connection
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** JDBC `Statement.setFetchSize` hint -- see class KDoc "streaming" note for the load-bearing property this actually rests on. */
private const val JDBC_FETCH_SIZE = 500

/**
 * Tables whose rows also trigger a filesystem blob copy -- see class KDoc. Welle V1.4.11: a
 * second table, `travel_expense_receipt`, joins `document_version` here -- both happen to use the
 * same column name `storage_key` (see [STORAGE_KEY_COLUMN]), so only the table SET needed to
 * generalize, not the column lookup itself.
 */
private val BLOB_TABLES: Set<String> =
    setOf(
        "document_version",
        "travel_expense_receipt",
        "travel_expense_attachment",
        "travel_expense_document",
        "mailing_message_attachment",
        "direct_message_attachment",
        "motion_attachment",
        "agenda_item_attachment",
    )
private const val STORAGE_KEY_COLUMN = "storage_key"

/**
 * Full-organization, structured, streamed export -- the Sezessionsrecht data-portability mechanism
 * (see `CLAUDE.md`/roadmap "Backup-, Restore- und Datenexport-Garantie"). Produces one ZIP bundle:
 * `manifest.json` (written LAST, see KDoc below) + `data/<table>.jsonl` (one line per row, one
 * entry per table [OrganizationSchemaCatalog.exportableTables] returns) + `blobs/<storageKey>`
 * (the `document_version` rows' file bytes, copied verbatim from [documentStorageRoot]).
 *
 * **Scope, deliberately**: every table in the live schema except `flyway_schema_history` (see
 * [OrganizationSchemaCatalog.EXCLUDED_TABLES]) -- including `account.password_hash`/`oidc_subject`
 * and `dsgvo_audit_log`, unlike the per-member DSGVO export
 * (`network.lapis.cloud.server.dsgvo.PersonalDataRegistry`), which is scoped to one data subject's
 * *personal* data and deliberately never touches `dsgvo_audit_log`. **Review-Pflicht**: this makes
 * the resulting bundle as sensitive as a full database dump -- handle/store it accordingly. This
 * wave's security boundary is HTTPS transport (see `registerBackupRoutes`) + ADMIN-only access;
 * there is deliberately no at-rest encryption of the bundle file itself here, left to the operator
 * or a later wave, not silently assumed.
 *
 * **V0.8.1 addition**: the bundle now also carries `federation_actor_key.private_key_pem` -- this
 * server's own ActivityPub Actor private key, deliberately INCLUDED (not added to
 * [OrganizationSchemaCatalog.EXCLUDED_TABLES]), same sensitivity tier as `account.password_hash`
 * above. This restore mechanism exists for genuine organization secession/migration to a new
 * server (see class KDoc "Sezessionsrecht"), and a migrating organization should keep its
 * federation identity -- same actor URI, same keypair, same established relationships -- exactly
 * as it keeps its ledger/governance history.
 *
 * **Streaming / DoS**: no table's rows and no table's full JSONL text are ever collected into a
 * `List`/`String` in memory -- each row is read from the JDBC [java.sql.ResultSet], immediately
 * JSON-encoded, and immediately written to the ZIP output stream, one row at a time. [JDBC_FETCH_SIZE]
 * is a best-effort hint to the driver (H2's default driver may buffer regardless; a real Postgres
 * deployment honours it more meaningfully) -- but the load-bearing property that actually bounds
 * JVM heap regardless of driver-level buffering is this row-at-a-time processing loop itself, not
 * the fetch-size hint.
 *
 * **Consistency model (V1.9.395)**: the catalogue and every table are read in ONE `REPEATABLE READ`, read-only transaction, so the
 * bundle is one snapshot of the database: no row without its parent, the audit chain state matching the audit log. On PostgreSQL a
 * read-only transaction at this level never fails with a serialization error. The price: one pool connection stays pinned and the
 * vacuum horizon is held back for as long as the client takes to download. The blob and asset files are copied after the transaction
 * ended (a file deleted since the snapshot is skipped). H2 (tests) does not guarantee a cross-table snapshot at this level.
 *
 * **Manifest ordering**: `manifest.json` is written LAST, once every table's true row count and
 * content checksum is known (never a pre-computed estimate) -- see [OrganizationRestoreService]
 * KDoc for why restore reads it first anyway (via random ZIP access on the already-complete file).
 *
 * [database] is an explicit constructor parameter, not the ambient `DatabaseConfig.connect()`
 * default -- this is what lets [OrganizationBackupRoundTripTest] (test-only) run two independently
 * migrated databases in one JVM, and keeps the door open for a future live instance-to-instance
 * migration mode without an intermediate file.
 */
class OrganizationExportService(
    private val database: Database,
    private val documentStorageRoot: File,
    private val assetRoots: BackupAssetRoots = BackupAssetRoots.under(documentStorageRoot),
    /** V1.9.388: the key that seals the private texts; `null` makes the bundle an [PrivateContentMode.OMITTED] one. */
    private val contentKeys: BackupContentKeys? = null,
    /** Explicit omission although a key exists is not offered; `OMITTED` is what a keyless instance writes. */
    private val privateContent: PrivateContentMode = if (contentKeys != null) PrivateContentMode.ENCRYPTED else PrivateContentMode.OMITTED,
    /** Test hook, called inside the snapshot transaction after each table's ZIP entry is closed. */
    internal val afterTableWritten: (tableName: String) -> Unit = {},
) {
    init {
        require(privateContent == PrivateContentMode.OMITTED || contentKeys != null) { "An ENCRYPTED backup needs a content key" }
    }

    companion object {
        /**
         * The bundle format this service writes. Format 2 (V1.9.65) adds the `assets/` entries (chapter crests, event and article
         * covers); format 1 bundles carry none and are still accepted by [OrganizationRestoreService] ([SUPPORTED_FORMAT_VERSIONS]).
         */
        const val FORMAT_VERSION = 3

        /** Bundle formats [OrganizationRestoreService] accepts -- bump [FORMAT_VERSION] on an incompatible shape change, extend this on a compatible one. */
        val SUPPORTED_FORMAT_VERSIONS: Set<Int> = setOf(1, 2, 3)
    }

    /**
     * Streams the full-organization ZIP bundle directly into [sink] -- never materializes the whole
     * bundle in memory (see class KDoc). Writes exactly one
     * `network.lapis.cloud.server.db.generated.BackupOperationLogTable` row (SUCCEEDED/FAILED) in
     * its own short transaction after the stream completes or fails, regardless of outcome.
     */
    fun streamExport(
        actor: CurrentMember,
        sink: OutputStream,
    ) {
        val startedAt = nowLocalDateTime()
        var status = BackupOperationStatus.FAILED
        var errorMessage: String? = null
        var tableCount = 0
        var totalRowCount = 0L
        var blobCount = 0
        var blobBytesTotal = 0L
        var assetCount = 0
        var assetBytesTotal = 0L
        var sealedBlobCount = 0
        val countingSink = CountingOutputStream(sink)
        try {
            ZipOutputStream(countingSink).use { zip ->
                val tableEntries = mutableListOf<TableManifestEntry>()
                val blobStorageKeys = mutableListOf<String>()
                val sealedBlobKeys = mutableSetOf<String>()
                val assetIds = BACKUP_ASSET_KINDS.associateWith { mutableSetOf<String>() }

                val schemaChecksum =
                    transaction(db = database, transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
                        // V1.9.55: NEVER retry this block. Exposed would re-run it on any SQLException and append the rows a second time
                        // to the ZIP (corrupt backup, wrong digest). The cursors stream into the HTTP sink, so a slow client leaves gaps
                        // with the transaction idle: lift statement and idle-in-transaction timeouts for THIS transaction only
                        // (SET LOCAL, pool-safe). lock_timeout stays.
                        maxAttempts = 1
                        relaxSessionTimeouts(statementTimeoutMs = 0, idleInTransactionTimeoutMs = 0)
                        // The first real statement: the snapshot of catalogue and tables starts here.
                        val tables = OrganizationSchemaCatalog.exportableTables(this)
                        tableCount = tables.size
                        for (table in tables) {
                            val (rowCount, contentSha256) =
                                streamTable(
                                    tx = this,
                                    zip = zip,
                                    table = table,
                                    blobStorageKeys = blobStorageKeys,
                                    sealedBlobKeys = sealedBlobKeys,
                                    assetIds = assetIds,
                                )
                            totalRowCount += rowCount
                            tableEntries +=
                                TableManifestEntry(
                                    tableName = table.tableName,
                                    columns = table.columns.map { it.name },
                                    rowCount = rowCount,
                                    contentSha256 = contentSha256,
                                )
                            afterTableWritten(table.tableName)
                        }
                        OrganizationSchemaCatalog.schemaChecksum(tables)
                    }

                blobStorageKeys.forEach { storageKey ->
                    val file = resolveBlobFile(storageKey)
                    if (file != null && file.isFile) {
                        if (storageKey in sealedBlobKeys) {
                            // V1.9.388: a direct-message attachment never leaves the instance in plain form.
                            val sealed =
                                contentKeys!!.currentBox().sealBytes(
                                    plaintext = file.readBytes(),
                                    aad = BackupPrivateContent.blobAad(storageKey),
                                )
                            zip.putNextEntry(ZipEntry(SEALED_BLOB_ENTRY_PREFIX + storageKey))
                            zip.write(sealed)
                            zip.closeEntry()
                            sealedBlobCount++
                        } else {
                            zip.putNextEntry(ZipEntry(BLOB_ENTRY_PREFIX + storageKey))
                            file.inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                            blobCount++
                            blobBytesTotal += file.length()
                        }
                    }
                    // else: a document_version row references a file that is not present on this
                    // server's storageRoot (e.g. dev/demo data seeded without ever uploading real
                    // bytes) -- skipped rather than failing the whole export; the row's metadata is
                    // still exported faithfully via the document_version table entry itself.
                }

                assetIds.forEach { (kind, ids) ->
                    ids.sorted().forEach { id ->
                        val file = resolveAssetFile(kind = kind, id = id) ?: return@forEach
                        zip.putNextEntry(ZipEntry(ASSET_ENTRY_PREFIX + kind.folder + "/" + file.name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                        assetCount++
                        assetBytesTotal += file.length()
                    }
                }

                val manifest =
                    BackupManifest(
                        formatVersion = FORMAT_VERSION,
                        generatedAt = startedAt.toString(),
                        generatedByMemberId = actor.memberId.toString(),
                        schemaChecksum = schemaChecksum,
                        tables = tableEntries,
                        blobCount = blobCount,
                        blobBytesTotal = blobBytesTotal,
                        assetCount = assetCount,
                        assetBytesTotal = assetBytesTotal,
                        privateContent = privateContent.name,
                        contentKeyId = if (privateContent == PrivateContentMode.ENCRYPTED) contentKeys!!.currentKeyId else null,
                        sealedColumns =
                            if (privateContent ==
                                PrivateContentMode.ENCRYPTED
                            ) {
                                BackupPrivateContent.SEALED_COLUMNS
                            } else {
                                emptyMap()
                            },
                        sealedBlobCount = sealedBlobCount,
                    )
                zip.putNextEntry(ZipEntry(MANIFEST_ENTRY_NAME))
                zip.write(Json.encodeToString(BackupManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            status = BackupOperationStatus.SUCCEEDED
        } catch (e: Exception) {
            errorMessage = e.message ?: e::class.simpleName
            throw e
        } finally {
            try {
                recordBackupOperation(
                    database = database,
                    type = BackupOperationType.EXPORT,
                    status = status,
                    actor = actor,
                    startedAt = startedAt,
                    finishedAt = nowLocalDateTime(),
                    bundleFormatVersion = FORMAT_VERSION,
                    tableCount = tableCount,
                    totalRowCount = totalRowCount,
                    blobCount = blobCount + assetCount,
                    blobBytesTotal = blobBytesTotal + assetBytesTotal,
                    bundleSizeBytes = countingSink.count,
                    errorMessage = errorMessage,
                )
            } catch (bookkeepingFailure: Exception) {
                // Same defensive guard as OrganizationRestoreService.restore's finally block --
                // never let a secondary failure to write the bookkeeping row itself mask a primary
                // export failure already propagating.
                if (errorMessage == null) throw bookkeepingFailure
            }
        }
    }

    /** Streams one table's rows as a `data/<table>.jsonl` ZIP entry; returns (rowCount, contentSha256 over the exact bytes written). */
    private fun streamTable(
        tx: JdbcTransaction,
        zip: ZipOutputStream,
        table: TableMetadata,
        blobStorageKeys: MutableList<String>,
        sealedBlobKeys: MutableSet<String>,
        assetIds: Map<BackupAssetKind, MutableSet<String>>,
    ): Pair<Long, String> {
        val assetKinds = BACKUP_ASSET_KINDS.filter { it.tableName == table.tableName }
        val redactions = OrganizationSchemaCatalog.REDACTED_COLUMNS[table.tableName]
        val digest = MessageDigest.getInstance("SHA-256")
        var rowCount = 0L
        zip.putNextEntry(ZipEntry(DATA_ENTRY_PREFIX + table.tableName + ".jsonl"))
        val connection = tx.rawConnection()
        connection.prepareStatement(selectAllSql(table)).use { statement ->
            statement.fetchSize = JDBC_FETCH_SIZE
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    val readRaw = JdbcRowCodec.rowToJson(rs = rs, columns = table.columns)
                    // V1.9.388: private texts are sealed (ENCRYPTED) or replaced/dropped (OMITTED) before anything else sees the row.
                    val read =
                        if (privateContent == PrivateContentMode.OMITTED) {
                            BackupPrivateContent.omit(table = table.tableName, row = readRaw) ?: continue
                        } else {
                            BackupPrivateContent.seal(
                                table = table.tableName,
                                primaryKeyColumns = table.primaryKeyColumns,
                                row = readRaw,
                                box = contentKeys!!.currentBox(),
                            )
                        }
                    // V1.9.274: key material never leaves the instance -- see OrganizationSchemaCatalog.REDACTED_COLUMNS.
                    val row =
                        if (redactions == null) {
                            read
                        } else {
                            JsonObject(read.mapValues { (name, value) -> redactions[name]?.replacement ?: value })
                        }
                    if (table.tableName in BLOB_TABLES) {
                        (row[STORAGE_KEY_COLUMN] as? JsonPrimitive)?.contentOrNull?.let {
                            blobStorageKeys += it
                            if (table.tableName in BackupPrivateContent.SEALED_BLOB_TABLES) sealedBlobKeys += it
                        }
                    }
                    for (kind in assetKinds) {
                        (row[kind.idColumn] as? JsonPrimitive)?.contentOrNull?.let { assetIds.getValue(kind) += it }
                    }
                    val line = Json.encodeToString(JsonObject.serializer(), row)
                    val bytes = line.toByteArray(Charsets.UTF_8)
                    zip.write(bytes)
                    zip.write(NEWLINE)
                    digest.update(bytes)
                    digest.update(NEWLINE)
                    rowCount++
                }
            }
        }
        zip.closeEntry()
        return rowCount to digest.digest().toHexLower()
    }

    private fun selectAllSql(table: TableMetadata): String {
        // Table/column names come exclusively from information_schema enumeration
        // (OrganizationSchemaCatalog), never from user input -- no injection surface -- quoting is
        // defensive hygiene, not a security boundary being relied upon here.
        val columns = table.columns.joinToString(", ") { "\"${it.name}\"" }
        val orderBy = table.primaryKeyColumns.joinToString(", ") { "\"$it\"" }
        return "SELECT $columns FROM \"${table.tableName}\" ORDER BY $orderBy"
    }

    /**
     * The file of asset [id] under the family's storage root: the id must be a canonical UUID (it comes from a database column, but a
     * hand-edited row must not become a path), the name is `<id>.<ext>` with a fixed extension, and the file must be a direct child of the root.
     */
    private fun resolveAssetFile(
        kind: BackupAssetKind,
        id: String,
    ): File? {
        val uuid = runCatching { java.util.UUID.fromString(id) }.getOrNull()?.toString() ?: return null
        val root = assetRoots.rootFor(kind).canonicalFile
        for (extension in kind.extensions) {
            val candidate = File(root, "$uuid.$extension").canonicalFile
            if (candidate.parentFile == root && candidate.isFile) return candidate
        }
        return null
    }

    /** Zip-Slip-safe resolution of a `document_version.storage_key` value against [documentStorageRoot] -- storageKey values here are always server-generated (see `registerDocumentRoutes` KDoc), but this guard is defense in depth against a hand-edited/corrupted row. */
    private fun resolveBlobFile(storageKey: String): File? {
        if (storageKey.isBlank() || File(storageKey).isAbsolute) return null
        val candidate = documentStorageRoot.resolve(storageKey).canonicalFile
        val root = documentStorageRoot.canonicalFile
        return if (candidate == root || candidate.path.startsWith(root.path + File.separatorChar)) candidate else null
    }
}

private val NEWLINE = "\n".toByteArray(Charsets.UTF_8)

/** Counts every byte written to [delegate] without buffering any of it -- used to report `bundleSizeBytes` without a second pass over the data. */
private class CountingOutputStream(
    private val delegate: OutputStream,
) : OutputStream() {
    var count: Long = 0
        private set

    override fun write(b: Int) {
        delegate.write(b)
        count++
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        delegate.write(b, off, len)
        count += len
    }

    override fun flush() = delegate.flush()

    override fun close() = delegate.close()
}
