package network.lapis.cloud.server.mail

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import network.lapis.cloud.server.mail.outbox.MailOutbox
import network.lapis.cloud.server.mail.outbox.OutboundMail
import network.lapis.cloud.server.ops.isFatalForBackgroundWork
import network.lapis.cloud.server.ops.pollerScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * Entkoppelt den SMTP-Sendeversuch vom aufrufenden RPC/Route-Handler -- EIN
 * [CoroutineScope] (`SupervisorJob() + Dispatchers.IO`), dasselbe Idiom wie
 * `network.lapis.cloud.server.payment.sepa.SepaBatchPoller`.
 *
 * **Scope**: only the two single-recipient transactional mailers ([SmtpPasswordResetMailer]/
 * [SmtpFriendVerificationMailer]) go through this class. Welle V1.9.7 "SuperMailer" gave
 * `network.lapis.cloud.server.rpc.MailingService.sendMailingMessage`'s bulk mailing-list send a
 * real transport too, but deliberately through its OWN dispatcher
 * (`network.lapis.cloud.server.mail.newsletter.MailingDeliveryWorker`), never through this one --
 * see that class's KDoc for why sharing this queue would be the wrong shape for a
 * potentially-thousands-of-recipients bulk send.
 *
 * **Fire-and-forget by design, not merely for UX.** `POST /api/auth/password-reset/request`
 * returns the IDENTICAL response whether or not the email is registered (see `AuthRoutes.kt`
 * KDoc "account-enumeration hardening") -- a synchronous SMTP round-trip (realistic TLS handshake
 * against a real relay: 100-800ms) would only happen on the `accountRow != null` branch, opening a
 * timing side channel that leaks exactly what that hardening is meant to hide. The same reasoning
 * applies to `RegistrationService.registerFriend`'s silent-duplicate-no-op branch. [enqueue]
 * returning immediately keeps both branches timing-indistinguishable, AND means a member whose
 * account was created successfully never sees an error because of an unrelated SMTP timeout.
 *
 * **DoS deckel, zweistufig** (Review-Runde 2 -- Runde 1 hatte nur die erste Stufe, siehe CHANGELOG):
 * [enqueue] never suspends -- it hands the mail to a bounded [queue] ([Channel] with capacity
 * [queueCapacity]) via `trySend`, and exactly [maxConcurrentSends] long-lived worker coroutines
 * drain that queue one mail at a time. Both numbers are finite by design -- an unbounded queue
 * would be exactly the same amplification vector against the configured SMTP relay that an
 * unbounded `launch` per request would be (both call sites this wave wires up,
 * `/api/auth/password-reset/request` and `RegistrationService.registerFriend`, are reachable
 * without authentication). A saturated dispatcher (queue full, all workers busy) drops the newest
 * mail and logs an ERROR rather than growing without bound.
 *
 * **Warum [DEFAULT_MAX_CONCURRENT_SENDS] = 4 und [DEFAULT_QUEUE_CAPACITY] = 64**: this server talks
 * to a single, self-hosted netcup mailbox as its relay -- not a bulk-mail provider built for many
 * parallel connections, so four concurrent SMTP connections is a deliberately conservative ceiling
 * for that relay tier, not an arbitrary placeholder. Round 1 left the dispatcher with concurrency
 * as its ONLY buffer: `SmtpConfig.DEFAULT_CONNECT_TIMEOUT_MS` (10s) means a single transient relay
 * stall (relay refuses new connections for ~10s) can occupy all four workers for the full 10s,
 * during which every [enqueue] call used to be dropped immediately and permanently -- with no
 * retry, that turned a brief relay hiccup into silently lost password-reset/FRIEND-verification
 * mail while the HTTP response the caller saw stayed a plain success (see `AuthRoutes.kt`/
 * `RegistrationService.registerFriend`, both of which persist their token BEFORE calling
 * [enqueue]). The 64-slot queue is the second buffer: combined with the 4 in-flight workers it
 * absorbs up to 68 concurrent [enqueue] calls during such a stall before anything is dropped --
 * comfortably above any realistic organic burst against either call site. This does NOT add a
 * retry -- a mail dropped once the queue itself is full is still gone for good, logged as before;
 * it only shrinks the window in which a short-lived relay stall causes a drop at all.
 *
 * **Durable outbox (Welle V1.9.81).** When an [outbox] is given (SMTP configured AND a valid `LAPIS_SECRET_ENCRYPTION_KEY`, see
 * `network.lapis.cloud.server.mail.outbox.MailOutboxConfig`), [enqueue] does nothing but hand the mail to [MailOutbox.offer] -- still
 * non-blocking, still no database work on the caller's thread, so the timing argument above holds unchanged. The mail is then persisted
 * (encrypted), sent within the hourly budget and retried; the in-memory queue and its workers are not used at all. Without an outbox
 * (`null`, the default) every line of the in-memory behaviour described above is exactly as before.
 *
 * **Lifecycle**: the caller (`Application.module()`) is responsible for calling [shutdown] from an
 * `ApplicationStopping` hook so the underlying [scope] is cancelled deliberately at shutdown
 * instead of leaking for the life of the JVM (relevant for tests and hot-reload alike, since a
 * fresh [MailDispatcher]/scope is otherwise created on every `module()` call without the old one
 * ever being torn down).
 */
class MailDispatcher(
    private val transport: MailTransport,
    private val scope: CoroutineScope = pollerScope("MailDispatcher"),
    maxConcurrentSends: Int = DEFAULT_MAX_CONCURRENT_SENDS,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val perSendTimeout: Duration = DEFAULT_PER_SEND_TIMEOUT,
    private val outbox: MailOutbox? = null,
) {
    private data class QueuedMail(
        val to: String,
        val subject: String,
        val plainTextBody: String,
        val htmlBody: String,
        val purpose: String,
        val maskedTo: String,
    )

    private val queue = Channel<QueuedMail>(capacity = queueCapacity)
    private val workers = java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Job>()

    init {
        // Exactly `maxConcurrentSends` long-lived worker coroutines, each pulling and fully
        // sending one mail at a time off `queue` -- the worker COUNT itself is the concurrency
        // bound, replacing Round 1's Semaphore.tryAcquire()/Job.invokeOnCompletion { release() }
        // pair with something that has no separate permit-leak surface to reason about at all.
        if (outbox == null) {
            repeat(maxConcurrentSends) {
                workers +=
                    scope.launch {
                        for (mail in queue) {
                            sendOne(mail)
                        }
                    }
            }
        }
    }

    /**
     * Nimmt die Nachricht zur Zustellung an und kehrt SOFORT zurück -- wirft nie. [purpose] ist
     * nur für Logging gedacht (`"password-reset"`/`"friend-email-verification"`), niemals Teil des
     * versendeten Inhalts.
     *
     * [logRecipient] `false` (V1.9.76, encounter entry notice): the log lines carry `to=(withheld)` instead of the masked address --
     * a partial address next to a sensitive purpose is still personal data in a log.
     */
    fun enqueue(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
        purpose: String,
        logRecipient: Boolean = true,
    ): Boolean {
        // maskEmailForLogging: see its own KDoc -- pairing a full recipient address with a purpose
        // like "password-reset"/"friend-email-verification" on every request would otherwise turn
        // the server log into a standing "who reset a password / joined as FRIEND when" record.
        val maskedTo = if (logRecipient) maskEmailForLogging(to) else WITHHELD_RECIPIENT
        if (outbox != null) {
            return outbox.offer(
                OutboundMail(
                    to = to,
                    subject = subject,
                    plainTextBody = plainTextBody,
                    htmlBody = htmlBody,
                    purpose = purpose,
                    logRecipient = logRecipient,
                ),
            )
        }
        val mail =
            QueuedMail(
                to = to,
                subject = subject,
                plainTextBody = plainTextBody,
                htmlBody = htmlBody,
                purpose = purpose,
                maskedTo = maskedTo,
            )
        // trySend never suspends -- either a free queue slot is claimed synchronously right here,
        // or it fails synchronously (queue full, or the channel is already closed by shutdown()).
        val result = queue.trySend(mail)
        if (result.isFailure) {
            logger.error { "Mail dropped, dispatcher saturated: purpose=$purpose to=$maskedTo" }
        }
        return result.isSuccess
    }

    /**
     * Persists all [mails] atomically in ONE transaction, directly into the durable outbox (no hand-off channel). For callers that mail
     * MANY recipients at once and have no timing side channel to protect -- e.g. an event cancellation -- where the bounded channel would
     * drop the overflow. **Never** from the password-reset / registration paths (`MailPurposeRegistryTripwireTest`). Without an
     * outbox it falls back to [enqueue] per mail (the in-memory queue's old behaviour, including its overflow limit).
     */
    suspend fun enqueueAll(mails: List<OutboundMail>) {
        if (mails.isEmpty()) return
        if (outbox == null) {
            mails.forEach {
                enqueue(
                    to = it.to,
                    subject = it.subject,
                    plainTextBody = it.plainTextBody,
                    htmlBody = it.htmlBody,
                    purpose = it.purpose,
                    logRecipient = it.logRecipient,
                )
            }
            return
        }
        outbox.persistAll(mails)
    }

    /** `true` when mails are written to the durable (encrypted, persisted, retried) outbox instead of the in-memory queue. */
    val hasDurableOutbox: Boolean get() = outbox != null

    /**
     * Writes ONE mail synchronously into the durable outbox and reports whether the row was REALLY inserted -- unlike [enqueue], whose `true`
     * only means "handed to the in-memory hand-off channel". `false` when there is no durable outbox, the payload is too large or the outbox
     * is full; throws if the database write fails. For callers whose own record is evidence (the invitation mail's delivery rows).
     */
    suspend fun enqueueDurable(mail: OutboundMail): Boolean = outbox != null && outbox.persistAll(listOf(mail)) == 1

    private suspend fun sendOne(mail: QueuedMail) {
        try {
            val outcome =
                withTimeout(perSendTimeout) {
                    transport.send(
                        to = mail.to,
                        subject = mail.subject,
                        plainTextBody = mail.plainTextBody,
                        htmlBody = mail.htmlBody,
                    )
                }
            when (outcome) {
                is MailSendOutcome.Sent -> logger.info { "Mail delivered: purpose=${mail.purpose} to=${mail.maskedTo}" }
                is MailSendOutcome.Skipped ->
                    logger.info { "Mail NOT delivered (no SMTP configured): purpose=${mail.purpose} to=${mail.maskedTo}" }
                is MailSendOutcome.Failed ->
                    logger.error {
                        "Mail delivery FAILED: purpose=${mail.purpose} to=${mail.maskedTo} reason=${outcome.sanitizedErrorMessage}"
                    }
            }
        } catch (t: Throwable) {
            // Deliberately catches (and does NOT rethrow) kotlinx.coroutines.TimeoutCancellationException
            // too, per item 23 of the test plan ("Timeout path ends in Failed, not a hung job") --
            // this coroutine runs in `scope`, a dedicated, request-independent CoroutineScope (never
            // a child of the calling RPC/route handler's own coroutine). Swallowing it here only
            // ends THIS ONE mail's send attempt; the worker's enclosing `for (mail in queue)` loop
            // immediately re-checks `scope`'s own cancellation at its next suspension point (the
            // next `receive`), so a genuine `shutdown()` still stops the worker -- it is never
            // masked or delayed by this catch.
            //
            // Catches Throwable, not just Exception: the workers launched in `init` are LONG-LIVED
            // (`for (mail in queue) { sendOne(mail) }`, not one `scope.launch` per mail as in Round 2)
            // and `scope` uses a SupervisorJob, so an uncaught Throwable here would silently kill only
            // THIS worker -- it would fall out of `sendOne`, fall out of the `for` loop, and end for
            // good, permanently shrinking the pool from `maxConcurrentSends` towards zero with no
            // self-healing (unlike Round 2's per-mail `scope.launch` + `invokeOnCompletion { release() }`,
            // where a dead coroutine's permit still came back). A `java.lang.Error` out of
            // `transport.send` -- e.g. an `OutOfMemoryError` building the `MimeMessage`/multipart body
            // under memory pressure, or an `ExceptionInInitializerError`/`NoClassDefFoundError` from a
            // broken Angus-provider classpath -- must not be allowed to take a worker down.
            //
            // V1.9.390 (REL-05): EXCEPT a fatal VM error (OutOfMemoryError and friends, see isFatalForBackgroundWork): that is
            // rethrown, the worker ends and the JVM flag -XX:+ExitOnOutOfMemoryError lets the restart policy take over; a process that
            // keeps running half-dead after an OOM is worse than a restart. Every other Error is survived as before.
            if (t.isFatalForBackgroundWork()) throw t
            logger.error {
                "Mail delivery FAILED: purpose=${mail.purpose} to=${mail.maskedTo} reason=${t::class.simpleName ?: "unknown error"}"
            }
        }
    }

    /**
     * Closes [queue] (no further [enqueue] call is accepted -- each fails the same way a full
     * queue does, logged as dropped) and cancels [scope], and with it any in-flight send plus
     * anything still sitting in the queue. Call from an `ApplicationStopping` hook, never from
     * request-handling code. Idempotent (`Channel.close()`/`CoroutineScope.cancel()` on an
     * already-closed/-cancelled instance is a no-op).
     */
    fun shutdown() {
        queue.close()
        outbox?.shutdown()
        scope.cancel()
    }

    /**
     * V1.9.390 (REL-08) -- orderly stop for `docker stop`: closes the queue (no new mail), gives the workers up to [limit] to send what is
     * already queued, then stops the outbox and cancels the scope. When the limit is exceeded the log names only the NUMBER of discarded
     * mails. [shutdown] stays the immediate variant.
     */
    suspend fun drain(limit: Duration) {
        queue.close()
        var finished = false
        try {
            finished = withTimeoutOrNull(limit) { workers.toList().joinAll() } != null
        } finally {
            // Also runs when an outer timeout cancels this call: the outbox and the worker scope must never be left running.
            withContext(NonCancellable) {
                if (!finished) {
                    var discarded = 0
                    while (queue.tryReceive().isSuccess) discarded++
                    logger.warn { "Mail drain: limit reached, $discarded queued mail(s) discarded" }
                }
                outbox?.shutdown()
                scope.cancel()
            }
        }
    }

    companion object {
        /** What the log shows instead of the recipient when [enqueue] was called with `logRecipient = false`. */
        const val WITHHELD_RECIPIENT = "(withheld)"
        const val DEFAULT_MAX_CONCURRENT_SENDS = 4
        const val DEFAULT_QUEUE_CAPACITY = 64
        val DEFAULT_PER_SEND_TIMEOUT: Duration = 60.seconds
    }
}
