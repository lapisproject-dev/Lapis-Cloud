package network.lapis.cloud.server.db

import dev.kuml.erm.model.ErmModel
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File

/**
 * V1.9.387 (ADR-0016) -- `89-meeting-preparation-note.kuml.kts` models meeting_preparation_note like V198 creates it, and the Exposed object carries
 * the same columns, column for column (nullability against `information_schema`, foreign keys by target table).
 */
class MeetingPreparationNoteSchemaDriftTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }

        val model: ErmModel by lazy {
            KumlModelLoader.loadErmModel(
                File(KumlModelLoader.kumlSourceDir, "89-meeting-preparation-note.kuml.kts"),
            )
        }

        fun nullability(table: String): Map<String, Boolean> =
            transaction {
                val result = mutableMapOf<String, Boolean>()
                exec("SELECT column_name, is_nullable FROM information_schema.columns WHERE table_name = '$table'") { rs ->
                    while (rs.next()) result[rs.getString("column_name")] = rs.getString("is_nullable") == "YES"
                }
                result
            }

        fun foreignKeys(table: String): Map<String, String> =
            transaction {
                val result = mutableMapOf<String, String>()
                exec(
                    """
                    SELECT kcu.column_name AS fk_column, tc2.table_name AS ref_table
                    FROM information_schema.table_constraints tc
                    JOIN information_schema.key_column_usage kcu
                        ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema
                    JOIN information_schema.referential_constraints rc
                        ON tc.constraint_name = rc.constraint_name AND tc.constraint_schema = rc.constraint_schema
                    JOIN information_schema.table_constraints tc2
                        ON rc.unique_constraint_name = tc2.constraint_name AND rc.unique_constraint_schema = tc2.table_schema
                    WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_name = '$table'
                    """.trimIndent(),
                ) { rs ->
                    while (rs.next()) result[rs.getString("fk_column")] = rs.getString("ref_table")
                }
                result
            }

        fun check(
            entityName: String,
            exposed: Table,
            expectedForeignKeys: Map<String, String>,
        ) {
            val entity = model.entities.single { it.name == entityName }
            val real = nullability(entityName)
            withClue("columns of $entityName") { entity.attributes.map { it.name }.toSet() shouldBe real.keys }
            entity.attributes.forEach { attr ->
                withClue("nullability of $entityName.${attr.name}") { real.getValue(attr.name!!) shouldBe attr.nullable }
            }
            entity.attributes.map { it.name } shouldContainExactlyInAnyOrder exposed.columns.map { it.name }
            foreignKeys(entityName) shouldBe expectedForeignKeys
            entity.attributes
                .filter { it.foreignKey != null }
                .associate { it.name!! to model.entities.first { e -> e.id == it.foreignKey!!.targetEntityId }.name } shouldBe
                expectedForeignKeys
        }

        test("meeting_preparation_note matches the migrated schema and MeetingPreparationNoteTable 1:1") {
            check(
                "meeting_preparation_note",
                MeetingPreparationNoteTable,
                mapOf("meeting_id" to "meeting", "agenda_item_id" to "agenda_item", "last_author_member_id" to "member"),
            )
        }

        test("the model declares the note and the three id-only stubs, nothing else") {
            model.entities.map { it.name }.toSet() shouldBe setOf("meeting_preparation_note", "member", "meeting", "agenda_item")
        }
    })
