package network.lapis.cloud.server.mail

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.DeliveryStatus

/** V1.9.388 -- the kinds of notice around administrator access to private data (see [PrivateDataAccessTexts]). */
enum class PrivateDataAccessNotice {
    DSGVO_EXPORT_ABOUT_YOU,
    BACKUP_EXPORTED,
    BACKUP_EXPORT_FAILED,

    /** A keyless instance exported WITHOUT private content: the private texts are not in the bundle at all. */
    BACKUP_EXPORTED_OMITTED,
    BACKUP_EXPORT_FAILED_OMITTED,
    RESTORE_DONE,
    RESTORE_FAILED,
    RESTORE_REQUESTED,
    RESTORE_APPROVED,
    RESTORE_REJECTED,
    STEP_UP_LOCKED,
}

/**
 * V1.9.388 -- sends one [PrivateDataAccessNotice] to one address. Fire-and-forget like the other mailers; a notice names the actor (display name)
 * and the instant, never contents. A failure to send never fails the action it reports.
 */
interface PrivateDataAccessMailer {
    fun send(
        email: String,
        notice: PrivateDataAccessNotice,
        actorName: String,
        occurredAt: LocalDateTime,
    ): DeliveryStatus
}

/** Drops every notice -- the default of the many test call sites that do not care. */
object NoOpPrivateDataAccessMailer : PrivateDataAccessMailer {
    override fun send(
        email: String,
        notice: PrivateDataAccessNotice,
        actorName: String,
        occurredAt: LocalDateTime,
    ): DeliveryStatus = DeliveryStatus.SENT
}

/** Thin adapter over [MailDispatcher]; see [PrivateDataAccessMailer]. */
class SmtpPrivateDataAccessMailer(
    private val dispatcher: MailDispatcher,
    private val branding: MailBranding,
    private val mailLanguage: () -> String = { "de" },
) : PrivateDataAccessMailer {
    override fun send(
        email: String,
        notice: PrivateDataAccessNotice,
        actorName: String,
        occurredAt: LocalDateTime,
    ): DeliveryStatus {
        val mail =
            MailTemplates.privateDataAccess(
                notice = notice,
                actorName = actorName,
                occurredAt = occurredAt,
                branding = branding,
                language = MailLanguage.instance(mailLanguage),
            )
        val accepted =
            dispatcher.enqueue(
                to = email,
                subject = mail.subject,
                plainTextBody = mail.plainText,
                htmlBody = mail.html,
                purpose = PRIVATE_DATA_ACCESS_PURPOSE_PREFIX + notice.name.lowercase().replace('_', '-'),
            )
        return if (accepted) DeliveryStatus.SENT else DeliveryStatus.FAILED
    }
}
