package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AgendaItemAttachmentTable
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.attachments.AgendaItemAttachmentStore
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import kotlin.uuid.Uuid

/**
 * V1.9.377 -- Art. 15 export and Art. 17 erasure of the agenda item attachments: metadata-only export; the files stay in the normal mode
 * (a Sitzung document visible to all members) and go (rows AND files, own uploads only) under HARD_DELETE_WHERE_UNCONSTRAINED.
 */
class AgendaItemAttachmentPersonalDataTest :
    FunSpec({
        val members = mutableListOf<Uuid>()
        val committeeId = Uuid.random()
        val meetingId = Uuid.random()
        val itemId = Uuid.random()
        val storageRoot = File(System.getenv("LAPIS_DOCUMENT_STORAGE_ROOT") ?: "build/document-storage")

        beforeSpec {
            DatabaseConfig.connect()
            transaction {
                CommitteeTable.insert {
                    it[id] = committeeId
                    it[name] = "Agenda attachment DSGVO test $committeeId"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "Test"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
                MeetingTable.insert {
                    it[id] = meetingId
                    it[MeetingTable.committeeId] = committeeId
                    it[title] = "Sitzung"
                    it[scheduledAt] = LocalDateTime(2027, 2, 1, 18, 0)
                    it[location] = null
                    it[format] = MeetingFormat.IN_PERSON
                    it[status] = MeetingStatus.PLANNED
                    it[calledBy] = null
                    it[calledAt] = null
                    it[chairMemberId] = null
                    it[minuteTakerMemberId] = null
                    it[protocolDocumentId] = null
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
                AgendaItemTable.insert {
                    it[id] = itemId
                    it[AgendaItemTable.meetingId] = meetingId
                    it[position] = 1
                    it[title] = "Punkt"
                    it[description] = null
                    it[presenterMemberId] = null
                }
            }
        }
        afterSpec {
            transaction {
                AgendaItemAttachmentTable.deleteWhere { uploaderId inList members }
                AgendaItemTable.deleteWhere { AgendaItemTable.id eq itemId }
                MeetingTable.deleteWhere { MeetingTable.id eq meetingId }
                CommitteeTable.deleteWhere { CommitteeTable.id eq committeeId }
                MemberTable.deleteWhere { MemberTable.id inList members }
            }
            storageRoot.resolve("agenda/$itemId").deleteRecursively()
        }

        fun newMember(): Uuid {
            val memberId = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[id] = memberId
                    it[displayName] = "Agenda Attachment DSGVO"
                    it[email] = "agenda-attachment-dsgvo-$memberId@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2020, 1, 1)
                    it[membershipTierId] = null
                }
            }
            members += memberId
            return memberId
        }

        /** An upload of [uploader] on the shared item. Returns its storage key. */
        fun upload(
            uploader: Uuid,
            name: String,
        ): String {
            val attachmentId = Uuid.random()
            val key = "agenda/$itemId/$attachmentId.bin"
            storageRoot.resolve(key).also { it.parentFile.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3))
            transaction {
                AgendaItemAttachmentStore.insertInTx(
                    attachmentId = attachmentId,
                    itemId = itemId,
                    uploader = uploader,
                    storageKey = key,
                    fileName = name,
                    nameKey = name.lowercase(),
                    mimeType = "application/pdf",
                    textCharset = null,
                    sizeBytes = 3,
                    sha256 = "0".repeat(64),
                    createdAt = LocalDateTime(2026, 2, 1, 0, 0),
                )
            }
            return key
        }

        fun rowExists(key: String): Boolean =
            transaction { AgendaItemAttachmentTable.selectAll().where { AgendaItemAttachmentTable.storageKey eq key }.count() } > 0

        test("the contributor is registered and covers the table") {
            (AgendaItemAttachmentPersonalData in PersonalDataRegistry.contributors) shouldBe true
            AgendaItemAttachmentPersonalData.coveredTables.contains(AgendaItemAttachmentTable) shouldBe true
        }

        test("export lists the member's own attachments with metadata only, never the file or its key") {
            val me = newMember()
            val other = newMember()
            upload(me, "meins.pdf")
            upload(other, "fremd.pdf")
            val entries = transaction { AgendaItemAttachmentPersonalData.exportMember(me) }.jsonObject["agendaItemAttachments"]!!.jsonArray
            entries.map { it.jsonObject["fileName"]!!.jsonPrimitive.content } shouldBe listOf("meins.pdf")
            entries.forEach { entry ->
                entry.jsonObject.keys.none { it.contains("storage", ignoreCase = true) || it.contains("sha", ignoreCase = true) } shouldBe
                    true
            }
        }

        test("default mode: the attachments stay (row and file)") {
            val me = newMember()
            val key = upload(me, "bleibt.pdf")
            val outcome =
                transaction {
                    AgendaItemAttachmentPersonalData.eraseMember(memberId = me, mode = ErasureMode.ANONYMIZE)
                }.single { it.table == "agenda_item_attachment" }
            outcome.rowsDeleted shouldBe 0
            outcome.rowsRetained shouldBe 1
            rowExists(key) shouldBe true
            storageRoot.resolve(key).exists() shouldBe true
        }

        test("HARD_DELETE: every own upload goes (rows AND files), other members' attachments stay") {
            val me = newMember()
            val other = newMember()
            val mine = upload(me, "meins.pdf")
            val mine2 = upload(me, "meins2.pdf")
            val theirs = upload(other, "deins.pdf")
            val outcome =
                transaction {
                    AgendaItemAttachmentPersonalData.eraseMember(memberId = me, mode = ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED)
                }.single { it.table == "agenda_item_attachment" }
            outcome.rowsDeleted shouldBe 2
            outcome.rowsRetained shouldBe 0
            listOf(mine, mine2).forEach {
                rowExists(it) shouldBe false
                storageRoot.resolve(it).exists() shouldBe false
            }
            rowExists(theirs) shouldBe true
            storageRoot.resolve(theirs).exists() shouldBe true
        }
    })
