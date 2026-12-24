package network.lapis.cloud.server.governance.session

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan
import java.io.File

/**
 * V1.9.387 -- structural guards of the preparation notes (house style of [network.lapis.cloud.server.governance.attachments.AgendaItemAttachmentStoreTripwireTest]):
 * they read the production source and fail the moment a rule that no behavioural test can see is broken -- a second writer of the table, a note on its
 * way into the Protokoll, a PDF, an invitation, an export or a snapshot, a role shortcut, an audit entry or a log line, a deletion of an agenda item
 * that forgets its note.
 */
class MeetingPreparationNoteTripwireTest :
    FunSpec({
        val files = SourceScan.mainFiles()

        fun usersOf(token: String): Set<String> = files.filter { SourceScan.blank(it.readText()).contains(token) }.map { it.name }.toSet()

        fun code(name: String): String = SourceScan.blank(files.single { it.name == name }.readText())

        fun sharedSource(name: String): File =
            listOf(
                File("lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc/$name"),
                File("../lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc/$name"),
            ).first { it.exists() }

        test("MeetingPreparationNoteTable is touched only by the store, the DSGVO contributor (coveredTables) and its own generated file") {
            usersOf("MeetingPreparationNoteTable") shouldBe
                setOf(
                    "MeetingPreparationNoteStore.kt",
                    "MeetingPreparationNotePersonalData.kt",
                    "MeetingPreparationNoteTable.kt",
                    "MeetingPreparationNoteOperations.kt",
                )
        }

        test("the contributor does not write the table itself (it goes through the store)") {
            val source = code("MeetingPreparationNotePersonalData.kt")
            listOf(".insert", ".update(", ".deleteWhere").forEach { source.contains("MeetingPreparationNoteTable$it") shouldBe false }
        }

        test("the store is used only by the operations, the DSGVO contributor and the two places that delete an agenda item") {
            usersOf("MeetingPreparationNoteStore") shouldBe
                setOf(
                    "MeetingPreparationNoteStore.kt",
                    "MeetingPreparationNoteOperations.kt",
                    "MeetingPreparationNotePersonalData.kt",
                    "GovernanceService.kt",
                    "ProtocolApprovalItems.kt",
                )
        }

        test("no Protokoll, PDF, invitation, export, teaser, snapshot or backup code mentions a preparation note") {
            val offenders =
                files
                    .filter { file ->
                        val path = file.path.replace('\\', '/')
                        path.contains("/pdf/") ||
                            path.contains("/backup/") ||
                            path.contains("/mail/") ||
                            file.name.startsWith("MeetingInvitation") ||
                            file.name.startsWith("Protocol") ||
                            file.name.startsWith("MeetingProtocol") ||
                            file.name.contains("Teaser") ||
                            file.name.contains("Export") ||
                            file.name == "MeetingSessionAudit.kt"
                    }.filter { SourceScan.blank(it.readText()).contains("MeetingPreparationNote") }
                    // ProtocolApprovalItems deletes the note of the approval item it removes (no cascade); ProtocolDraftService is the RPC
                    // façade that delegates the two note methods -- the only allowed mentions
                    .filterNot { it.name == "ProtocolApprovalItems.kt" || it.name == "ProtocolDraftService.kt" }
                    .map { it.name }
            offenders.shouldBeEmpty()
        }

        test(
            "the access rule reads no role: no roleOf, rolesOf, canRecordForMeeting, AccountRole, isPrivileged, MeetingSessionRole in the note code",
        ) {
            val noteFiles =
                listOf("MeetingPreparationNoteAccess.kt", "MeetingPreparationNoteOperations.kt", "MeetingPreparationNoteStore.kt")
            noteFiles.forEach { name ->
                val source = code(name)
                listOf(
                    "roleOf",
                    "rolesOf",
                    "requireMeeting",
                    "resolveMeeting",
                    "canRecordForMeeting",
                    "AccountRole",
                    "isPrivileged",
                    "MeetingSessionRole",
                ).forEach { token ->
                    withClue("$name must not contain $token") {
                        Regex("""\b$token\b""").containsMatchIn(source) shouldBe
                            false
                    }
                }
            }
        }

        test("the note operations write no audit entry and carry no logger (no text, length or title can reach a log line)") {
            val files = listOf("MeetingPreparationNoteOperations.kt", "MeetingPreparationNoteAccess.kt", "MeetingPreparationNoteStore.kt")
            val forbidden = listOf("MeetingAudit", "MeetingSessionAudit", "AuditLog", "logger", "KotlinLogging", "println", "LoggerFactory")
            files.forEach { name ->
                val source = code(name)
                forbidden.forEach { token ->
                    withClue("$name must not contain $token") { source.contains(token) shouldBe false }
                }
            }
        }

        test("every file that deletes agenda items deletes their notes too (no ON DELETE CASCADE)") {
            val deleters = files.filter { SourceScan.blank(it.readText()).contains("AgendaItemTable.deleteWhere") }
            (deleters.size >= 2) shouldBe true
            deleters.forEach { file ->
                withClue("${file.name} deletes agenda items") {
                    SourceScan.blank(file.readText()).contains("MeetingPreparationNoteStore.deleteAllForItemInTx") shouldBe true
                }
            }
        }

        test("IProtocolDraftService: the two note methods are the LAST two (Kilua numbers routes by declaration order)") {
            val source = SourceScan.blank(sharedSource("IProtocolDraftService.kt").readText())
            val methods = Regex("""suspend fun (\w+)""").findAll(source).map { it.groupValues[1] }.toList()
            methods.takeLast(2) shouldBe listOf("listMeetingPreparationNotes", "saveMeetingPreparationNote")
            methods.take(4) shouldBe
                listOf("getMeetingProtocolDraft", "saveMeetingProtocolBlock", "addMeetingProtocolTask", "removeMeetingProtocolTask")
        }

        test("the note writes go through the version check: the update and delete of the store are compare-and-set on the version") {
            val store = code("MeetingPreparationNoteStore.kt")
            store.contains("MeetingPreparationNoteTable.version eq expectedVersion") shouldBe true
        }
    })
