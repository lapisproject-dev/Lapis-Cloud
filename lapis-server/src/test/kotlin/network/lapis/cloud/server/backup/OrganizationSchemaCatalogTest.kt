package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.DatabaseConfig
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Independently re-derives "every real table in the live schema" via its own separate
 * `information_schema` query (not by calling [OrganizationSchemaCatalog]'s own helper twice) so a
 * bug inside the catalog itself -- not just a hand-maintained-list drift -- would be caught. This is
 * the "hard completeness" check the V0.5.4 security-loop review explicitly asked for: "every table
 * with organizational data is genuinely in scope, not merely presumed to be".
 */
class OrganizationSchemaCatalogTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }

        test("exportableTables() returns every real base table in the public schema minus exactly the documented exclusions") {
            val (actual, expected) =
                transaction {
                    val actualNames = OrganizationSchemaCatalog.exportableTables(this).map { it.tableName }.toSet()
                    val expectedNames = independentlyQueryBaseTableNames(this) - OrganizationSchemaCatalog.EXCLUDED_TABLES.keys
                    actualNames to expectedNames
                }
            actual shouldContainExactlyInAnyOrder expected
        }

        test(
            "flyway_schema_history, conference_background_image (Welle V1.9.4), member_photo (Welle V1.9.19) and " +
                "member_public_bio (Welle V1.9.20) -- private per-member content, see that object's own KDoc -- are the " +
                "only documented exclusions, and all are genuinely absent from the result",
        ) {
            OrganizationSchemaCatalog.EXCLUDED_TABLES.keys shouldBe
                setOf(
                    "flyway_schema_history",
                    "conference_background_image",
                    "member_photo",
                    "member_public_bio",
                    // Welle V1.9.81 -- transient operational state of the mail pipeline
                    "mail_outbox",
                    "mail_send_slot",
                    "mail_budget_lock",
                    // V1.9.379 -- sealed device tokens (credentials of this instance) and the transient delivery queue
                    "push_device",
                    "push_outbox",
                    // Welle V1.9.115 -- the smoothed speaker timeline of a recording (derived from audio, deleted with the raw files)
                    "conference_recording_speaker_span",
                    // Welle V1.9.139 -- the short-lived private ride messages and their thread state
                    "carpool_message",
                    "carpool_message_thread",
                    // Welle V1.9.144 -- the member finder (Art. 9 data): consent proofs, requests, blocks and the derived daily bands
                    "member_finder_consent_event",
                    "member_finder_request",
                    "member_finder_block",
                    "member_finder_region_band",
                    // Welle V1.9.226 -- the sealed LupaBB credentials (bound to this instance's key) and the run guard
                    "lupabb_sync_config",
                    // Welle V1.9.244 -- the refilled cache of the partner servers' public events
                    "partner_event",
                    // Welle V1.9.245 -- the servers reached through the partners (a rediscoverable cache)
                    "partner_discovered_server",
                    // Welle V1.9.246 -- the bare "I would take part" signals of the actions (Art. 9 relevant, only ever an aggregate)
                    "activism_signal",
                    // Welle V1.9.314 -- the cache of carpool hints received from partners and its local blocks (foreign data, a refilled cache)
                    "carpool_received_hint",
                    "carpool_received_tombstone",
                    // Welle V1.9.322 -- the auction hint exchange: the last published state, the received cache and its local blocks
                    "auction_teaser_snapshot",
                    "auction_received_hint",
                    "auction_received_tombstone",
                    // Welle V1.9.342 -- the cache of machine translations of public content (refilled on demand)
                    "content_translation",
                )
            val names = transaction { OrganizationSchemaCatalog.exportableTables(this).map { it.tableName } }
            ("flyway_schema_history" in names) shouldBe false
            ("conference_background_image" in names) shouldBe false
            ("member_photo" in names) shouldBe false
            ("member_public_bio" in names) shouldBe false
            ("conference_recording_speaker_span" in names) shouldBe false
            ("content_translation" in names) shouldBe false
            listOf("carpool_message", "carpool_message_thread").forEach { ((it in names)) shouldBe false }
            listOf("mail_outbox", "mail_send_slot", "mail_budget_lock").forEach { ((it in names)) shouldBe false }
        }

        test("every returned table has at least one primary key column") {
            val tables = transaction { OrganizationSchemaCatalog.exportableTables(this) }
            tables.forEach { table ->
                (table.primaryKeyColumns.isNotEmpty()) shouldBe true
            }
        }

        test("every returned table's columns are non-empty and ordinal-sorted") {
            val tables = transaction { OrganizationSchemaCatalog.exportableTables(this) }
            tables.forEach { table ->
                (table.columns.isNotEmpty()) shouldBe true
                table.columns.map { it.ordinal } shouldBe table.columns.map { it.ordinal }.sorted()
            }
        }

        test("restoreOrder places every table after every table it depends on") {
            val tables = transaction { OrganizationSchemaCatalog.exportableTables(this) }
            val ordered = OrganizationSchemaCatalog.restoreOrder(tables)
            ordered.map { it.tableName }.toSet() shouldBe tables.map { it.tableName }.toSet()

            val position = ordered.mapIndexed { index, table -> table.tableName to index }.toMap()
            ordered.forEach { table ->
                table.dependsOnTables.forEach { dependency ->
                    (position.getValue(dependency) < position.getValue(table.tableName)) shouldBe true
                }
            }
        }

        test("restoreOrder throws SchemaIntegrityException on a synthetic FK dependency cycle") {
            val a =
                OrganizationSchemaCatalog.TableMetadata(
                    tableName = "cycle_a",
                    columns =
                        listOf(
                            OrganizationSchemaCatalog.ColumnMetadata(
                                name = "id",
                                jdbcType = 0,
                                typeName = "INTEGER",
                                nullable = false,
                                ordinal = 1,
                            ),
                        ),
                    primaryKeyColumns = listOf("id"),
                    dependsOnTables = setOf("cycle_b"),
                )
            val b =
                OrganizationSchemaCatalog.TableMetadata(
                    tableName = "cycle_b",
                    columns =
                        listOf(
                            OrganizationSchemaCatalog.ColumnMetadata(
                                name = "id",
                                jdbcType = 0,
                                typeName = "INTEGER",
                                nullable = false,
                                ordinal = 1,
                            ),
                        ),
                    primaryKeyColumns = listOf("id"),
                    dependsOnTables = setOf("cycle_a"),
                )
            try {
                OrganizationSchemaCatalog.restoreOrder(listOf(a, b))
                throw AssertionError("Expected SchemaIntegrityException for a synthetic FK cycle")
            } catch (e: SchemaIntegrityException) {
                (e.message?.contains("cycle_a") == true || e.message?.contains("cycle_b") == true) shouldBe true
            }
        }

        test("schemaChecksum is stable across repeated calls and changes when a column is added") {
            val tables = transaction { OrganizationSchemaCatalog.exportableTables(this) }
            val checksum1 = OrganizationSchemaCatalog.schemaChecksum(tables)
            val checksum2 = OrganizationSchemaCatalog.schemaChecksum(tables)
            checksum1 shouldBe checksum2

            val mutatedFirstTable =
                tables.first().let { table ->
                    table.copy(
                        columns =
                            table.columns +
                                OrganizationSchemaCatalog.ColumnMetadata(
                                    name = "synthetic_extra_column",
                                    jdbcType = 0,
                                    typeName = "INTEGER",
                                    nullable = true,
                                    ordinal = table.columns.size + 1,
                                ),
                    )
                }
            val mutatedTables = listOf(mutatedFirstTable) + tables.drop(1)
            val checksum3 = OrganizationSchemaCatalog.schemaChecksum(mutatedTables)
            (checksum3 != checksum1) shouldBe true
        }
    })

/**
 * ANSI `information_schema` walk, deliberately independent from [OrganizationSchemaCatalog]'s own
 * implementation -- mirrors `network.lapis.cloud.server.dsgvo.PersonalDataCoverageTest`'s
 * `tablesReferencingMember` idiom.
 */
private fun independentlyQueryBaseTableNames(tx: org.jetbrains.exposed.v1.jdbc.JdbcTransaction): Set<String> {
    val names = mutableSetOf<String>()
    tx.exec(
        """
        SELECT table_name FROM information_schema.tables
        WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
        """.trimIndent(),
    ) { rs ->
        while (rs.next()) names += rs.getString(1)
    }
    return names
}
