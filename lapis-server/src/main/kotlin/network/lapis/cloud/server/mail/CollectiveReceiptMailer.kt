package network.lapis.cloud.server.mail

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.head
import kotlinx.html.html
import kotlinx.html.p
import kotlinx.html.stream.createHTML
import kotlinx.html.title
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.400 -- tells a donor that the collective receipt is ready. Fire-and-forget, called only AFTER the transaction that marked the receipt
 * as queued has committed. Tests use a recorder and never send anything.
 */
interface CollectiveReceiptMailer {
    /** False when [enqueue] would drop the mail. The caller must then not record a receipt as notified. */
    val isConfigured: Boolean

    fun enqueue(
        toEmail: String,
        receiptId: Uuid,
        calendarYear: Int,
    )
}

object NoOpCollectiveReceiptMailer : CollectiveReceiptMailer {
    override val isConfigured: Boolean = false

    override fun enqueue(
        toEmail: String,
        receiptId: Uuid,
        calendarYear: Int,
    ) = Unit
}

/** The wording in the eight supported languages (translations by the model, NOT reviewed by native speakers). */
internal data class CollectiveReceiptMailTexts(
    val subject: String,
    val sentence: String,
    val linkIntro: String,
) {
    companion object {
        fun forLanguage(language: String?): CollectiveReceiptMailTexts = ALL.getValue(MembershipDecisionTexts.normalize(language))

        private val ALL: Map<String, CollectiveReceiptMailTexts> =
            mapOf(
                "de" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: Ihre Sammelbestätigung",
                        sentence = "Ihre Sammelbestätigung über Geldzuwendungen für das Jahr {year} steht bereit.",
                        linkIntro = "Sie finden sie nach der Anmeldung unter „Meine Daten“:",
                    ),
                "en" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: your collective receipt",
                        sentence = "Your collective donation receipt for the year {year} is ready.",
                        linkIntro = "You will find it after signing in under \"My data\":",
                    ),
                "es" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: su certificado colectivo",
                        sentence = "Su certificado colectivo de donaciones del año {year} está disponible.",
                        linkIntro = "Lo encontrará, tras iniciar sesión, en «Mis datos»:",
                    ),
                "fr" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand} : votre attestation groupée",
                        sentence = "Votre attestation groupée de dons pour l'année {year} est disponible.",
                        linkIntro = "Vous la trouverez, après connexion, sous « Mes données » :",
                    ),
                "it" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: la Sua attestazione cumulativa",
                        sentence = "La Sua attestazione cumulativa delle donazioni per l'anno {year} è disponibile.",
                        linkIntro = "La trova, dopo l'accesso, in «I miei dati»:",
                    ),
                "nl" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: uw verzamelbevestiging",
                        sentence = "Uw verzamelbevestiging van giften voor het jaar {year} staat klaar.",
                        linkIntro = "U vindt deze na het inloggen onder „Mijn gegevens”:",
                    ),
                "pl" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: Twoje zbiorcze potwierdzenie",
                        sentence = "Zbiorcze potwierdzenie darowizn za rok {year} jest gotowe.",
                        linkIntro = "Znajdziesz je po zalogowaniu w sekcji „Moje dane”:",
                    ),
                "ru" to
                    CollectiveReceiptMailTexts(
                        subject = "{brand}: ваше сводное подтверждение",
                        sentence = "Сводное подтверждение пожертвований за {year} год готово.",
                        linkIntro = "После входа вы найдёте его в разделе «Мои данные»:",
                    ),
            )
    }
}

class SmtpCollectiveReceiptMailer(
    private val dispatcher: MailDispatcher,
    private val branding: MailBranding,
    private val mailConfigured: Boolean,
    private val brandTitle: String,
    private val mailLanguage: () -> String = { "de" },
) : CollectiveReceiptMailer {
    override val isConfigured: Boolean get() = mailConfigured

    override fun enqueue(
        toEmail: String,
        receiptId: Uuid,
        calendarYear: Int,
    ) {
        if (!mailConfigured) {
            logger.info { "collective receipt notice skipped (SMTP not configured): receiptId=$receiptId" }
            return
        }
        val texts = CollectiveReceiptMailTexts.forLanguage(MailLanguage.instance(mailLanguage))
        val subject = texts.subject.replace("{brand}", MailTemplates.sanitizeSubjectFragment(brandTitle))
        val sentence = texts.sentence.replace("{year}", calendarYear.toString())
        val link = "${branding.publicBaseUrl.trimEnd('/')}/app#/dsgvo-rights"
        val plainText = "$sentence\n\n${texts.linkIntro}\n$link\n\n$brandTitle"
        val html =
            createHTML().html {
                head { title { +subject } }
                body {
                    p { +sentence }
                    p { +texts.linkIntro }
                    p { a(href = link) { +link } }
                    p { +brandTitle }
                }
            }
        dispatcher.enqueue(
            to = toEmail,
            subject = subject,
            plainTextBody = plainText,
            htmlBody = html,
            purpose = COLLECTIVE_RECEIPT_PURPOSE,
            logRecipient = false,
        )
    }
}
