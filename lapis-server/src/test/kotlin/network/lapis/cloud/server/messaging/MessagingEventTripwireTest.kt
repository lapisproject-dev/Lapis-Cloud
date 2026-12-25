package network.lapis.cloud.server.messaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

private fun mainDir(): File =
    listOf(File("src/main/kotlin/network/lapis/cloud/server"), File("lapis-server/src/main/kotlin/network/lapis/cloud/server"))
        .first { it.isDirectory }
        .absoluteFile

/** V1.9.382 -- the architecture rules of the live signal, read from the sources. */
class MessagingEventTripwireTest :
    FunSpec({
        val main = mainDir()

        fun code(relative: String): String =
            File(main, relative)
                .readLines()
                .filterNot { line -> line.trim().let { it.startsWith("*") || it.startsWith("/") } }
                .joinToString("\n")

        test("the trigger does no database work (no transaction block, no table access)") {
            val trigger = code("messaging/MessagingEventTrigger.kt")
            trigger shouldNotContain "transaction {"
            trigger shouldNotContain "Table"
            trigger shouldNotContain "selectAll"
        }

        test("the route reads the session from the cookie only and writes nothing but the frame constants") {
            val route = code("messaging/MessagingEventRoutes.kt")
            route shouldNotContain "extractSessionToken"
            route shouldNotContain "Authorization"
            route shouldContain "SESSION_COOKIE_NAME"
            route shouldContain "resolveReadOnlyByHash"
            route shouldNotContain "SessionStore.resolve("
            // the only strings written to the wire are built from the frame constants
            Regex("""writeStringUtf8\("([^"]*)"\)""").findAll(route).map { it.groupValues[1] }.forEach { text ->
                val rest =
                    text
                        .replace(
                            "\${MessagingEventFrames.RETRY_MS}",
                            "",
                        ).replace("\${MessagingEventFrames.DATA}", "")
                        .replace("\$event", "")
                rest shouldNotContain "$"
            }
            val stream = code("messaging/MessagingStream.kt")
            stream shouldNotContain "writeStringUtf8"
        }

        test("the read-only session resolve never writes last_used_at") {
            val store = File(main, "security/SessionStore.kt").readText()
            val body = store.substringAfter("fun resolveReadOnlyByHash").substringBefore("/** Revokes the session")
            body shouldNotContain "update("
            body shouldNotContain "lastUsedAt"
        }

        test("the batch check of the stream sweep is read-only, and only the revalidator calls it") {
            val store = File(main, "security/SessionStore.kt").readText()
            val body = store.substringAfter("fun activeMemberSessionHashesReadOnly").substringBefore("/** Revokes the session")
            body shouldNotContain "update("
            body shouldNotContain "insert"
            body shouldNotContain "lastUsedAt"
            val callers =
                main
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && it.name != "SessionStore.kt" }
                    .filter { "activeMemberSessionHashesReadOnly(" in it.readText() }
                    .map { it.name }
                    .toList()
            callers shouldBe listOf("MessagingStreamRevalidator.kt")
            val route = code("messaging/MessagingEventRoutes.kt")
            route shouldContain "revalidator.isFresh() ||"
        }

        test("every writing method of the group chat service signals through the trigger") {
            val service = code("rpc/GroupChatService.kt")
            val methods = Regex("""override suspend fun (\w+)\(""").findAll(service).map { it.groupValues[1] }.toList()
            // resolveEscalatedGroupReport signals inside GroupChatBoardReview (checked below)
            val exceptions = setOf("resolveEscalatedGroupReport")
            val offenders =
                methods.filter { name ->
                    val start = service.indexOf("override suspend fun $name(")
                    val next = service.indexOf("override suspend fun ", start + 10).let { if (it < 0) service.length else it }
                    val body = service.substring(start, next)
                    name !in exceptions && "groupTx(write = true" in body && "notifyGroupInTx" !in body && "MessagingEventTrigger" !in body
                }
            offenders.shouldBeEmpty()
            code("groupchat/GroupChatBoardReview.kt") shouldContain "MessagingEventTrigger.onMembersChangedInTx"
            // a report signals the leadership only, never the whole group
            val report =
                service
                    .substringAfter(
                        "override suspend fun reportGroupMessage(",
                    ).substringBefore("override suspend fun listGroupReports")
            report shouldContain "leadershipIds"
            report shouldNotContain "notifyGroupInTx"
        }

        test("the direct message insert path signals the sender and the recipient") {
            code("rpc/DirectMessaging.kt") shouldContain "MessagingEventTrigger.onMembersChangedInTx(listOf(recipientId, senderId))"
        }

        test("the unreadGroupTotal method is the last one of the interface (Kilua numbers by position)") {
            val shared =
                listOf(File("../lapis-shared"), File("lapis-shared"))
                    .first { it.isDirectory }
                    .resolve("src/commonMain/kotlin/network/lapis/cloud/shared/rpc/IGroupChatService.kt")
                    .readText()
            Regex("""suspend fun (\w+)\(""").findAll(shared).map { it.groupValues[1] }.last() shouldBe "unreadGroupTotal"
        }
    })
