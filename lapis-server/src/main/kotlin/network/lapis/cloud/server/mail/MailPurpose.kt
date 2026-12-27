package network.lapis.cloud.server.mail

import io.github.oshai.kotlinlogging.KotlinLogging
import network.lapis.cloud.server.mail.budget.MailLane
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * How the durable outbox (and the budget) treats one kind of system mail.
 *
 * [priority] 0 is delivered before 1. [lane] decides which budget the send is checked against. [outboxTtl] is the longest a mail
 * may wait: a password-reset link that arrives an hour late is useless, and a stale one lying in the queue is a (small) risk.
 */
data class MailPurposePolicy(
    val priority: Int,
    val lane: MailLane,
    val outboxTtl: Duration?,
)

/**
 * Welle V1.9.81 -- the registry of every mail `purpose` string. Replaces freely scattered literals: a tripwire
 * (`MailPurposeRegistryTripwireTest`) fails when a `purpose = "..."` literal in main code is not listed here, and pins the exact set
 * of priority-0 purposes.
 *
 * Priority 0 = security-relevant, short-lived: password reset, e-mail change (confirm / warning / self-info / applied-info), friend
 * e-mail verification, the administrator-triggered password-reset notice, and the Keycloak provisioning mail. TTL 30 minutes.
 * Everything else is priority 1 without TTL (V1.9.118: including the membership-decision mails `membership-approved` / `membership-rejected`). Lane SYSTEM for all of them -- except [EVENT_CANCELLED_PURPOSE] and [CARPOOL_NOTICE_PURPOSE]: a cancellation can go to hundreds
 * of registrants at once, so it draws from the BULK lane and can never starve a password reset of the reserve (Q4).
 */
object MailPurpose {
    val PRIORITY_ZERO_TTL: Duration = 30.minutes

    private val priorityZero =
        setOf(
            "password-reset",
            "email-change-confirm",
            "email-change-warning",
            "email-change-self-info",
            "email-change-applied-info",
            "friend-email-verification",
            "admin-password-reset-notice",
            "keycloak-member-provisioned",
            // V1.9.310 (R6b): the 6-digit code of the auditor's read access; a code that arrives half an hour late is void anyway (valid 10 minutes).
            PARTG_REVIEWER_CODE_PURPOSE,
        )

    /** Priority 1, lane SYSTEM. */
    private val priorityOne =
        setOf(
            "webhook-endpoint-deactivated",
            "keycloak-email-synced",
            "keycloak-link-notice",
            "membership-approved",
            "membership-rejected",
            "fints-reauth-required",
            "peer-request-target",
            "peer-approval-needed",
            "peer-executed-target",
            "peer-reset-mail-triggered",
            "peer-protected-data-changed",
            "peer-new-administrator",
            "encounter-entry-notice",
            "event-waitlist-promotion",
            "event-registration",
            // V1.9.259 -- the two notices the public guest form can trigger (address of an account / address already registered).
            "event-registration-member-notice",
            "event-registration-duplicate-notice",
            "event-ticket-reissue",
            "event-ticket",
            EVENT_REGISTRATION_MESSAGE_PURPOSE,
            TENDER_PAYOUT_PAID_PURPOSE,
            TENDER_PAYOUT_FAILED_PURPOSE,
            MEETING_INVITATION_REMINDER_PURPOSE,
        )

    /** Priority 1, lane BULK. */
    private val bulkPurposes =
        setOf(
            EVENT_CANCELLED_PURPOSE,
            CARPOOL_NOTICE_PURPOSE,
            MEETING_INVITATION_PURPOSE,
            DECISION_OPENED_PURPOSE,
            DECISION_REMINDER_PURPOSE,
            MEETING_REMINDER_PURPOSE,
            EVENT_REMINDER_PURPOSE,
            SHIFT_REMINDER_PURPOSE,
            COLLECTIVE_RECEIPT_PURPOSE,
        )

    private val prefixes = listOf("article-review-", PRIVATE_DATA_ACCESS_PURPOSE_PREFIX)

    /** Every exact purpose string the registry knows (the tripwire compares main-code literals against this plus [KNOWN_PREFIXES]). */
    val KNOWN_PURPOSES: Set<String> = priorityZero + priorityOne + bulkPurposes
    val KNOWN_PREFIXES: List<String> = prefixes
    val PRIORITY_ZERO_PURPOSES: Set<String> = priorityZero

    fun isKnown(purpose: String): Boolean = purpose in KNOWN_PURPOSES || prefixes.any { purpose.startsWith(it) }

    fun policyFor(purpose: String): MailPurposePolicy =
        when {
            purpose in priorityZero -> MailPurposePolicy(priority = 0, lane = MailLane.SYSTEM, outboxTtl = PRIORITY_ZERO_TTL)
            purpose in bulkPurposes -> MailPurposePolicy(priority = 1, lane = MailLane.BULK, outboxTtl = null)
            purpose in priorityOne || prefixes.any { purpose.startsWith(it) } ->
                MailPurposePolicy(priority = 1, lane = MailLane.SYSTEM, outboxTtl = null)
            else -> {
                logger.warn { "Unregistered mail purpose '${purpose.take(MAX_LOGGED_PURPOSE)}' -- treated as priority 1, lane SYSTEM" }
                MailPurposePolicy(priority = 1, lane = MailLane.SYSTEM, outboxTtl = null)
            }
        }

    private const val MAX_LOGGED_PURPOSE = 64
}

/** The registry string for the event-cancellation mail (referenced by `EventService`). */
const val EVENT_CANCELLED_PURPOSE = "event-cancelled"

/**
 * V1.9.125 -- the registry string of the generic carpool news mail (BULK lane: a driver deleting an offer can notify several people at once, and
 * it must never starve a password reset of the reserve). Names nobody, see `CarpoolNotifier`.
 */
const val CARPOOL_NOTICE_PURPOSE = "carpool-notice"

/**
 * V1.9.204 -- the registry string of the notice to an event's creator that a registration came in WITH a message. Priority 1, lane SYSTEM,
 * no TTL. The mail names the event and links to the registration overview; it never carries the message text.
 */
const val EVENT_REGISTRATION_MESSAGE_PURPOSE = "event-registration-message"

/**
 * V1.9.330 -- the registry string of the receipt to the WINNER of a tender after a committed LTR payout. Priority 1, lane SYSTEM, no TTL.
 * The mail carries the amount, the tender title and a link; never the name of the paying member.
 */
const val TENDER_PAYOUT_PAID_PURPOSE = "tender-payout-paid"

/**
 * V1.9.331 -- the registry string of the notice to the board after a tender payout ended in PAYOUT_FAILED. Priority 1, lane SYSTEM, no TTL.
 * The mail names neither an amount nor the winner nor the paying member.
 */
const val TENDER_PAYOUT_FAILED_PURPOSE = "tender-payout-failed"

/**
 * V1.9.372 -- the registry string of the reminder to the leadership that the invitation to a Sitzung of a series is due. Priority 1, lane SYSTEM,
 * no TTL. The mail names the committee, the date and the deadline; no agenda, no person.
 */
const val MEETING_INVITATION_REMINDER_PURPOSE = "meeting-invitation-reminder"

/**
 * V1.9.374 -- the registry string of the invitation to a Sitzung (one mail per recipient of the committee's audience). Priority 1, lane BULK
 * (a General Assembly invitation can reach every member at once and must never starve a password reset of the reserve), no TTL.
 */
const val MEETING_INVITATION_PURPOSE = "meeting-invitation"

/**
 * V1.9.310 (R6b) -- the registry string of the mail that carries the 6-digit code of an auditor's read access to kept versions of the party
 * report. Priority 0 (TTL 30 minutes), lane SYSTEM. The mail carries the code only: no link, no version, no name. The recipient address is not
 * logged (`logRecipient = false`).
 */
const val PARTG_REVIEWER_CODE_PURPOSE = "partg-reviewer-code"

/** V1.9.388 -- the prefix of the private-data-access notices (`private-data-access-<kind>`), priority 1, lane SYSTEM. */
const val PRIVATE_DATA_ACCESS_PURPOSE_PREFIX = "private-data-access-"

/**
 * V1.9.396 -- the notices of `notice_delivery` (decision opened / decision reminder / meeting, event and shift reminder). All priority 1,
 * lane BULK (an opened General Assembly decision reaches every member at once), no TTL; the recipient address is not logged.
 */
const val DECISION_OPENED_PURPOSE = "decision-opened"
const val DECISION_REMINDER_PURPOSE = "decision-reminder"
const val MEETING_REMINDER_PURPOSE = "meeting-reminder"
const val EVENT_REMINDER_PURPOSE = "event-reminder"
const val SHIFT_REMINDER_PURPOSE = "shift-reminder"

/**
 * V1.9.400 -- the notice that a collective donation receipt can be downloaded. Priority 1, lane BULK (one run can reach many donors), no TTL.
 * The mail carries the year and a link only: no amount, no name, no attachment.
 */
const val COLLECTIVE_RECEIPT_PURPOSE = "collective-receipt"
