package network.lapis.cloud.server.governance.attachments

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan
import java.io.File

/**
 * V1.9.377 -- structural guards of the agenda item attachments (house style of [MotionAttachmentStoreTripwireTest]): they read the
 * production source and fail the moment a rule that no behavioural test can see is broken.
 */
class AgendaItemAttachmentStoreTripwireTest :
    FunSpec({
        val files = SourceScan.mainFiles()

        fun usersOf(token: String): Set<String> = files.filter { SourceScan.blank(it.readText()).contains(token) }.map { it.name }.toSet()

        fun code(name: String): String = SourceScan.blank(files.single { it.name == name }.readText())

        fun sharedSource(name: String): File =
            listOf(
                File("lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc/$name"),
                File("../lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc/$name"),
            ).first { it.exists() }

        test("AgendaItemAttachmentTable is touched only by the store, the DSGVO contributor (coveredTables) and its own generated file") {
            usersOf("AgendaItemAttachmentTable") shouldBe
                setOf("AgendaItemAttachmentStore.kt", "AgendaItemAttachmentPersonalData.kt", "AgendaItemAttachmentTable.kt")
        }

        test("the contributor does not write the table itself (it goes through the store) and only reads it for the export") {
            val source = code("AgendaItemAttachmentPersonalData.kt")
            listOf(".insert", ".update(", ".deleteWhere").forEach { source.contains("AgendaItemAttachmentTable$it") shouldBe false }
        }

        test("the store reads no role; the routes read the role ONLY through canRecordForMeeting (no BOARD/ADMIN shortcut of their own)") {
            val store = code("AgendaItemAttachmentStore.kt")
            listOf("AccountRole", "AccountTable", "role").forEach { token ->
                withClue("AgendaItemAttachmentStore.kt must not contain $token") {
                    Regex("""\b$token\b""").containsMatchIn(store) shouldBe false
                }
            }
            val routes = code("AgendaItemAttachmentRoutes.kt")
            listOf("AccountRole", ".role", "isPrivileged").forEach { token ->
                withClue("AgendaItemAttachmentRoutes.kt must not contain $token") { routes.contains(token) shouldBe false }
            }
            routes.contains("canRecordForMeeting(") shouldBe true
        }

        test("the attachment code writes no file name, storage key or path into a log line") {
            val sources = files.filter { it.name.startsWith("AgendaItemAttachment") || it.name.startsWith("AgendaAttachment") }
            (sources.size >= 5) shouldBe true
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

        test("IGovernanceService is unchanged by this wave: scheduleMotionUrgent is followed only by the V1.9.386 and V1.9.396 methods") {
            val source = SourceScan.blank(sharedSource("IGovernanceService.kt").readText())
            val methods = Regex("""suspend fun (\w+)""").findAll(source).map { it.groupValues[1] }.toList()
            // V1.9.397 appended recordAttendanceBatch and openingNoticeStatus.
            // V1.9.402 appended setCommitteeDecisionSettings.
            val before = methods.dropLast(3)
            before.dropLast(3).takeLast(3) shouldBe listOf("scheduleMotionUrgent", "listPredecessorCandidates", "appendOtherBusinessItem")
            before.takeLast(3) shouldBe listOf("extendVoteDeadline", "setMeetingRsvp", "getMeetingRsvp")
            methods.none { it.contains("AgendaAttachment", ignoreCase = true) } shouldBe true
        }

        test("upload and delete lock the Sitzung first, check the right and the freeze, write, and audit LAST") {
            val routes = code("AgendaItemAttachmentRoutes.kt")
            val upload =
                routes.substring(
                    routes.indexOf("\n    post("),
                    routes.indexOf("\n    delete("),
                )
            val lock = upload.indexOf("lockForItemInTx(")
            val right = upload.indexOf("canRecordForMeeting(", lock)
            val frozen = upload.indexOf("locked.locked", lock)
            val insert = upload.indexOf("insertInTx(")
            val audit = upload.indexOf("MeetingAudit.record(")
            (lock in 0 until right) shouldBe true
            (right in 0 until frozen) shouldBe true
            (frozen in 0 until insert) shouldBe true
            (insert in 0 until audit) shouldBe true

            val delete =
                routes.substring(
                    routes.indexOf("\n    delete("),
                    routes.indexOf("\n    get("),
                )
            val dLock = delete.indexOf("lockForItemInTx(")
            val dDelete = delete.indexOf("deleteInTx(")
            val dAudit = delete.indexOf("MeetingAudit.record(")
            val dFiles = delete.indexOf("deleteFiles(")
            (dLock in 0 until dDelete) shouldBe true
            (dDelete in 0 until dAudit) shouldBe true
            // the file goes AFTER the transaction block (which ends before deleteFiles)
            (dAudit in 0 until dFiles) shouldBe true
        }

        test("the freeze rule exists once: only AgendaAttachmentLock reads protocol_version/draft phase for it") {
            val lock = code("AgendaAttachmentLock.kt")
            lock.contains("ProtocolVersionTable") shouldBe true
            lock.contains("ProtocolDraftPhase.LOCKED") shouldBe true
            val routes = code("AgendaItemAttachmentRoutes.kt")
            listOf("ProtocolVersionTable", "ProtocolDraftTable", "MeetingStatus").none { routes.contains(it) } shouldBe true
        }

        test("removeAgendaItem deletes the attachment files only after the transaction and the rows inside it") {
            val service = code("GovernanceService.kt")
            val outer =
                service.substring(
                    service.indexOf("override suspend fun removeAgendaItem"),
                    service.indexOf("private fun removeAgendaItemInTx"),
                )
            Regex("""\btransaction\s*\{""").findAll(outer).count() shouldBe 0
            outer.contains("deleteFiles(") shouldBe true
            val inner =
                service.substring(
                    service.indexOf("private fun removeAgendaItemInTx"),
                    service.indexOf("override suspend fun recordAttendance"),
                )
            inner.contains("deleteFiles(") shouldBe false
            val rows = inner.indexOf("deleteAllForItemInTx(")
            val item = inner.indexOf("AgendaItemTable.deleteWhere")
            val audit = inner.indexOf("MeetingAudit.record(")
            (rows in 0 until item) shouldBe true
            (item in 0 until audit) shouldBe true
        }

        test("attachments reach the Protokoll, REST, webhooks, invitations and event teasers never") {
            listOf(
                "GovernanceReads.kt",
                "PublicApiRoutes.kt",
                "PublicApiDtos.kt",
                "WebhookEventPublisher.kt",
                "MeetingInvitationDispatcher.kt",
                "MeetingEventLinkOperations.kt",
                "ProtocolSnapshot.kt",
            ).forEach { name ->
                withClue("$name must stay free of agenda attachments") { code(name).contains("AgendaItemAttachment") shouldBe false }
            }
            val service = code("GovernanceService.kt")
            val draft = service.substring(service.indexOf("override suspend fun generateProtocolDraft"))
            draft.substring(0, draft.indexOf("override suspend fun", 10)).contains("withAttachments = true") shouldBe false
            // only getMeetingDetail asks for attachments
            Regex("""withAttachments\s*=\s*current""").findAll(service).count() shouldBe 1
        }

        test("ProtocolAgendaItemDto has no attachment field (serial descriptor): the Protokoll snapshot and its hash never change") {
            val names =
                network.lapis.cloud.shared.domain.ProtocolAgendaItemDto.serializer().descriptor.let { d ->
                    (0 until d.elementsCount).map { d.getElementName(it) }
                }
            names.none { it.contains("attach", ignoreCase = true) } shouldBe true
        }

        test("the agenda attachment routes classify through the shared function and never touch ZIP or sniffer code") {
            val routes = code("AgendaItemAttachmentRoutes.kt")
            routes.contains("classifyAttachmentUpload(") shouldBe true
            listOf("AttachmentSniffer", "AttachmentZip", "ZipFile", "ZipInputStream").none { routes.contains(it) } shouldBe true
        }
    })
