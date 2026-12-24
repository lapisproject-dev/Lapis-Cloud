package network.lapis.cloud.server.mail

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.datetime.LocalDateTime

class PrivateDataAccessOmittedNoticeTest :
    FunSpec({
        val branding = MailBranding(fromDisplayName = "Lapis", replyTo = null, publicBaseUrl = "https://example.org")
        val at = LocalDateTime(2027, 1, 1, 10, 0)

        fun render(
            notice: PrivateDataAccessNotice,
            language: String,
        ) = MailTemplates.privateDataAccess(notice = notice, actorName = "Admin", occurredAt = at, branding = branding, language = language)

        test("an OMITTED backup notice does not claim the private texts are encrypted in the bundle") {
            listOf("de", "en", "es", "fr", "it", "nl", "pl", "ru").forEach { lang ->
                val omitted = render(PrivateDataAccessNotice.BACKUP_EXPORTED_OMITTED, lang).plainText
                val sealed = render(PrivateDataAccessNotice.BACKUP_EXPORTED, lang).plainText
                (omitted == sealed) shouldBe false
            }
            render(PrivateDataAccessNotice.BACKUP_EXPORTED_OMITTED, "en").plainText shouldContain "not in it"
            render(PrivateDataAccessNotice.BACKUP_EXPORT_FAILED_OMITTED, "en").plainText shouldContain "not in it"
        }
    })
