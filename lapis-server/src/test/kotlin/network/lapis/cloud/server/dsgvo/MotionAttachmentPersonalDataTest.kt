package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MotionAttachmentTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.governance.attachments.MotionAttachmentStore
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MotionStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import kotlin.uuid.Uuid

/**
 * V1.9.369 -- Art. 15 export and Art. 17 erasure of the motion attachments: metadata-only export; pending uploads are deleted in every
 * mode, submitted ones (part of a motion visible to all members, like `motion.text`) only under HARD_DELETE_WHERE_UNCONSTRAINED -- rows
 * AND files.
 */
class MotionAttachmentPersonalDataTest :
    FunSpec({
        val members = mutableListOf<Uuid>()
        val committeeId = Uuid.random()
        val storageRoot = File(System.getenv("LAPIS_DOCUMENT_STORAGE_ROOT") ?: "build/document-storage")

        beforeSpec {
            DatabaseConfig.connect()
            transaction {
                CommitteeTable.insert {
                    it[id] = committeeId
                    it[name] = "Motion attachment DSGVO test $committeeId"
                    it[type] = CommitteeType.GENERAL_ASSEMBLY
                    it[description] = "Test"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
            }
        }
        afterSpec {
            transaction {
                MotionAttachmentTable.deleteWhere { uploaderId inList members }
                MotionTable.deleteWhere { submitterMemberId inList members }
                CommitteeTable.deleteWhere { CommitteeTable.id eq committeeId }
                MemberTable.deleteWhere { MemberTable.id inList members }
            }
            members.forEach { storageRoot.resolve("motion/$it").deleteRecursively() }
        }

        fun newMember(): Uuid {
            val memberId = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[id] = memberId
                    it[displayName] = "Motion Attachment DSGVO"
                    it[email] = "motion-attachment-dsgvo-$memberId@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2020, 1, 1)
                    it[membershipTierId] = null
                }
            }
            members += memberId
            return memberId
        }

        /** An upload of [uploader]; with [submitted] it hangs on a fresh motion of the same member. Returns its storage key. */
        fun upload(
            uploader: Uuid,
            name: String,
            submitted: Boolean,
        ): String {
            val attachmentId = Uuid.random()
            val key = "motion/$uploader/$attachmentId.bin"
            storageRoot.resolve(key).also { it.parentFile.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3))
            transaction {
                MotionAttachmentStore.insertPendingInTx(
                    attachmentId = attachmentId,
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
                if (submitted) {
                    val motionId = Uuid.random()
                    MotionTable.insert {
                        it[id] = motionId
                        it[targetCommitteeId] = committeeId
                        it[title] = "Antrag"
                        it[rationale] = "R"
                        it[text] = "T"
                        it[submitterMemberId] = uploader
                        it[status] = MotionStatus.SUBMITTED
                        it[submittedAt] = LocalDateTime(2026, 2, 1, 0, 0)
                        it[reviewedBy] = null
                        it[reviewedAt] = null
                        it[reviewNote] = null
                        it[meetingId] = null
                        it[agendaItemId] = null
                        it[resolutionId] = null
                        it[withdrawnAt] = null
                        it[amendsMotionId] = null
                        it[currentText] = null
                    }
                    MotionAttachmentStore.attachPendingInTx(ids = listOf(attachmentId), uploader = uploader, motionId = motionId)
                }
            }
            return key
        }

        fun rowExists(key: String): Boolean =
            transaction { MotionAttachmentTable.selectAll().where { MotionAttachmentTable.storageKey eq key }.count() } > 0

        test("the contributor is registered and covers the table") {
            (MotionAttachmentPersonalData in PersonalDataRegistry.contributors) shouldBe true
            MotionAttachmentPersonalData.coveredTables.contains(MotionAttachmentTable) shouldBe true
        }

        test("export lists the member's own attachments with state and metadata only, never the file or its key") {
            val me = newMember()
            val other = newMember()
            upload(me, "eingereicht.pdf", submitted = true)
            upload(me, "wartend.pdf", submitted = false)
            upload(other, "fremd.pdf", submitted = true)
            val entries = transaction { MotionAttachmentPersonalData.exportMember(me) }.jsonObject["motionAttachments"]!!.jsonArray
            entries.map { it.jsonObject["fileName"]!!.jsonPrimitive.content }.toSet() shouldBe setOf("eingereicht.pdf", "wartend.pdf")
            entries.associate {
                it.jsonObject["fileName"]!!.jsonPrimitive.content to it.jsonObject["state"]!!.jsonPrimitive.content
            } shouldBe
                mapOf("eingereicht.pdf" to "SUBMITTED", "wartend.pdf" to "PENDING")
            entries.forEach { entry ->
                entry.jsonObject.keys.none { it.contains("storage", ignoreCase = true) || it.contains("sha", ignoreCase = true) } shouldBe
                    true
            }
        }

        test("default mode: pending uploads are deleted (row and file), submitted attachments stay") {
            val me = newMember()
            val submittedKey = upload(me, "bleibt.pdf", submitted = true)
            val pendingKey = upload(me, "geht.pdf", submitted = false)
            val outcome =
                transaction {
                    MotionAttachmentPersonalData.eraseMember(
                        memberId = me,
                        mode = ErasureMode.ANONYMIZE,
                    )
                }.single { it.table == "motion_attachment" }
            outcome.rowsDeleted shouldBe 1
            outcome.rowsRetained shouldBe 1
            rowExists(pendingKey) shouldBe false
            storageRoot.resolve(pendingKey).exists() shouldBe false
            rowExists(submittedKey) shouldBe true
            storageRoot.resolve(submittedKey).exists() shouldBe true
        }

        test("HARD_DELETE: every own upload goes (rows AND files), other members' attachments stay") {
            val me = newMember()
            val other = newMember()
            val mine = upload(me, "meins.pdf", submitted = true)
            val minePending = upload(me, "meins-wartend.pdf", submitted = false)
            val theirs = upload(other, "deins.pdf", submitted = true)
            val outcome =
                transaction {
                    MotionAttachmentPersonalData.eraseMember(memberId = me, mode = ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED)
                }.single { it.table == "motion_attachment" }
            outcome.rowsDeleted shouldBe 2
            outcome.rowsRetained shouldBe 0
            listOf(mine, minePending).forEach {
                rowExists(it) shouldBe false
                storageRoot.resolve(it).exists() shouldBe false
            }
            rowExists(theirs) shouldBe true
            storageRoot.resolve(theirs).exists() shouldBe true
        }
    })
