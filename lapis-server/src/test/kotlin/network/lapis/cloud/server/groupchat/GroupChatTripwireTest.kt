package network.lapis.cloud.server.groupchat

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

private fun projectDir(relative: String): File =
    listOf(File(relative), File("lapis-server/$relative")).first { it.isDirectory }.absoluteFile

/** V1.9.380 -- the architecture rules of the group chat, read from the sources. */
class GroupChatTripwireTest :
    FunSpec({
        val root = projectDir("src/main/kotlin")
        val main = projectDir("src/main/kotlin/network/lapis/cloud/server")
        val sources by lazy {
            main
                .walkTopDown()
                .filter { it.extension == "kt" }
                .associate { it.relativeTo(main).invariantSeparatorsPath to it.readText() }
        }

        fun code(file: String): String =
            sources
                .getValue(file)
                .lines()
                .filterNot { line -> line.trim().let { it.startsWith("*") || it.startsWith("/") } }
                .joinToString("\n")

        fun groupFiles() = sources.keys.filter { it.startsWith("groupchat/") }

        fun filesMatching(pattern: Regex) = sources.filter { pattern.containsMatchIn(code(it.key)) }.keys

        val tables = "ChatGroup(Message|Member|Invitation|Report)?Table"

        test("the five tables are touched by GroupChatStore only (plus the generated objects and the DSGVO contributor)") {
            val allowed = setOf("groupchat/GroupChatStore.kt", "dsgvo/GroupChatPersonalData.kt")
            val offenders = filesMatching(Regex("""\b$tables\b""")).filterNot { it.startsWith("db/generated/") || it in allowed }
            offenders.shouldBeEmpty()
            // the DSGVO contributor names the tables; every WRITE goes through the store
            Regex("""\b$tables\s*\.\s*(insert|insertIgnore|update|deleteWhere|upsert|batchInsert)\b""")
                .containsMatchIn(code("dsgvo/GroupChatPersonalData.kt")) shouldBe false
        }

        test("group_chat_enabled is written by GroupChatSwitch only") {
            filesMatching(Regex("""it\[(OrganizationSettingsTable\.)?groupChatEnabled]\s*=""")).single() shouldBe
                "groupchat/GroupChatSwitch.kt"
        }

        test("no role logic in the group chat except the board review and the admin switch") {
            val allowed = setOf("groupchat/GroupChatBoardReview.kt", "groupchat/GroupChatSwitch.kt")
            val files = groupFiles() + "rpc/GroupChatService.kt" + "dsgvo/GroupChatPersonalData.kt"
            val offenders =
                files.filterNot { it in allowed }.filter {
                    Regex("""\bAccountRole\b|\.isBoard\b|\.isAdmin\b|\.isPrivileged\b|MemberTable\.role\b|\.baseRole\b|\.role\b""")
                        .containsMatchIn(code(it))
                }
            offenders.shouldBeEmpty()
        }

        test("the board review never touches the message table and carries no group name") {
            val review = code("groupchat/GroupChatBoardReview.kt")
            review shouldNotContain "ChatGroupMessageTable"
            review shouldNotContain "ChatGroupTable"
            review shouldNotContain "GroupRow"
        }

        test("the group chat reaches push only through PushTrigger.onGroupMessageInTx") {
            (groupFiles() + "dsgvo/GroupChatPersonalData.kt").forEach { code(it) shouldNotContain "server.push" }
            val service = code("rpc/GroupChatService.kt")
            service.lines().filter { it.contains("server.push") }.map { it.trim() } shouldBe
                listOf("import network.lapis.cloud.server.push.PushTrigger")
            Regex("""PushTrigger\.onGroupMessageInTx\(""").findAll(service).count() shouldBe 1
            val forbidden = listOf("PushDeviceStore", "PushOutbox", "PushEnabledSwitch", "PushEvent", "onDirectMessageInTx")
            forbidden.forEach { service shouldNotContain it }
            val send = service.substring(service.indexOf("override suspend fun sendGroupMessage("))
            send.substringBefore("override suspend fun markGroupRead(").let {
                it shouldContain "PushTrigger.onGroupMessageInTx("
            }
        }

        test("no name, body or display name is interpolated into a log line or an exception text") {
            val files = groupFiles() + "rpc/GroupChatService.kt" + "dsgvo/GroupChatPersonalData.kt"
            val risky = Regex("""(logger\.\w+|Exception|error)\s*\([^)]*\$\{?(name|body|text|displayName|groupName)\b""")
            files.filter { risky.containsMatchIn(code(it)) }.shouldBeEmpty()
        }

        test("audit snapshots carry ids and counts, never a name or a text") {
            val audit = code("groupchat/GroupChatAudit.kt")
            audit shouldNotContain "name"
            audit shouldNotContain "body"
        }

        test("every public service method goes through groupTx, which starts with requireActiveMembership") {
            val service = code("rpc/GroupChatService.kt")
            val methods = Regex("""override suspend fun (\w+)\(""").findAll(service).map { it.groupValues[1] }.toList()
            methods.size shouldBe 26
            // V1.9.382: unreadGroupTotal answers 0 (not an exception) while the switch is off, so it runs the same two steps itself.
            val own = methods.filter { it == "unreadGroupTotal" }
            own.forEach { name ->
                val body =
                    service.substring(
                        service.indexOf("override suspend fun $name("),
                        service.indexOf("private suspend fun <T> groupTx("),
                    )
                body shouldContain "GroupChatSwitch.load()"
                body shouldContain "requireActiveMembership(memberId = caller"
            }
            methods.filterNot { it in own }.forEach { name ->
                val start = service.indexOf("override suspend fun $name(")
                val next = service.indexOf("override suspend fun ", start + 10).let { if (it < 0) service.length else it }
                service.substring(start, next) shouldContain "groupTx("
            }
            val tx = service.substringAfter("private suspend fun <T> groupTx(").substringBefore("private fun lockedPendingInvitation")
            tx shouldContain "requireActiveMembership("
            tx shouldContain "resolveCurrentMember(call)"
            (tx.indexOf("GroupChatSwitch.load()") < tx.indexOf("val twoMembers")) shouldBe true
            // the board methods additionally check the base role inside the board review
            code("groupchat/GroupChatBoardReview.kt") shouldContain "AccountRole.BOARD"
        }

        test("the rate limiter is never called inside a transaction block") {
            val service = code("rpc/GroupChatService.kt")
            val txBody = service.substringAfter("return transaction {").substringBefore("private fun lockedPendingInvitation")
            txBody shouldNotContain "rateLimiter"
            txBody shouldNotContain "checkAndRecord"
        }

        test("IGroupChatService is followed only by the notification settings; the notice switches end IOrganizationSettingsService") {
            Regex("""registerService\((I\w+)::class\)""")
                .findAll(sources.getValue("Application.kt"))
                .toList()
                // V1.9.400: ICashAuditService and IDonationReceiptService follow.
                .let { it[it.size - 4] }
                .groupValues[1] shouldBe "IGroupChatService"
            val shared =
                root.parentFile.parentFile.parentFile.parentFile
                    .resolve("lapis-shared/src")
            val iface =
                shared
                    .walkTopDown()
                    .first { it.name == "IOrganizationSettingsService.kt" }
                    .readText()
            Regex("""suspend fun (\w+)\(""").findAll(iface).last().groupValues[1] shouldBe "updateCollectiveReceiptsEnabled"
        }
    })
