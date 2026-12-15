package network.lapis.cloud.server.governance.invitation

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.mail.MEETING_INVITATION_PURPOSE
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.htmlEscape
import network.lapis.cloud.server.mail.outbox.OutboundMail

private val logger = KotlinLogging.logger {}

/** What happened to ONE send attempt. */
enum class InvitationSendOutcome {
    /** The mail row was REALLY inserted into the durable mail outbox (it will be sent and retried from there; it survives a restart). */
    ACCEPTED,

    /** Not accepted right now (queue saturated, relay unreachable): worth another attempt later. */
    TRANSIENT,

    /** Refused for good (e.g. the address is rejected): another attempt would not help. */
    PERMANENT,

    /** The address itself is unusable. */
    INVALID_ADDRESS,
}

/** The worker's only way out to the mail system. Must never throw (an exception is treated as [InvitationSendOutcome.TRANSIENT]). */
fun interface MeetingInvitationMailSender {
    fun send(
        to: String,
        subject: String,
        bodyText: String,
    ): InvitationSendOutcome
}

/** Not configured (no SMTP / no durable outbox): nothing can be sent, every attempt is transient; the switch cannot be turned on in this state. */
object NoMailConfiguredInvitationSender : MeetingInvitationMailSender {
    override fun send(
        to: String,
        subject: String,
        bodyText: String,
    ): InvitationSendOutcome = InvitationSendOutcome.TRANSIENT
}

/**
 * Adapter over [MailDispatcher]: one mail per recipient (nobody sees the other addresses), the recipient address is not logged. The mail is
 * written SYNCHRONOUSLY into the durable outbox ([MailDispatcher.enqueueDurable]); [InvitationSendOutcome.ACCEPTED] means the row exists in the
 * database. A full outbox, a database failure or a missing durable outbox is [InvitationSendOutcome.TRANSIENT] -- never a false "accepted".
 * Called by the worker on a blocking thread with no transaction open.
 */
class MailDispatcherInvitationSender(
    private val dispatcher: MailDispatcher,
) : MeetingInvitationMailSender {
    override fun send(
        to: String,
        subject: String,
        bodyText: String,
    ): InvitationSendOutcome {
        if (to.length > MAX_ADDRESS ||
            '@' !in to ||
            to.any { it.isWhitespace() || it.isISOControl() }
        ) {
            return InvitationSendOutcome.INVALID_ADDRESS
        }
        val html =
            bodyText
                .split("\n\n")
                .joinToString("") { block -> "<p>" + htmlEscape(block).replace("\n", "<br>") + "</p>" }
        val accepted =
            try {
                runBlocking {
                    dispatcher.enqueueDurable(
                        OutboundMail(
                            to = to,
                            subject = subject,
                            plainTextBody = bodyText,
                            htmlBody = html,
                            purpose = MEETING_INVITATION_PURPOSE,
                            logRecipient = false,
                        ),
                    )
                }
            } catch (e: Exception) {
                logger.warn { "meeting invitation enqueue failed: ${e::class.simpleName}" }
                false
            }
        return if (accepted) InvitationSendOutcome.ACCEPTED else InvitationSendOutcome.TRANSIENT
    }

    private companion object {
        const val MAX_ADDRESS = 254
    }
}
