package network.lapis.cloud.server.db

import dev.kuml.erm.model.ErmModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.generated.ChatGroupInvitationTable
import network.lapis.cloud.server.db.generated.ChatGroupMemberTable
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupReportTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File

/** ADR-0016 -- V1.9.380: `88-group-chat.kuml.kts` is a faithful model of the migrated group chat tables and of the hand-written Exposed objects. */
class GroupChatSchemaDriftTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }

        val scriptFile = File(KumlModelLoader.kumlSourceDir, "88-group-chat.kuml.kts")
        val model: ErmModel by lazy { KumlModelLoader.loadErmModel(scriptFile) }

        test("model declares exactly the five group chat tables and the member stub") {
            model.entities.map { it.name }.toSet() shouldBe
                setOf("chat_group", "chat_group_message", "chat_group_member", "chat_group_invitation", "chat_group_report", "member")
        }

        test("the table shapes match the real migrated schema and the Exposed objects") {
            val expected =
                mapOf(
                    "chat_group" to (ChatGroupTable to mapOf("created_by" to "member")),
                    "chat_group_message" to
                        (
                            ChatGroupMessageTable to
                                mapOf("group_id" to "chat_group", "sender_id" to "member", "subject_member_id" to "member")
                        ),
                    "chat_group_member" to
                        (
                            ChatGroupMemberTable to
                                mapOf("group_id" to "chat_group", "member_id" to "member", "last_read_message_id" to "chat_group_message")
                        ),
                    "chat_group_invitation" to
                        (
                            ChatGroupInvitationTable to
                                mapOf("group_id" to "chat_group", "inviter_id" to "member", "invitee_id" to "member")
                        ),
                    "chat_group_report" to
                        (
                            ChatGroupReportTable to
                                mapOf("message_id" to "chat_group_message", "reporter_id" to "member", "resolved_by" to "member")
                        ),
                )
            expected.forEach { (name, pair) ->
                val (table, foreignKeys) = pair
                val entity = model.entities.single { it.name == name }
                val real = transaction { introspectGroupChatTable(name) }
                entity.attributes.map { it.name }.toSet() shouldBe real.columns.keys
                entity.attributes.forEach { attr ->
                    (attr.name to real.columns.getValue(attr.name!!).nullable) shouldBe
                        (attr.name to attr.nullable)
                }
                entity.attributes.map { it.name } shouldContainExactlyInAnyOrder table.columns.map { it.name }
                real.foreignKeys shouldBe foreignKeys
            }
        }

        test("organization_settings.group_chat_enabled is modelled, real, NOT NULL and in the Exposed object") {
            val entity =
                KumlModelLoader
                    .loadErmModel(File(KumlModelLoader.kumlSourceDir, "11-organization-settings.kuml.kts"))
                    .entities
                    .single { it.name == "organization_settings" }
            val attribute = entity.attributes.single { it.name == "group_chat_enabled" }
            attribute.nullable shouldBe false
            transaction { introspectGroupChatTable("organization_settings") }.columns.getValue("group_chat_enabled").nullable shouldBe false
            OrganizationSettingsTable.columns.any { it.name == "group_chat_enabled" } shouldBe true
        }
    })

private data class IntrospectedGroupChatTable(
    val columns: Map<String, IntrospectedGroupChatColumn>,
    val foreignKeys: Map<String, String>,
)

private data class IntrospectedGroupChatColumn(
    val nullable: Boolean,
)

/** Same ANSI `information_schema` walk shape as [MemberCardSchemaDriftTest]'s own. */
private fun JdbcTransaction.introspectGroupChatTable(tableName: String): IntrospectedGroupChatTable {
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

    return IntrospectedGroupChatTable(
        columns = nullableByColumn.mapValues { (_, nullable) -> IntrospectedGroupChatColumn(nullable = nullable) },
        foreignKeys = fkByColumn,
    )
}
