package network.lapis.cloud.server.notice

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.htmlEscape
import network.lapis.cloud.server.mail.outbox.OutboundMail

private val logger = KotlinLogging.logger {}

/** What happened to ONE attempt to hand a notice mail to the durable outbox. */
internal enum class NoticeSendOutcome { ACCEPTED, TRANSIENT, INVALID_ADDRESS }

/** The worker's only way out to the mail system. Must never throw. */
internal fun interface NoticeMailSender {
    fun send(
        to: String,
        subject: String,
        bodyText: String,
        purpose: String,
    ): NoticeSendOutcome
}

internal object NoMailNoticeSender : NoticeMailSender {
    override fun send(
        to: String,
        subject: String,
        bodyText: String,
        purpose: String,
    ): NoticeSendOutcome = NoticeSendOutcome.TRANSIENT
}

/**
 * Adapter over [MailDispatcher], same shape as the invitation sender: one mail per recipient, the address is not logged, written
 * synchronously into the durable outbox. Called by the worker on its own thread with no transaction open.
 */
internal class MailDispatcherNoticeSender(
    private val dispatcher: MailDispatcher,
) : NoticeMailSender {
    override fun send(
        to: String,
        subject: String,
        bodyText: String,
        purpose: String,
    ): NoticeSendOutcome {
        if (to.length > MAX_ADDRESS || '@' !in to || to.any { it.isWhitespace() || it.isISOControl() }) {
            return NoticeSendOutcome.INVALID_ADDRESS
        }
        val html = bodyText.split("\n\n").joinToString("") { block -> "<p>" + htmlEscape(block).replace("\n", "<br>") + "</p>" }
        val accepted =
            try {
                runBlocking {
                    dispatcher.enqueueDurable(
                        OutboundMail(
                            to = to,
                            subject = subject,
                            plainTextBody = bodyText,
                            htmlBody = html,
                            purpose = purpose,
                            logRecipient = false,
                        ),
                    )
                }
            } catch (e: Exception) {
                logger.warn { "notice enqueue failed: ${e::class.simpleName}" }
                false
            }
        return if (accepted) NoticeSendOutcome.ACCEPTED else NoticeSendOutcome.TRANSIENT
    }

    private companion object {
        const val MAX_ADDRESS = 254
    }
}
