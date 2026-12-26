package network.lapis.cloud.server.db

import dev.kuml.erm.model.ErmModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.generated.MeetingRsvpTable
import network.lapis.cloud.server.db.generated.MemberNotificationSettingTable
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File

/** ADR-0016 -- V1.9.396: `90-notifications.kuml.kts` against the migrated tables and the Exposed objects. */
class NotificationSchemaDriftTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }

        val scriptFile = File(KumlModelLoader.kumlSourceDir, "90-notifications.kuml.kts")
        val model: ErmModel by lazy { KumlModelLoader.loadErmModel(scriptFile) }

        test("model declares the three notification tables and their stubs") {
            model.entities.map { it.name }.toSet() shouldBe
                setOf("notice_delivery", "member_notification_setting", "meeting_rsvp", "member", "meeting", "event_registration")
        }

        test("the table shapes match the real migrated schema and the Exposed objects") {
            val expected =
                mapOf(
                    "notice_delivery" to
                        (NoticeDeliveryTable to mapOf("member_id" to "member", "event_registration_id" to "event_registration")),
                    "member_notification_setting" to (MemberNotificationSettingTable to mapOf("member_id" to "member")),
                    "meeting_rsvp" to (MeetingRsvpTable to mapOf("meeting_id" to "meeting", "member_id" to "member")),
                )
            expected.forEach { (name, pair) ->
                val (table, foreignKeys) = pair
                val entity = model.entities.single { it.name == name }
                val real = transaction { introspectNoticeTable(name) }
                entity.attributes.map { it.name }.toSet() shouldBe real.columns.keys
                entity.attributes.forEach { attr ->
                    (attr.name to real.columns.getValue(attr.name!!).nullable) shouldBe
                        (attr.name to attr.nullable)
                }
                entity.attributes.map { it.name } shouldContainExactlyInAnyOrder table.columns.map { it.name }
                real.foreignKeys shouldBe foreignKeys
            }
        }
    })

private data class IntrospectedNoticeTable(
    val columns: Map<String, IntrospectedNoticeColumn>,
    val foreignKeys: Map<String, String>,
)

private data class IntrospectedNoticeColumn(
    val nullable: Boolean,
)

/** Same ANSI `information_schema` walk shape as [MemberCardSchemaDriftTest]'s own. */
private fun JdbcTransaction.introspectNoticeTable(tableName: String): IntrospectedNoticeTable {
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

    return IntrospectedNoticeTable(
        columns = nullableByColumn.mapValues { (_, nullable) -> IntrospectedNoticeColumn(nullable = nullable) },
        foreignKeys = fkByColumn,
    )
}
