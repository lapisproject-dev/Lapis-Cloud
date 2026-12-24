package network.lapis.cloud.server.backup

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DatabaseMetaData

/** Thrown when the live schema itself is not shaped the way [OrganizationSchemaCatalog] requires to do its job safely. */
class SchemaIntegrityException(
    message: String,
) : RuntimeException(message)

/**
 * Structural, `information_schema`/`DatabaseMetaData`-driven discovery of "every table that holds
 * organizational data" -- the mechanism [OrganizationExportService]/[OrganizationRestoreService]
 * rely on so that "every table is in scope" is a guarantee of the schema itself, not a
 * hand-maintained Kotlin list someone has to remember to update (see
 * `network.lapis.cloud.server.dsgvo.PersonalDataCoverageTest`'s own `information_schema` walk,
 * which this generalizes from "every table with a FK to member" to "every table, period").
 *
 * `public` is used as the fixed schema filter throughout -- both this codebase's H2 test/dev
 * database (`MODE=PostgreSQL`, see `DatabaseConfig`) and a real Postgres deployment default to the
 * lowercase `public` schema; verified empirically against H2 2.4 (see V0.5.4 implementation notes).
 */
object OrganizationSchemaCatalog {
    /**
     * The one documented, non-organizational exclusion. Nothing else is excluded for
     * PII-sensitivity reasons (unlike the DSGVO per-member export) -- see
     * [OrganizationExportService] KDoc's scope-decision note: this is an ADMIN-only, whole-
     * organization operational backup, not a data-subject-rights export.
     */
    val EXCLUDED_TABLES: Map<String, String> =
        mapOf(
            // V1.9.380: the five group chat tables (chat_group, chat_group_member, chat_group_invitation, chat_group_message, chat_group_report) are
            // deliberately NOT listed here: like direct_message they are organizational data and part of the backup (no BLOB tables, no secrets).
            // V1.9.387: meeting_preparation_note is deliberately NOT listed here either (an explicit decision of the owner: the notes of the chair and the
            // minute taker must survive a restore). Consequence, documented in docs/architecture/governance-committees.adoc and the CHANGELOG: whoever
            // can create and read the ADMIN-only backup file can read the note texts from it, although no screen and no RPC shows them to an
            // administrator. The alternative would be to exclude the table like member_photo (the notes would then be lost on a restore).
            "push_device" to
                "Sealed push endpoints/tokens are credentials bound to this instance's key and to a login session; devices register again.",
            "push_outbox" to "Transient delivery queue (like mail_outbox): replaying old notifications after a restore would be wrong.",
            "flyway_schema_history" to "Flyway migration bookkeeping, not organizational data.",
            "lupabb_sync_config" to
                "Welle V1.9.226. The sealed LupaBB API credentials plus the run guard of the sync. " +
                "The ciphertext is bound to THIS instance's " +
                "LAPIS_SECRET_ENCRYPTION_KEY (a restore elsewhere could not open it) and a credential does not belong in a backup file; " +
                "after a restore the ADMIN enters the credentials again. The run log (lupabb_sync_run), the profile side table and the " +
                "erasure suppression list ARE backed up (the suppression list must survive a restore, see docs/features/lupabb-sync.adoc).",
            "conference_background_image" to
                "Welle V1.9.4. Private, non-organizational data (a member's own uploaded video-" +
                "conference background photo) -- the ADMIN-only whole-organization backup must " +
                "not become a way to read a member's private photos (see " +
                "docs/architecture/video-background-effects.adoc § \"Custom backgrounds\", " +
                "\"Backup exclusion\"). Deliberately also NOT in OrganizationExportService." +
                "BLOB_TABLES -- restoring only the metadata row without the file bytes would " +
                "leave a row with no file behind it, which would still count against " +
                "ConferenceBackgroundRules.MAX_PER_MEMBER and whose thumbnail would 404 forever.",
            "member_photo" to
                "Welle V1.9.19. Private-by-default profile photo plus its public-token/consent state -- " +
                "the ADMIN-only whole-organization backup must not become a way to read a member's " +
                "PRIVATE photo, and a public token is a bearer secret that must not sit in a backup. " +
                "Deliberately also NOT in OrganizationExportService.BLOB_TABLES -- the metadata row " +
                "without the file would restore a row with nothing behind it. Restore targets an empty " +
                "database, so the table simply stays empty and members upload their photo again (see " +
                "docs/architecture/member-photo.adoc, \"Backup exclusion\").",
            "member_public_bio" to
                "Welle V1.9.20. A member's self-written short introduction plus its consent state -- " +
                "PRIVATE until the member publishes it, so the ADMIN-only whole-organization backup " +
                "must not become a way to read an unpublished self-description. Restore targets an " +
                "empty database, so the table simply stays empty and members write the text again " +
                "(see docs/architecture/public-profiles.adoc, \"Backup\").",
            "carpool_message" to
                "Welle V1.9.139. The private ride messages between a driver and ONE confirmed passenger: short-lived (deleted when the " +
                "participation leaves CONFIRMED, with the posting, by the GDPR erasure, and at the latest 8 days after the trip) and " +
                "deletion is promised to both people -- a restore must not bring them back, and the ADMIN-only whole-organization " +
                "backup must not become a way to read them. Direct messages are permanent and therefore not comparable. Restore " +
                "targets an empty database, so the table simply stays empty (see docs/architecture/carpool.adoc, \"Ride messages\").",
            "carpool_message_thread" to
                "Welle V1.9.139. Ended/mail-throttle state of a ride message history -- same reasoning as carpool_message (a thread " +
                "without its messages is meaningless).",
            "mail_outbox" to
                "Welle V1.9.81. Transient operational state of the mail pipeline: open rows hold queued system mails sealed under THIS " +
                "instance's LAPIS_SECRET_ENCRYPTION_KEY (a restore elsewhere could not open them, and re-sending a stale security mail " +
                "after a restore would be wrong), final rows hold nothing but a purpose and a status. Nothing organizational, and the " +
                "whole-organization backup must not carry other people's queued mail (see " +
                "docs/architecture/mail-delivery-budget-and-outbox.adoc).",
            "mail_send_slot" to
                "Welle V1.9.81. The sliding one-hour window of the hourly send budget -- runtime state of the mailbox, meaningless on " +
                "another server and expired within two hours anyway.",
            "mail_budget_lock" to
                "Welle V1.9.81. Singleton row (id = 1, seeded by V80) that serialises slot reservation and holds the global bulk " +
                "pause -- runtime state, not organizational data. Excluded so a restore target keeps its own seeded row and still " +
                "counts as empty.",
            "conference_recording_speaker_span" to
                "Welle V1.9.115. The smoothed speaker timeline of a recording, derived from the recorded microphone audio while the raw " +
                "files exist: personal-derived, short-lived (deleted together with the raw files), referencing only a track row -- no " +
                "name. Not organizational data and meaningless without those raw files, so the whole-organization backup must not carry " +
                "it (see docs/architecture/conference-recording.adoc, \"Privacy: speaker timeline\"). Restore targets an empty database.",
            "member_finder_consent_event" to
                "Welle V1.9.144. The consent proof of the optional member finder. Party membership is a special " +
                "category of data (Art. 9 GDPR): " +
                "whoever is interested in finding other members is itself sensitive, so the ADMIN-only " +
                "whole-organization backup must not become a way " +
                "to read it. Restore targets an empty database, so the table stays empty and every member consents " +
                "again -- the safe direction. " +
                "Consequence: the consent proofs are gone after a restore (see docs/architecture/member-finder.adoc, \"Backup\").",
            "member_finder_request" to
                "Welle V1.9.144. Requests between two members of the finder (who asked whom, with an optional note) " +
                "-- the same Art. 9 reasoning as " +
                "member_finder_consent_event; short-lived (30 days open, 7 days after a decision) and a restore must not bring them back.",
            "member_finder_block" to
                "Welle V1.9.144. Blocks a member set in the finder -- names two members and is private to the blocker; same reasoning as " +
                "member_finder_consent_event.",
            "member_finder_region_band" to
                "Welle V1.9.144. The daily aggregate (region key + coarse band) of the finder. It names no member, " +
                "but it is derived from the excluded " +
                "consent events, so it is meaningless without them and is recomputed by the poller.",
            "content_translation" to
                "Welle V1.9.342. Cache of machine translations of public content, refilled on demand by the TranslationService. " +
                "A restore would bring back translations whose consent (event.translation_consent, which IS backed up) may have been " +
                "revoked meanwhile; they are regenerated by the next request. Same stance as partner_event " +
                "(see docs/architecture/translation.adoc). Since V1.9.347 (T6) it also holds the translations of carpool notes " +
                "(carpool_posting.translation_consent IS backed up, the instance switches are forced off on restore). " +
                "Since V1.9.351 (T5c) it also holds translations of partner auction hint titles (type PARTNER_AUCTION; their hints are not backed up either).",
            "partner_event" to
                "Welle V1.9.244. Cache of the public events of the partner servers, refilled hourly by the PartnerFeedPoller. " +
                "Restoring stale foreign data would show outdated events; partner_server and partner_blocklist ARE backed up " +
                "(see docs/features/partner-servers.adoc).",
            "carpool_received_hint" to
                "Welle V1.9.314. Cache of the carpool hints received from partner servers (date, two postcode " +
                "digits, a foreign pseudonym; " +
                "no member, no trip). A refilled cache of foreign data that lives until the day of departure; " +
                "restoring stale hints would " +
                "hand out hints whose owners may have withdrawn them meanwhile. After a restore the copies are pulled again " +
                "(see docs/architecture/carpool-federation.adoc).",
            "carpool_received_tombstone" to
                "Welle V1.9.314. Local blocks against re-importing a withdrawn foreign hint (pseudonym and origin " +
                "host, until two days after the departure). " +
                "Meaningless without the excluded carpool_received_hint rows and never to be brought back by a restore.",
            "auction_teaser_snapshot" to
                "Welle V1.9.322. What THIS server last told its partners about a shared auction (revision, throttled " +
                "price). A restore resets the exchange (every consent off), so an old snapshot would only carry a stale revision; " +
                "the revision is epoch-based and stays monotonic without it (see docs/architecture/auction-federation.adoc).",
            "auction_received_hint" to
                "Welle V1.9.322. Cache of the auction hints received from partner servers (title, price, end, a foreign " +
                "pseudonym; no member, no bid, no payment). A refilled cache of foreign data that lives until the auction " +
                "ends; restoring stale hints would show auctions their owners may have withdrawn meanwhile. " +
                "After a restore the copies are pulled again. Since V1.9.351 the copy also carries the effective " +
                "translation consent of the origin; it is rebuilt by the next pull, and its PARTNER_AUCTION translations are excluded with content_translation.",
            "auction_received_tombstone" to
                "Welle V1.9.322. Local blocks against re-importing a withdrawn or administrator-hidden foreign hint " +
                "(pseudonym and origin host). " +
                "Meaningless without the excluded auction_received_hint rows and never to be brought back by a restore.",
            "activism_signal" to
                "Welle V1.9.246. A bare \"I would take part\" of a member for an action: political and therefore Art. 9 DSGVO relevant, " +
                "and only ever shown as an aggregate (>= 5). The ADMIN-only whole-organization backup must not become a way to read who " +
                "signalled; after a restore the counter starts at zero and members signal again. Same precedent as member_finder " +
                "(see docs/features/activism.adoc).",
            "partner_discovered_server" to
                "Welle V1.9.245. Servers reached THROUGH the direct partners (hop >= 2) -- a pure cache of foreign data that the " +
                "PartnerFeedPoller rediscovers within a few runs from the backed-up partner_server rows. Restoring stale foreign " +
                "hosts would only make the first run fetch outdated paths (see docs/features/partner-servers.adoc).",
        )

    /** A column that stays in the exported table shape, but whose VALUE is replaced in the backup ([replacement]) -- [reason] documents why. */
    data class Redaction(
        val replacement: JsonElement,
        val reason: String,
    )

    /**
     * V1.9.274 -- columns whose value never leaves the instance in a backup. The column set of the table stays unchanged (the restore binds the
     * same columns), only the exported value is the [Redaction.replacement]. Used for stream key material: the ciphertexts are bound to THIS
     * instance's `LAPIS_SECRET_ENCRYPTION_KEY` (a restore elsewhere could not open them anyway, same reasoning as `lupabb_sync_config`), and a key
     * does not belong in a backup file. After a restore the ADMIN enters the persistent stream keys again; the start refuses a destination
     * without a key (`ConferenceStreamStoredKeyMissingException`).
     *
     * `BackupSecretColumnTripwireTest` fails for any new column named `*_ciphertext`, `*_sealed` or `*_fingerprint` that is neither listed here
     * nor in its documented allow list.
     */
    val REDACTED_COLUMNS: Map<String, Map<String, Redaction>> =
        mapOf(
            "conference_stream_target" to
                mapOf(
                    "broadcast_key_ciphertext" to
                        Redaction(
                            replacement = JsonNull,
                            reason =
                                "V1.9.274. The key of ONE broadcast: short-lived by design (deleted when the stream ends), never in a backup.",
                        ),
                    "url_fingerprint" to
                        Redaction(
                            replacement = JsonPrimitive("{redacted}"),
                            reason =
                                "V1.9.274. Holds up to 3+3 plaintext characters of the stream key (LiveKit's own redaction format, " +
                                    "needed to match the egress results). NOT NULL, hence a placeholder; a restored stream is never " +
                                    "live, the value is recomputed at the next start.",
                        ),
                ),
            "conference_stream_destination" to
                mapOf(
                    "stream_key_ciphertext" to
                        Redaction(
                            replacement = JsonNull,
                            reason = "V1.9.274. Sealed with this instance's key; a persistent stream key is entered again after a restore.",
                        ),
                    "stream_key_set_at" to
                        Redaction(
                            replacement = JsonNull,
                            reason = "V1.9.274. Goes with stream_key_ciphertext: 'no key stored' after a restore.",
                        ),
                ),
        )

    data class ColumnMetadata(
        val name: String,
        val jdbcType: Int,
        val typeName: String,
        val nullable: Boolean,
        val ordinal: Int,
    )

    data class TableMetadata(
        val tableName: String,
        val columns: List<ColumnMetadata>,
        val primaryKeyColumns: List<String>,
        /** Tables this table has a real FK to (within the exportable set) -- drives [restoreOrder]. */
        val dependsOnTables: Set<String>,
    )

    /**
     * Every exportable table (see [EXCLUDED_TABLES]), each with its full column shape, primary key,
     * and FK dependency edges -- discovered fresh on every call via [tx]'s live JDBC connection,
     * never cached. Must run inside an open `transaction {}`/`transaction(database) {}` block.
     */
    fun exportableTables(tx: JdbcTransaction): List<TableMetadata> {
        val connection = tx.rawConnection()
        val tableNames = allBaseTableNames(connection).filterNot { it in EXCLUDED_TABLES }.toSet()
        return tableNames.sorted().map { tableName ->
            tableMetadataOf(connection = connection, tableName = tableName, exportableTableNames = tableNames)
        }
    }

    private fun allBaseTableNames(connection: Connection): List<String> {
        val names = mutableListOf<String>()
        connection.createStatement().use { statement ->
            statement
                .executeQuery(
                    """
                    SELECT table_name FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                    """.trimIndent(),
                ).use { rs ->
                    while (rs.next()) names += rs.getString(1)
                }
        }
        return names
    }

    private fun tableMetadataOf(
        connection: Connection,
        tableName: String,
        exportableTableNames: Set<String>,
    ): TableMetadata {
        val columns = mutableListOf<ColumnMetadata>()
        connection.metaData.getColumns(null, "public", tableName, null).use { rs ->
            while (rs.next()) {
                columns +=
                    ColumnMetadata(
                        name = rs.getString("COLUMN_NAME"),
                        jdbcType = rs.getInt("DATA_TYPE"),
                        typeName = rs.getString("TYPE_NAME"),
                        nullable = rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable,
                        ordinal = rs.getInt("ORDINAL_POSITION"),
                    )
            }
        }
        columns.sortBy { it.ordinal }

        val primaryKeyColumns = mutableListOf<Pair<Int, String>>()
        connection.metaData.getPrimaryKeys(null, "public", tableName).use { rs ->
            while (rs.next()) {
                primaryKeyColumns += rs.getInt("KEY_SEQ") to rs.getString("COLUMN_NAME")
            }
        }
        if (primaryKeyColumns.isEmpty()) {
            throw SchemaIntegrityException(
                "Table '$tableName' has no primary key -- the generic upsert-based restore path cannot " +
                    "identify rows to update without one",
            )
        }

        val dependsOn = mutableSetOf<String>()
        connection.metaData.getImportedKeys(null, "public", tableName).use { rs ->
            while (rs.next()) {
                val referencedTable = rs.getString("PKTABLE_NAME")
                if (referencedTable != tableName && referencedTable in exportableTableNames) {
                    dependsOn += referencedTable
                }
            }
        }

        return TableMetadata(
            tableName = tableName,
            columns = columns,
            primaryKeyColumns = primaryKeyColumns.sortedBy { it.first }.map { it.second },
            dependsOnTables = dependsOn,
        )
    }

    /**
     * Topological (FK-dependency, parents-before-children) order over [tables] -- Kahn's algorithm,
     * deterministic (ties broken alphabetically by table name) so the resulting order is stable
     * across runs and easy to assert against in tests. Throws [SchemaIntegrityException] on an
     * (unexpected, currently never-occurring in this schema) FK dependency cycle rather than
     * silently producing a partial/wrong order.
     */
    fun restoreOrder(tables: List<TableMetadata>): List<TableMetadata> {
        val byName = tables.associateBy { it.tableName }
        val remainingDeps =
            tables.associate { table -> table.tableName to table.dependsOnTables.filterTo(mutableSetOf()) { it in byName } }.toMutableMap()

        val result = mutableListOf<TableMetadata>()
        val emitted = mutableSetOf<String>()
        var ready =
            remainingDeps
                .filterValues { it.isEmpty() }
                .keys
                .sorted()
                .toMutableList()

        while (ready.isNotEmpty()) {
            val name = ready.removeAt(0)
            if (name in emitted) continue
            emitted += name
            result += byName.getValue(name)

            val newlyReady = mutableListOf<String>()
            for ((tableName, deps) in remainingDeps) {
                if (tableName !in emitted && name in deps) {
                    deps.remove(name)
                    if (deps.isEmpty()) newlyReady += tableName
                }
            }
            ready = (ready + newlyReady).distinct().sorted().toMutableList()
        }

        if (result.size != tables.size) {
            val stuck = tables.map { it.tableName }.toSet() - emitted
            throw SchemaIntegrityException("Foreign-key dependency cycle detected among tables: ${stuck.sorted()}")
        }
        return result
    }

    /**
     * Stable SHA-256 fingerprint over every exportable table's shape (name, and per-column
     * name/type/nullability, both sorted for determinism) -- this is
     * [network.lapis.cloud.server.backup.BackupManifest.schemaChecksum], compared before
     * [OrganizationRestoreService] writes a single row, so a bundle produced against a different
     * schema version is rejected with a clear error rather than partially/incorrectly applied.
     */
    fun schemaChecksum(tables: List<TableMetadata>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        tables.sortedBy { it.tableName }.forEach { table ->
            digest.update(table.tableName.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            table.columns.sortedBy { it.name }.forEach { column ->
                digest.update(column.name.toByteArray(Charsets.UTF_8))
                digest.update(column.typeName.uppercase().toByteArray(Charsets.UTF_8))
                digest.update((if (column.nullable) 1 else 0).toByte())
            }
            digest.update(1.toByte())
        }
        return digest.digest().toHexLower()
    }
}
