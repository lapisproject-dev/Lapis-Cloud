package network.lapis.cloud.server.mail

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.372 -- reminder to the leadership that the invitation to a Sitzung of a series is due. Carries the committee name (raw; the template
 * sanitises it), the date of the Sitzung and the deadline; no agenda, no names. [recipientEmails] are already normalised, deduplicated and capped.
 */
data class MeetingInvitationReminderNotification(
    val meetingId: Uuid,
    val committeeName: String,
    val scheduledAt: LocalDateTime,
    val noticeDeadline: LocalDate,
    /** The day the reminder is sent (instance calendar): decides between "ends on" and "expired on". */
    val today: LocalDate,
    val recipientEmails: List<String>,
)

/** Fire-and-forget, never throws. Called only AFTER the transaction that marked the reminder as sent has committed. */
interface MeetingInvitationReminderMailer {
    fun sendReminder(notification: MeetingInvitationReminderNotification)
}

object NoOpMeetingInvitationReminderMailer : MeetingInvitationReminderMailer {
    override fun sendReminder(notification: MeetingInvitationReminderNotification) = Unit
}

/** Thin adapter over [MailDispatcher]; one mail per recipient (nobody sees the addresses of the others), recipients are not logged. */
class SmtpMeetingInvitationReminderMailer(
    private val dispatcher: MailDispatcher,
    private val branding: MailBranding,
    private val mailConfigured: Boolean,
    private val brandTitle: String,
    private val mailLanguage: () -> String = { "de" },
) : MeetingInvitationReminderMailer {
    override fun sendReminder(notification: MeetingInvitationReminderNotification) {
        if (!mailConfigured) {
            logger.info { "meeting invitation reminder skipped (SMTP not configured): meetingId=${notification.meetingId}" }
            return
        }
        val mail =
            MailTemplates.meetingInvitationReminder(
                notification = notification,
                brandTitle = brandTitle,
                branding = branding,
                language = MailLanguage.instance(mailLanguage),
            )
        notification.recipientEmails.forEach { email ->
            try {
                dispatcher.enqueue(
                    to = email,
                    subject = mail.subject,
                    plainTextBody = mail.plainText,
                    htmlBody = mail.html,
                    purpose = MEETING_INVITATION_REMINDER_PURPOSE,
                    logRecipient = false,
                )
            } catch (e: Exception) {
                logger.warn { "meeting invitation reminder enqueue failed: meetingId=${notification.meetingId} ${e::class.simpleName}" }
            }
        }
    }
}
