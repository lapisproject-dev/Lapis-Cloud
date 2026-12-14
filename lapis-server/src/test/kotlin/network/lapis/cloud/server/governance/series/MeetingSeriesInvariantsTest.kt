package network.lapis.cloud.server.governance.series

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.backup.RestoreIncompleteException
import network.lapis.cloud.server.backup.withMeetingSeriesSwitchOff
import network.lapis.cloud.server.mail.MailBranding
import network.lapis.cloud.server.mail.MailTemplates
import network.lapis.cloud.server.mail.MeetingInvitationReminderNotification
import java.io.File
import kotlin.uuid.Uuid

/** V1.9.372 -- structural guards: the switch has ONE writer, a restore forces it off, the reminder text exists in all eight languages and is free of gendering. */
class MeetingSeriesInvariantsTest :
    FunSpec({
        fun sourceRoot(): File {
            var dir: File? = File("").absoluteFile
            while (dir != null && !File(dir, "lapis-server/src/main/kotlin").isDirectory) dir = dir.parentFile
            return File(dir ?: File("").absoluteFile, "lapis-server/src/main/kotlin")
        }

        test("tripwire: only MeetingSeriesSwitch writes organization_settings.meeting_series_enabled") {
            val writers =
                sourceRoot()
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && "/db/generated/" !in it.path }
                    .filter {
                        Regex(
                            """OrganizationSettingsTable\.meetingSeriesEnabled\]\s*=|\bit\[meetingSeriesEnabled\]\s*=""",
                        ).containsMatchIn(it.readText())
                    }.map { it.name }
                    .toList()
            writers shouldBe listOf("MeetingSeriesSwitch.kt")
        }

        test("restore: the switch of a restored row is always written off, a non-boolean is refused") {
            withMeetingSeriesSwitchOff(
                JsonObject(mapOf("meeting_series_enabled" to JsonPrimitive(true))),
            )["meeting_series_enabled"] shouldBe
                JsonPrimitive(false)
            withMeetingSeriesSwitchOff(JsonObject(emptyMap()))["meeting_series_enabled"] shouldBe JsonPrimitive(false)
            shouldThrow<RestoreIncompleteException> {
                withMeetingSeriesSwitchOff(JsonObject(mapOf("meeting_series_enabled" to JsonPrimitive("yes"))))
            }
        }

        test("the reminder mail exists in all eight languages, names no person, is free of gendering and a missing language falls back") {
            val note =
                MeetingInvitationReminderNotification(
                    meetingId = Uuid.random(),
                    committeeName = "Vorstand",
                    scheduledAt = LocalDateTime(2027, 1, 5, 19, 0),
                    noticeDeadline = LocalDate(2026, 12, 29),
                    today = LocalDate(2026, 12, 26),
                    recipientEmails = listOf("x@example.org"),
                )
            val branding = MailBranding(fromDisplayName = "Lapis", replyTo = null, publicBaseUrl = "https://example.org")
            val subjects = mutableSetOf<String>()
            listOf("de", "en", "fr", "es", "it", "pl", "ru", "nl", "xx").forEach { lang ->
                val mail =
                    MailTemplates.meetingInvitationReminder(
                        notification = note,
                        brandTitle = "Lapis",
                        branding = branding,
                        language = lang,
                    )
                subjects += mail.subject
                listOf(mail.subject, mail.plainText, mail.html).forEach { text ->
                    if (text != mail.subject) text shouldContain "Vorstand"
                    text shouldNotContain "x@example.org"
                    Regex("""\w[*:_/]innen|\*in\b|:in\b""").containsMatchIn(text) shouldBe false
                    Regex("""\{[a-z]+\}""").containsMatchIn(text) shouldBe false
                }
            }
            (subjects.size >= 2) shouldBe true
        }
    })
