package network.lapis.cloud.server.notice

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File

/** V1.9.396 -- each new table and the two switches have exactly one writer. */
class NotificationWriterTripwireTest :
    FunSpec({
        val root =
            File("src/main/kotlin/network/lapis/cloud/server")
                .let { if (it.exists()) it else File("lapis-server/src/main/kotlin/network/lapis/cloud/server") }
        val sources =
            root
                .walkTopDown()
                .filter { it.extension == "kt" }
                .map { it.name to it.readText() }
                .toList()

        fun writers(pattern: String) =
            sources
                .filter { (_, text) -> Regex(pattern).containsMatchIn(text) }
                .map { it.first }
                .toSet()

        fun tableWriters(table: String) = writers("""\b$table\s*\.\s*(insert|insertIgnore|batchInsert|update|upsert|deleteWhere)\b""")

        test("notice_delivery, member_notification_setting and meeting_rsvp are written only by their stores") {
            tableWriters("NoticeDeliveryTable") shouldBe setOf("NoticeDeliveryStore.kt")
            tableWriters("MemberNotificationSettingTable") shouldBe setOf("NotificationSettings.kt")
            tableWriters("MeetingRsvpTable") shouldBe setOf("MeetingRsvpStore.kt")
        }

        test("the notice switches are written only by NotificationSwitch") {
            writers("""it\[\s*(OrganizationSettingsTable\.)?(decisionNoticesEnabled|appointmentRemindersEnabled)\s*]\s*=""") shouldBe
                emptySet()
            writers("""OrganizationSettingsTable\.(decisionNoticesEnabled|appointmentRemindersEnabled),""") shouldBe
                setOf("NotificationSwitch.kt")
        }
    })
