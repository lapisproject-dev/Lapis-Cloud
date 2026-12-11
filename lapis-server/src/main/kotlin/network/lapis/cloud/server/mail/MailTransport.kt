package network.lapis.cloud.server.mail

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File

private val logger = KotlinLogging.logger {}

/** Whether a failed send is worth retrying later (see [MailSendOutcome.Failed]). */
enum class MailFailureKind { TRANSIENT, PERMANENT }

/**
 * Result of one [MailTransport.send] attempt. Formgleich zu
 * `network.lapis.cloud.server.postal.PostalDispatchOutcome` (V0.4.2) -- same sealed-interface
 * shape, same "a Failed message is always short/templated, never the raw exception or the mail
 * body" discipline.
 */
sealed interface MailSendOutcome {
    data object Sent : MailSendOutcome

    /**
     * [sanitizedErrorMessage] is always a short, templated description -- typically just the
     * exception's simple class name (see [JakartaMailTransport] KDoc "Error handling"). **Never**
     * the raw exception message (an `AuthenticationFailedException` carries the SMTP server's
     * response line, which can echo the username), **never** the mail body, **never** a token.
     *
     * Welle V1.9.81 classification (all defaults keep older fakes compiling; an unknown failure is conservatively
     * [MailFailureKind.PERMANENT] -- never retried, so a mail is never sent twice on a guess):
     * - [kind] [MailFailureKind.TRANSIENT]: worth retrying later (an SMTP 4xx reply, a connection failure before anything was
     *   sent, a timeout). [MailFailureKind.PERMANENT]: do not retry (5xx, authentication, anything unknown).
     * - [smtpReplyCode] the numeric reply code when the relay gave one, else `null`.
     * - [deliveryUncertain] `true` when the connection timed out AFTER the data transfer may have begun: the relay may or may not
     *   have accepted the mail. A system mail is retried anyway (a duplicate is possible and documented); a mailing-list mail is
     *   NOT, so that it is delivered at most once.
     * - [errorClass] a closed vocabulary (`SMTP_451`, `SMTP_550`, `CONNECT`, `TIMEOUT`, `AUTH`, `UNKNOWN`, ...), filtered to
     *   `[A-Z0-9_]` and at most [MAX_ERROR_CLASS_LENGTH] characters. It is what ends up in the log and in `last_error_class`.
     */
    data class Failed(
        val sanitizedErrorMessage: String,
        val kind: MailFailureKind = MailFailureKind.PERMANENT,
        val smtpReplyCode: Int? = null,
        val deliveryUncertain: Boolean = false,
        val errorClass: String = "UNKNOWN",
        /** V1.9.361 -- the provider asked us to slow down (HTTP 429). Pauses the bulk lane like an SMTP 4xx reply; no HTTP status is ever put into [smtpReplyCode]. */
        val providerThrottled: Boolean = false,
    ) : MailSendOutcome {
        companion object {
            const val MAX_ERROR_CLASS_LENGTH = 64

            /** Reduces [raw] to the allowed alphabet and length; an empty result becomes `UNKNOWN`. */
            fun sanitizeErrorClass(raw: String): String =
                raw
                    .filter { it in 'A'..'Z' || it in '0'..'9' || it == '_' }
                    .take(MAX_ERROR_CLASS_LENGTH)
                    .ifEmpty { "UNKNOWN" }
        }
    }

    /**
     * [NoOpMailTransport]'s outcome -- deliberately distinct from [Sent] so [MailDispatcher] never
     * logs "delivered" for a mail that was never actually handed to a relay. Introduced 2026-08-21
     * (review fix, V1.2.3): before this, [NoOpMailTransport] returned [Sent], and every unconfigured
     * deployment (the default, and both piloting orgs' state at the time) logged two contradicting
     * lines back to back -- [NoOpMailTransport]'s own honest "würde gesendet -- kein SMTP
     * konfiguriert" INFO line immediately followed by [MailDispatcher]'s "Mail delivered" INFO line
     * for the very same send.
     */
    data object Skipped : MailSendOutcome
}

/**
 * Masks the local part of an email address for logging -- e.g. `max@example.org` becomes
 * `m***@example.org`. A per-request server log that pairs a recipient address with a purpose
 * (`"password-reset"`/`"friend-email-verification"`) would otherwise become a standing record of
 * who reset a password or joined as a FRIEND when, which for a political party's membership
 * system touches Art. 9 GDPR territory (see [MailDispatcher]/[NoOpMailTransport] call sites) --
 * unlike `AdminBootstrap`'s manually-invoked CLI logging, this runs on every unauthenticated
 * request. Falls back to `"***"` for a value with no `@` at all (defense-in-depth; [MailDispatcher]
 * itself does NOT validate that `to` contains an `@` -- the only check on the address shape happens
 * later, inside [JakartaMailTransport], and it only rejects embedded CR/LF, not a missing `@`. This
 * fallback is what actually keeps this function total for a malformed/empty address) so this never
 * throws on malformed input.
 *
 * **CRLF-log-injection guard (security-review fix, V1.2.3).** `RegistrationService.registerFriend`/
 * `.registerApplication` now reject a malformed `email` before it ever reaches `MemberTable` (see
 * `SmtpConfig.isValidMailboxAddress`, reused there via the shared top-level `isValidMailboxAddress`
 * in this file), but this function stays defense-in-depth regardless -- it is the last place a
 * control character could still reach a log line (a pre-existing row from before that guard
 * existed, or any future caller that forgets it). Every [Char.isISOControl] character -- not just
 * `\r`/`\n`, all of them, since `logback.xml`'s single-line pattern
 * (`%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n`) has no escaping of its own -- is
 * replaced with `?` before masking, so neither the one-character local-part prefix nor the literal
 * domain suffix can ever forge a fake log line.
 */
internal fun maskEmailForLogging(address: String): String {
    val sanitized = address.map { if (it.isISOControl()) '?' else it }.joinToString("")
    val at = sanitized.indexOf('@')
    if (at <= 0) return "***"
    return "${sanitized.take(1)}***${sanitized.substring(at)}"
}

/**
 * V1.9.232 -- one real MIME attachment of a bulk mail: the bytes stay on disk ([file]) and are streamed into the message when it is
 * written, never read into the heap. [contentType] is the SERVER-chosen type (with `; charset=...` for text), [fileName] the sanitized
 * display name. [sizeBytes] is what the database recorded (the worker checked the file against it before the first recipient).
 */
data class MailAttachment(
    val fileName: String,
    val contentType: String,
    val file: File,
    val sizeBytes: Long,
)

/**
 * Abstraction over "send exactly one email, right now". [MailDispatcher] is the only caller for
 * the single-recipient transactional mailers in this codebase ([SmtpPasswordResetMailer]/
 * [SmtpFriendVerificationMailer] never call a [MailTransport] directly, see [MailDispatcher] KDoc
 * for why -- timing-side-channel-safe fire-and-forget). Welle V1.9.7 "SuperMailer" adds a SECOND,
 * independent caller: `network.lapis.cloud.server.mail.newsletter.MailingDeliveryWorker` calls
 * [send] directly (never through [MailDispatcher]) for bulk mailing-list sends -- see that class's
 * own KDoc for why (a 64-slot single-mail queue shared with password-reset/FRIEND mail is the
 * wrong shape for a potentially-thousands-of-recipients bulk send, and would risk starving those
 * transactional mails).
 */
interface MailTransport {
    /**
     * Blocking (from the caller's perspective, a real network round-trip) send attempt of exactly
     * one message to exactly one recipient. **Never throws** -- every failure mode, including a
     * malformed [to]/[subject] and a transport-level exception, is reported as
     * [MailSendOutcome.Failed].
     */
    suspend fun send(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
    ): MailSendOutcome

    /**
     * V1.9.232 -- [send] plus real MIME attachments. The default FAILS CLOSED: a transport that does not know about attachments never
     * silently drops one (the mail would go out without the invitation it announces). With no attachments it is exactly [send], so every
     * existing transport/fake keeps compiling and behaving as before. **Never throws**, like [send].
     */
    suspend fun sendWithAttachments(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
        attachments: List<MailAttachment>,
    ): MailSendOutcome =
        if (attachments.isEmpty()) {
            send(to = to, subject = subject, plainTextBody = plainTextBody, htmlBody = htmlBody)
        } else {
            MailSendOutcome.Failed(
                sanitizedErrorMessage = "attachments not supported",
                kind = MailFailureKind.PERMANENT,
                errorClass = "ATTACHMENTS_UNSUPPORTED",
            )
        }
}

/**
 * Fallback used whenever [MailProviderState.NotConfigured] -- exactly the previous behaviour of the
 * now-removed `NoOpPasswordResetMailer`/`NoOpFriendVerificationMailer`: an honest, disclosed
 * non-delivery, logged but never a startup failure. See [SmtpConfig] KDoc and [SmtpStartupCheck]
 * KDoc for the full "why this stays optional" rationale. Returns [MailSendOutcome.Skipped], not
 * [MailSendOutcome.Sent] -- see [MailSendOutcome.Skipped] KDoc for why that distinction matters to
 * [MailDispatcher]'s own logging.
 */
class NoOpMailTransport : MailTransport {
    override suspend fun send(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
    ): MailSendOutcome {
        logger.info { "Mail an ${maskEmailForLogging(to)} ('$subject') würde gesendet -- kein Mail-Provider konfiguriert ($LOG_HINT)." }
        return MailSendOutcome.Skipped
    }

    override suspend fun sendWithAttachments(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
        attachments: List<MailAttachment>,
    ): MailSendOutcome {
        logger.info {
            "Mail an ${maskEmailForLogging(to)} ('$subject', ${attachments.size} Anhang/Anhänge) würde gesendet -- " +
                "kein Mail-Provider konfiguriert ($LOG_HINT)."
        }
        return MailSendOutcome.Skipped
    }

    private companion object {
        const val LOG_HINT = "no mail provider configured"
    }
}
