package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.governance.session.noteOps
import network.lapis.cloud.server.governance.session.scene
import network.lapis.cloud.server.governance.session.write
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * V1.9.387 -- Art. 15 export and Art. 17 erasure of the preparation notes: the export lists metadata and NEVER the text (an administrator may
 * request somebody's export, and must not read a note that way); the erasure removes only the reference to the person, in both modes.
 */
class MeetingPreparationNotePersonalDataTest :
    FunSpec({
        val fx = SessionFixture()
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec { fx.cleanup() }

        test("the contributor is registered and covers the table") {
            (MeetingPreparationNotePersonalData in PersonalDataRegistry.contributors) shouldBe true
            MeetingPreparationNotePersonalData.coveredTables.contains(MeetingPreparationNoteTable) shouldBe true
        }

        test("export: only a count of the notes the member wrote last, no text or metadata; a colleague's note is not listed") {
            val s = fx.scene()
            val n = fx.noteOps()
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "GEHEIMER-NOTIZTEXT-EINS").saved shouldBe true
            n.write(s = s, who = s.minutes, itemIndex = 1, expectedVersion = 0, body = "GEHEIMER-NOTIZTEXT-ZWEI").saved shouldBe true
            val export = transaction { MeetingPreparationNotePersonalData.exportMember(s.lead.memberId) }
            export.toString() shouldNotContain "GEHEIMER-NOTIZTEXT"
            export.jsonObject["meetingPreparationNoteCount"]!!.jsonPrimitive.content shouldBe "1"
            // an administrator may request this export: no length, time, Sitzung or agenda item may leak
            export.keys shouldBe setOf("meetingPreparationNoteCount")
            export.toString() shouldNotContain "TOP 1"
            export.toString() shouldNotContain "characterCount"
            export.toString() shouldNotContain "updatedAt"
        }

        test("erasure sets last_author_member_id to NULL and keeps the text, in BOTH modes") {
            ErasureMode.entries.forEach { mode ->
                val s = fx.scene()
                fx.noteOps().write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "bleibt-$mode").saved shouldBe true
                val outcome =
                    transaction { MeetingPreparationNotePersonalData.eraseMember(memberId = s.lead.memberId, mode = mode) }
                        .single { it.table == "meeting_preparation_note" }
                outcome.rowsAnonymized shouldBe 1
                outcome.rowsDeleted shouldBe 0
                val row =
                    transaction {
                        MeetingPreparationNoteTable.selectAll().where { MeetingPreparationNoteTable.meetingId eq s.meetingId }.single()
                    }
                row[MeetingPreparationNoteTable.lastAuthorMemberId] shouldBe null
                row[MeetingPreparationNoteTable.body] shouldBe "bleibt-$mode"
                // a second erasure finds nothing left to do
                transaction { MeetingPreparationNotePersonalData.eraseMember(memberId = s.lead.memberId, mode = mode) }
                    .single()
                    .rowsAnonymized shouldBe 0
            }
        }
    })
