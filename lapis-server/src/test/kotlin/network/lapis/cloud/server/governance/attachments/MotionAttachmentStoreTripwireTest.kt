package network.lapis.cloud.server.governance.attachments

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan
import java.io.File

/**
 * V1.9.369 -- structural guards of the motion attachments (house style of `DirectMessageAttachmentStoreTripwireTest`): they read the
 * production source and fail the moment a rule that no behavioural test can see is broken.
 */
class MotionAttachmentStoreTripwireTest :
    FunSpec({
        val files = SourceScan.mainFiles()

        fun usersOf(token: String): Set<String> = files.filter { SourceScan.blank(it.readText()).contains(token) }.map { it.name }.toSet()

        fun code(name: String): String = SourceScan.blank(files.single { it.name == name }.readText())

        fun sharedSource(name: String): File =
            listOf(
                File("lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc/$name"),
                File("../lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc/$name"),
            ).first { it.exists() }

        test("MotionAttachmentTable is touched only by the store, the DSGVO contributor (coveredTables) and its own generated file") {
            usersOf("MotionAttachmentTable") shouldBe
                setOf("MotionAttachmentStore.kt", "MotionAttachmentPersonalData.kt", "MotionAttachmentTable.kt")
        }

        test("the contributor does not write the table itself (it goes through the store) and only reads it for the export") {
            val source = code("MotionAttachmentPersonalData.kt")
            listOf(".insert", ".update(", ".deleteWhere").forEach { source.contains("MotionAttachmentTable$it") shouldBe false }
        }

        test("the motion attachment routes and the store never read a role: there is NO BOARD/ADMIN bypass") {
            val routes = code("MotionAttachmentRoutes.kt")
            listOf("AccountRole", ".role", "ATTACHMENT_BOARD_ROLES", "isPrivileged").forEach { token ->
                withClue("MotionAttachmentRoutes.kt must not contain $token") { routes.contains(token) shouldBe false }
            }
            val store = code("MotionAttachmentStore.kt")
            listOf("AccountRole", "AccountTable", "role").forEach { token ->
                withClue(
                    "MotionAttachmentStore.kt must not contain $token",
                ) { Regex("""\b$token\b""").containsMatchIn(store) shouldBe false }
            }
        }

        test("the attachment code writes no file name, storage key or path into a log line") {
            val sources = files.filter { it.name.startsWith("MotionAttachment") }
            (sources.size >= 4) shouldBe true
            val offenders =
                sources.flatMap { file ->
                    file
                        .readLines()
                        .withIndex()
                        .filter { (_, line) -> line.contains("logger.") }
                        .filter { (_, line) ->
                            listOf("fileName", "originalFilename", "storageKey", "stored.", "attachment.", ".path", "canonical", "key")
                                .any { line.contains(it) }
                        }.map { (index, _) -> "${file.name}:${index + 1}" }
                }
            offenders.shouldBeEmpty()
        }

        test("IGovernanceService only GREW at the end: submitMotionWithAttachments is the last method and submitMotion is unchanged") {
            val source = SourceScan.blank(sharedSource("IGovernanceService.kt").readText())
            val methods = Regex("""suspend fun (\w+)""").findAll(source).map { it.groupValues[1] }.toList()
            // V1.9.376: scheduleMotionUrgent is appended after submitMotionWithAttachments (new RPC methods go at the END);
            // V1.9.386 then appended listPredecessorCandidates and appendOtherBusinessItem after it.
            // V1.9.397 appended recordAttendanceBatch and openingNoticeStatus.
            // V1.9.402 appended setCommitteeDecisionSettings.
            methods.takeLast(3) shouldBe listOf("recordAttendanceBatch", "openingNoticeStatus", "setCommitteeDecisionSettings")
            val before = methods.dropLast(3)
            before.takeLast(3) shouldBe listOf("extendVoteDeadline", "setMeetingRsvp", "getMeetingRsvp")
            before.dropLast(3).takeLast(3) shouldBe listOf("scheduleMotionUrgent", "listPredecessorCandidates", "appendOtherBusinessItem")
            before.dropLast(6).last() shouldBe "submitMotionWithAttachments"
            methods.indexOf("submitMotion") shouldBe methods.indexOf("listMotions") - 1
            Regex("""suspend fun submitMotion\(input: MotionInput\): MotionDto""").containsMatchIn(source) shouldBe true
        }

        test("the submit with attachments takes the member-row lock first, then inserts the motion, then assigns the attachments") {
            val service = code("GovernanceService.kt")
            val start = service.indexOf("private fun submitMotionInTx")
            val body = service.substring(start, service.indexOf("override suspend fun listMotions"))
            val lock = body.indexOf("requireActiveMembership(memberId = current.memberId, forUpdate = true)")
            val insert = body.indexOf("MotionTable.insert")
            val attach = body.indexOf("attachPendingInTx(")
            (lock in 0 until insert) shouldBe true
            (insert in 0 until attach) shouldBe true
            Regex("""\btransaction\s*\{""").findAll(body).count() shouldBe 0
        }

        test("the upload route takes the same member-row lock before it checks the limits and inserts") {
            val routes = code("MotionAttachmentRoutes.kt")
            val lock = routes.indexOf("requireActiveMembership(memberId = current.memberId, forUpdate = true)")
            val insert = routes.indexOf("insertPendingInTx(")
            (lock in 0 until insert) shouldBe true
        }

        test("attachments reach REST and webhooks never: those sources do not mention MotionAttachment at all") {
            listOf("GovernanceReads.kt", "PublicApiRoutes.kt", "PublicApiDtos.kt", "WebhookEventPublisher.kt").forEach { name ->
                withClue("$name must stay free of motion attachments") { code(name).contains("MotionAttachment") shouldBe false }
            }
            withClue("toMotionDto() must not add attachments") {
                val service = code("GovernanceService.kt")
                val mapper = service.substring(service.indexOf("internal fun ResultRow.toMotionDto"))
                mapper.substring(0, mapper.indexOf("effectiveText = this[MotionTable.currentText]")).contains("attachments") shouldBe false
            }
        }

        test("PublicApiMotionDto has no attachment field (serial descriptor)") {
            val names =
                network.lapis.cloud.server.routes.PublicApiMotionDto.serializer().descriptor.let { d ->
                    (0 until d.elementsCount).map { d.getElementName(it) }
                }
            names.none { it.contains("attach", ignoreCase = true) } shouldBe true
        }

        test("the motion attachment code never calls ZIP or sniffer code itself and the routes classify through the shared function") {
            val routes = code("MotionAttachmentRoutes.kt")
            routes.contains("classifyAttachmentUpload(") shouldBe true
            listOf("AttachmentSniffer", "AttachmentZip", "ZipFile", "ZipInputStream").none { routes.contains(it) } shouldBe true
            routes.contains("NOT_DRAFT") shouldBe false
            routes.contains("RECIPIENT_UNAVAILABLE") shouldBe false
        }
    })
