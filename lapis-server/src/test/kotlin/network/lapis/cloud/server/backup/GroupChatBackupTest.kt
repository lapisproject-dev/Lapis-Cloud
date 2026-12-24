package network.lapis.cloud.server.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.ChatGroupInvitationTable
import network.lapis.cloud.server.db.generated.ChatGroupMemberTable
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupReportTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * V1.9.380 -- the five group chat tables are organisational data and travel in the whole-organisation backup (like direct_message); the instance
 * switch is written off on every restore, a missing column takes the default and a non-boolean value is refused.
 */
class GroupChatBackupTest :
    FunSpec({
        test("the five tables are not excluded from the backup and a restore always writes the switch off") {
            OrganizationSchemaCatalog.EXCLUDED_TABLES.keys.none { it.startsWith("chat_group") } shouldBe true
            val off = JsonPrimitive(false)
            withGroupChatSwitchOff(JsonObject(mapOf("group_chat_enabled" to JsonPrimitive(true))))["group_chat_enabled"] shouldBe off
            withGroupChatSwitchOff(JsonObject(emptyMap()))["group_chat_enabled"] shouldBe off
            shouldThrow<RestoreIncompleteException> {
                withGroupChatSwitchOff(JsonObject(mapOf("group_chat_enabled" to JsonPrimitive("true"))))
            }
        }

        test("groups, messages, memberships, invitations and reports round-trip; the switch comes back off") {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("groupchat-backup-source-${Uuid.random()}")
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("groupchat-backup-target-${Uuid.random()}")
            val sourceRoot = Files.createTempDirectory("groupchat-source").toFile()
            val targetRoot = Files.createTempDirectory("groupchat-target").toFile()
            val admin = Uuid.random()
            val other = Uuid.random()
            val third = Uuid.random()
            val group = Uuid.random()
            val text = Uuid.random()
            val system = Uuid.random()
            val invitation = Uuid.random()
            val report = Uuid.random()
            val at = LocalDateTime(2027, 1, 2, 9, 0)

            transaction(sourceDb) {
                listOf(admin to "admin", other to "other", third to "third").forEach { (id, label) ->
                    MemberTable.insert {
                        it[MemberTable.id] = id
                        it[displayName] = "Chat Backup $label"
                        it[email] = "chat-backup-$label@example.org"
                        it[status] = MemberStatus.ACTIVE
                        it[joinedAt] = LocalDate(2027, 1, 1)
                        it[membershipTierId] = null
                    }
                }
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = admin
                    it[passwordHash] = "a-fake-bcrypt-hash-for-backup-verification-only"
                    it.legacyAccountRole(role = AccountRole.ADMIN)
                }
                ChatGroupTable.insert {
                    it[id] = group
                    it[name] = "Sicherung"
                    it[createdBy] = admin
                    it[createdAt] = at
                }
                ChatGroupMessageTable.insert {
                    it[id] = system
                    it[groupId] = group
                    it[senderId] = null
                    it[kind] = "SYSTEM"
                    it[systemEvent] = "CREATED"
                    it[subjectMemberId] = admin
                    it[body] = ""
                    it[sentAt] = at
                }
                ChatGroupMessageTable.insert {
                    it[id] = text
                    it[groupId] = group
                    it[senderId] = other
                    it[kind] = "TEXT"
                    it[body] = "Hallo Sicherung"
                    it[sentAt] = at
                }
                listOf(admin to "OWNER", other to "MEMBER").forEach { (who, role) ->
                    ChatGroupMemberTable.insert {
                        it[id] = Uuid.random()
                        it[groupId] = group
                        it[memberId] = who
                        it[groupRole] = role
                        it[joinedAt] = at
                        it[activeGroupId] = group
                        if (who == other) {
                            it[lastReadMessageId] = text
                            it[lastReadSentAt] = at
                        }
                    }
                }
                ChatGroupInvitationTable.insert {
                    it[id] = invitation
                    it[groupId] = group
                    it[inviterId] = admin
                    it[inviteeId] = third
                    it[createdAt] = at
                    it[status] = "PENDING"
                    it[pendingGroupId] = group
                }
                ChatGroupReportTable.insert {
                    it[id] = report
                    it[messageId] = text
                    it[reporterId] = admin
                    it[reason] = "SPAM"
                    it[createdAt] = at
                }
                OrganizationSettingsTable.update(
                    { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID },
                ) { it[groupChatEnabled] = true }
            }

            val bundle = File.createTempFile("groupchat-bundle-", ".zip")
            try {
                val actor = CurrentMember(memberId = admin, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)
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

                transaction(targetDb) {
                    ChatGroupTable.selectAll().single()[ChatGroupTable.name] shouldBe "Sicherung"
                    ChatGroupMessageTable.selectAll().map { it[ChatGroupMessageTable.id] } shouldContainAll listOf(text, system)
                    ChatGroupMessageTable.selectAll().count() shouldBe 2L
                    ChatGroupMemberTable.selectAll().count() shouldBe 2L
                    ChatGroupMemberTable
                        .selectAll()
                        .single { it[ChatGroupMemberTable.memberId] == other }[ChatGroupMemberTable.lastReadMessageId] shouldBe text
                    ChatGroupInvitationTable.selectAll().single()[ChatGroupInvitationTable.pendingGroupId] shouldBe group
                    ChatGroupReportTable.selectAll().single()[ChatGroupReportTable.reason] shouldBe "SPAM"
                    OrganizationSettingsTable
                        .selectAll()
                        .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                        .single()[OrganizationSettingsTable.groupChatEnabled] shouldBe false
                }
            } finally {
                bundle.delete()
                sourceRoot.deleteRecursively()
                targetRoot.deleteRecursively()
            }
        }
    })
