package network.lapis.cloud.server.governance.invitation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.backup.RestoreIncompleteException
import network.lapis.cloud.server.backup.withMeetingInvitationSwitchesFailClosed
import network.lapis.cloud.server.mail.MEETING_INVITATION_PURPOSE
import network.lapis.cloud.server.mail.MailPurpose
import network.lapis.cloud.server.mail.budget.MailLane
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import java.io.File

/** V1.9.374 -- structural guards: one writer of the switch columns, a restore forces the mail off, the text is bounded and clean, the purpose is bulk. */
class MeetingInvitationInvariantsTest :
    FunSpec({
        fun sourceRoot(): File {
            var dir: File? = File("").absoluteFile
            while (dir != null && !File(dir, "lapis-server/src/main/kotlin").isDirectory) dir = dir.parentFile
            return File(dir ?: File("").absoluteFile, "lapis-server/src/main/kotlin")
        }

        test("tripwire: only MeetingInvitationMailSwitch writes the switch and the acknowledgement columns") {
            val writers =
                sourceRoot()
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && "/db/generated/" !in it.path }
                    .filter {
                        Regex(
                            """OrganizationSettingsTable\.meetingInvitation\w+\]\s*=|\bit\[meetingInvitation(MailEnabled|StatuteAckAt|StatuteAckBy)\]\s*=""",
                        ).containsMatchIn(it.readText())
                    }.map { it.name }
                    .toList()
            writers shouldBe listOf("MeetingInvitationMailSwitch.kt")
        }

        test("tripwire: a dispatch row is inserted in exactly one place (insertDispatch), manual and automatic alike") {
            val sites =
                sourceRoot()
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && "/db/generated/" !in it.path }
                    .flatMap { f -> Regex("""MeetingInvitationDispatchTable\s*\.insert\b""").findAll(f.readText()).map { f.name } }
                    .toList()
            sites shouldBe listOf("MeetingInvitationDispatcher.kt")
        }

        test("tripwire: the sender is never called from inside a transaction block of the worker") {
            val text = File(sourceRoot(), "network/lapis/cloud/server/governance/invitation/MeetingInvitationMailWorker.kt").readText()
            // the only call site is in handle(), after the verdict transaction has returned
            Regex("""sender\.send\(""").findAll(text).count() shouldBe 1
            val before = text.substringBefore("sender.send(")
            val lastTx = before.lastIndexOf("transaction {")
            val afterTx = before.substring(lastTx)
            // the transaction opened last before the send call has been closed again (a "when (verdict)" follows its end)
            afterTx.contains("when (verdict)") shouldBe true
        }

        test("restore: the mail switch of a restored row is always written off, a non-boolean is refused") {
            withMeetingInvitationSwitchesFailClosed(
                JsonObject(mapOf("meeting_invitation_mail_enabled" to JsonPrimitive(true))),
            )["meeting_invitation_mail_enabled"] shouldBe
                JsonPrimitive(false)
            withMeetingInvitationSwitchesFailClosed(JsonObject(emptyMap()))["meeting_invitation_mail_enabled"] shouldBe JsonPrimitive(false)
            shouldThrow<RestoreIncompleteException> {
                withMeetingInvitationSwitchesFailClosed(JsonObject(mapOf("meeting_invitation_mail_enabled" to JsonPrimitive("yes"))))
            }
        }

        test("tripwire: only InvitationConsentSwitch writes the consent switches, only InvitationConsentStore writes the ledger") {
            fun writers(pattern: Regex) =
                sourceRoot()
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && "/db/generated/" !in it.path }
                    .filter { pattern.containsMatchIn(it.readText()) }
                    .map { it.name }
                    .toList()
            writers(Regex("""\bit\[meetingInvitationConsent(Required|OnlineAccepted)\]\s*=""")) shouldBe
                listOf("InvitationConsentSwitch.kt")
            writers(Regex("""MemberInvitationMailConsentTable\s*\.(insert|update|upsert|replace)\b""")) shouldBe
                listOf("InvitationConsentStore.kt")
            // rows are removed only by the DSGVO erasure of their subject
            writers(Regex("""MemberInvitationMailConsentTable\s*\.delete""")) shouldBe listOf("GovernancePersonalData.kt")
        }

        test("restore: the consent switches of a restored row are fail-closed") {
            val written =
                withMeetingInvitationSwitchesFailClosed(
                    JsonObject(
                        mapOf(
                            "meeting_invitation_consent_required" to JsonPrimitive(false),
                            "meeting_invitation_consent_online_accepted" to JsonPrimitive(true),
                        ),
                    ),
                )
            written["meeting_invitation_consent_required"] shouldBe JsonPrimitive(true)
            written["meeting_invitation_consent_online_accepted"] shouldBe JsonPrimitive(false)
            listOf("meeting_invitation_consent_required", "meeting_invitation_consent_online_accepted").forEach { column ->
                shouldThrow<RestoreIncompleteException> {
                    withMeetingInvitationSwitchesFailClosed(JsonObject(mapOf(column to JsonPrimitive("yes"))))
                }
            }
        }

        test("the purpose is registered in the BULK lane") {
            MailPurpose.isKnown(MEETING_INVITATION_PURPOSE) shouldBe true
            MailPurpose.policyFor(MEETING_INVITATION_PURPOSE).lane shouldBe MailLane.BULK
        }

        test(
            "text: control characters and line breaks of the free text never reach the subject, the subject is bounded, nobody is gendered",
        ) {
            val content =
                MeetingInvitationTexts.Content(
                    committeeName = "Vorstand\r\nBcc: x@evil.example",
                    title = "Sitzung\r\nBcc: evil@example.org " + "x".repeat(400),
                    scheduledAt = LocalDateTime(2030, 5, 4, 19, 0),
                    location = "Saal\u0000 1",
                    format = MeetingFormat.HYBRID,
                    agenda = listOf("TOP\n1"),
                    link = "https://lapis.example/app#/meetings/1",
                )
            for (lang in listOf("de", "en", "fr")) {
                for (kind in MeetingInvitationDispatchKind.entries) {
                    val subject = MeetingInvitationTexts.subject(kind = kind, content = content, language = lang)
                    subject shouldNotContain "\n"
                    subject shouldNotContain "\r"
                    (subject.length <= MeetingInvitationTexts.MAX_SUBJECT) shouldBe true
                    val body = MeetingInvitationTexts.body(kind = kind, content = content, language = lang)
                    body shouldNotContain "\u0000"
                    body shouldNotContain "Vorstand\r"
                    listOf("*innen", ":innen", "_innen", "/innen").forEach { body shouldNotContain it }
                }
            }
            MeetingInvitationTexts
                .subject(
                    kind = MeetingInvitationDispatchKind.INITIAL,
                    content = content,
                    language = "de",
                ).startsWith("Einladung") shouldBe
                true
            MeetingInvitationTexts
                .subject(
                    kind = MeetingInvitationDispatchKind.INITIAL,
                    content = content,
                    language = "en",
                ).startsWith("Invitation") shouldBe
                true
        }
    })
