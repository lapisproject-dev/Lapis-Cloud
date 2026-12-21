package network.lapis.cloud.server.db

import dev.kuml.erm.model.ErmModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.db.generated.PushOutboxTable
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File

/** ADR-0016 -- V1.9.379: `87-push.kuml.kts` is a faithful model of the migrated push tables and of the hand-written Exposed objects. */
class PushSchemaDriftTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }

        val scriptFile = File(KumlModelLoader.kumlSourceDir, "87-push.kuml.kts")
        val model: ErmModel by lazy { KumlModelLoader.loadErmModel(scriptFile) }

        test("model declares exactly the two push tables and the member stub") {
            model.entities.map { it.name }.toSet() shouldBe setOf("push_device", "push_outbox", "member")
        }

        test("the table shapes match the real migrated schema and the Exposed objects") {
            val expected =
                mapOf(
                    "push_device" to (PushDeviceTable to mapOf("member_id" to "member")),
                    "push_outbox" to (PushOutboxTable to mapOf("device_id" to "push_device")),
                )
            expected.forEach { (name, pair) ->
                val (table, foreignKeys) = pair
                val entity = model.entities.single { it.name == name }
                val real = transaction { introspectPushTable(name) }
                entity.attributes.map { it.name }.toSet() shouldBe real.columns.keys
                entity.attributes.forEach { attr ->
                    (attr.name to real.columns.getValue(attr.name!!).nullable) shouldBe
                        (attr.name to attr.nullable)
                }
                entity.attributes.map { it.name } shouldContainExactlyInAnyOrder table.columns.map { it.name }
                // exactly these: push_device.session_id has deliberately no foreign key
                real.foreignKeys shouldBe foreignKeys
            }
        }
    })

private data class IntrospectedPushTable(
    val columns: Map<String, IntrospectedPushColumn>,
    val foreignKeys: Map<String, String>,
)

private data class IntrospectedPushColumn(
    val nullable: Boolean,
)

/** Same ANSI `information_schema` walk shape as [MemberCardSchemaDriftTest]'s own. */
private fun JdbcTransaction.introspectPushTable(tableName: String): IntrospectedPushTable {
    val nullableByColumn = mutableMapOf<String, Boolean>()
    exec(
        """
        SELECT column_name, is_nullable
        FROM information_schema.columns
        WHERE table_name = '$tableName'
        """.trimIndent(),
    ) { rs ->
        while (rs.next()) {
            nullableByColumn[rs.getString("column_name")] = rs.getString("is_nullable") == "YES"
        }
    }

    val fkByColumn = mutableMapOf<String, String>()
    exec(
        """
        SELECT kcu.column_name AS fk_column, tc2.table_name AS ref_table
        FROM information_schema.table_constraints tc
        JOIN information_schema.key_column_usage kcu
            ON tc.constraint_name = kcu.constraint_name
            AND tc.table_schema = kcu.table_schema
        JOIN information_schema.referential_constraints rc
            ON tc.constraint_name = rc.constraint_name
            AND tc.constraint_schema = rc.constraint_schema
        JOIN information_schema.table_constraints tc2
            ON rc.unique_constraint_name = tc2.constraint_name
            AND rc.unique_constraint_schema = tc2.table_schema
        WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_name = '$tableName'
        """.trimIndent(),
    ) { rs ->
        while (rs.next()) {
            fkByColumn[rs.getString("fk_column")] = rs.getString("ref_table")
        }
    }

    return IntrospectedPushTable(
        columns = nullableByColumn.mapValues { (_, nullable) -> IntrospectedPushColumn(nullable = nullable) },
        foreignKeys = fkByColumn,
    )
}
