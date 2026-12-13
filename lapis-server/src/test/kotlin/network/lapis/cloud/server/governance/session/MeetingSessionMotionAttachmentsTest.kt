package network.lapis.cloud.server.governance.session

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MotionAttachmentTable
import network.lapis.cloud.server.governance.attachments.MotionAttachmentStore
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.369 -- the attachment links of a motion in the session view: an active member gets them, a seat holder who is no active member
 * gets none (the download route would answer 404 for every link).
 */
class MeetingSessionMotionAttachmentsTest :
    FunSpec({
        val fx = SessionFixture()
        val attachmentIds = mutableListOf<Uuid>()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec {
            transaction { MotionAttachmentTable.deleteWhere { id inList attachmentIds } }
            fx.cleanup()
        }

        fun SessionScene.hang(
            motionId: Uuid,
            fileName: String,
        ) {
            val attachmentId = Uuid.random()
            attachmentIds += attachmentId
            transaction {
                MotionAttachmentStore.insertPendingInTx(
                    attachmentId = attachmentId,
                    uploader = participant.memberId,
                    storageKey = "motion/${participant.memberId}/$attachmentId.bin",
                    fileName = fileName,
                    nameKey = fileName.lowercase(),
                    mimeType = "application/pdf",
                    textCharset = null,
                    sizeBytes = 3,
                    sha256 = "0".repeat(64),
                    createdAt = LocalDateTime(2026, 2, 1, 0, 0),
                )
                MotionAttachmentStore.attachPendingInTx(ids = listOf(attachmentId), uploader = participant.memberId, motionId = motionId)
            }
        }

        test("an active member sees the attachment links of an attached motion, in every role") {
            val s = fx.scene()
            val motion = s.attachedMotion(motions = s.motionOps())
            s.hang(motionId = motion, fileName = "Entwurf.pdf")
            listOf(s.lead, s.minutes, s.participant).forEach { caller ->
                val state = s.ops.getState(current = caller, roomId = s.roomId)!!
                val motionView = state.agendaMotions.single()
                motionView.attachments.map { it.fileName } shouldBe listOf("Entwurf.pdf")
            }
        }

        test("a seat holder who is no active member gets an empty attachment list") {
            val s = fx.scene()
            val motion = s.attachedMotion(motions = s.motionOps())
            s.hang(motionId = motion, fileName = "Intern.pdf")
            val before = s.ops.getState(current = s.participant, roomId = s.roomId)!!
            val beforeView = before.agendaMotions.single()
            beforeView.attachments.size shouldBe 1
            transaction { MemberTable.update({ MemberTable.id eq s.participant.memberId }) { it[status] = MemberStatus.FRIEND } }
            val after = s.ops.getState(current = s.participant, roomId = s.roomId)!!
            val seen = after.agendaMotions.single()
            seen.attachments shouldBe emptyList()
            seen.title shouldBe "MSX Antrag"
        }
    })
