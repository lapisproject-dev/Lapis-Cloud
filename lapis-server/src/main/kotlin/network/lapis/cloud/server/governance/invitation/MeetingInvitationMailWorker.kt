package network.lapis.cloud.server.governance.invitation

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentPolicy
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.mail.minusDuration
import network.lapis.cloud.server.mail.plusDuration
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.MeetingInvitationAuditKind
import network.lapis.cloud.shared.domain.MeetingInvitationAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingInvitationErrorClass
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.374 -- the send worker of the invitation mail. ONE coroutine, [tick] public and exception-safe, no in-memory state (every pass queries
 * fresh: restart reconciliation). Per delivery: CLAIM (transaction) -> SEND (no transaction open) -> RECORD the outcome (transaction). A crash
 * between claim and record leaves a claimed delivery: after [MeetingInvitationMailConfig.claimTimeoutSeconds] it becomes INTERRUPTED /
 * DELIVERY_UNCERTAIN and is NEVER resent automatically (a duplicate invitation is worse than a visible gap the sender can act on).
 * A transient failure is retried with exponential backoff up to `maxAttempts`, then FAILED / TRANSIENT_EXHAUSTED. While the instance switch is
 * off, open deliveries are CANCELLED so no dispatch stays active forever. Enable on exactly ONE instance.
 */
class MeetingInvitationMailWorker(
    private val config: MeetingInvitationMailConfig,
    private val sender: MeetingInvitationMailSender,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
) {
    private val scope = pollerScope("MeetingInvitationMailWorker")
    private val liveness = PollerLiveness(name = "MeetingInvitationMailWorker", expectedInterval = { config.pollIntervalSeconds.seconds })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "MeetingInvitationMailWorker", scope = scope, liveness = liveness) { stop() }
    private var loopJob: Job? = null

    /** Idempotent -- a second call while already running is a no-op. */
    fun start() {
        if (loopJob != null) return
        loopJob = scope.launchPollerLoop(liveness = liveness, interval = { config.pollIntervalSeconds.seconds }) { tick() }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    /** One pass. Never throws. */
    fun tick() {
        try {
            val now = clock()
            if (!transaction { MeetingInvitationMailSwitch.load() }) {
                cancelOpenWork(now)
            } else {
                recoverAbandoned(now)
                processBatch(now)
            }
            finishDispatches(clock())
        } catch (e: Exception) {
            logger.warn { "meeting invitation worker tick failed: ${e::class.simpleName}" }
        }
    }

    private fun cancelOpenWork(now: LocalDateTime) {
        transaction {
            MeetingInvitationDeliveryTable.update({
                (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING) and
                    MeetingInvitationDeliveryTable.claimedAt.isNull()
            }) {
                it[status] = MeetingInvitationDeliveryStatus.CANCELLED
                it[nextAttemptAt] = null
            }
        }
        recoverAbandoned(now)
    }

    /** A claim whose outcome never came back: the mail may or may not have gone out -> never resend. */
    private fun recoverAbandoned(now: LocalDateTime) {
        val limit = now.minusDuration(config.claimTimeoutSeconds.seconds)
        transaction {
            MeetingInvitationDeliveryTable.update({
                (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING) and
                    MeetingInvitationDeliveryTable.claimedAt.isNotNull() and
                    (MeetingInvitationDeliveryTable.claimedAt less limit)
            }) {
                it[status] = MeetingInvitationDeliveryStatus.INTERRUPTED
                it[errorClass] = MeetingInvitationErrorClass.DELIVERY_UNCERTAIN
                it[nextAttemptAt] = null
            }
        }
    }

    private data class Claimed(
        val deliveryId: Uuid,
        val dispatchId: Uuid,
        val memberId: Uuid,
        val attempt: Int,
        val meetingId: Uuid,
        val subject: String,
        val body: String,
        val consentRequired: Boolean,
    )

    private fun processBatch(now: LocalDateTime) {
        val claimed = claim(now)
        for (c in claimed) {
            try {
                handle(c)
            } catch (e: Exception) {
                logger.warn { "meeting invitation delivery ${c.deliveryId} failed unexpectedly: ${e::class.simpleName}" }
            }
        }
    }

    private fun claim(now: LocalDateTime): List<Claimed> =
        transaction {
            val candidates =
                (MeetingInvitationDeliveryTable innerJoin MeetingInvitationDispatchTable)
                    .selectAll()
                    .where {
                        (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING) and
                            MeetingInvitationDeliveryTable.claimedAt.isNull() and
                            (
                                MeetingInvitationDispatchTable.status inList
                                    listOf(MeetingInvitationDispatchStatus.QUEUED, MeetingInvitationDispatchStatus.SENDING)
                            ) and
                            (
                                MeetingInvitationDeliveryTable.nextAttemptAt.isNull() or
                                    (MeetingInvitationDeliveryTable.nextAttemptAt lessEq now)
                            )
                    }.orderBy(MeetingInvitationDispatchTable.createdAt to SortOrder.ASC, MeetingInvitationDeliveryTable.id to SortOrder.ASC)
                    .limit(config.batchSize)
                    .toList()
            val result = mutableListOf<Claimed>()
            for (row in candidates) {
                val deliveryId = row[MeetingInvitationDeliveryTable.id]
                // Optimistic claim: only the pass that flips claimed_at from NULL owns the delivery (a second worker gets 0 rows).
                val won =
                    MeetingInvitationDeliveryTable.update({
                        (MeetingInvitationDeliveryTable.id eq deliveryId) and
                            (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING) and
                            MeetingInvitationDeliveryTable.claimedAt.isNull()
                    }) {
                        it[claimedAt] = now
                        it[attemptCount] = row[MeetingInvitationDeliveryTable.attemptCount] + 1
                    }
                if (won == 1) {
                    MeetingInvitationDispatchTable.update({
                        (MeetingInvitationDispatchTable.id eq row[MeetingInvitationDispatchTable.id]) and
                            (MeetingInvitationDispatchTable.status eq MeetingInvitationDispatchStatus.QUEUED)
                    }) {
                        it[status] = MeetingInvitationDispatchStatus.SENDING
                        it[startedAt] = now
                    }
                    result +=
                        Claimed(
                            deliveryId = deliveryId,
                            dispatchId = row[MeetingInvitationDispatchTable.id],
                            memberId = row[MeetingInvitationDeliveryTable.memberId],
                            attempt = row[MeetingInvitationDeliveryTable.attemptCount] + 1,
                            meetingId = row[MeetingInvitationDispatchTable.meetingId],
                            subject = row[MeetingInvitationDispatchTable.subject],
                            body = row[MeetingInvitationDispatchTable.bodyText],
                            consentRequired = row[MeetingInvitationDispatchTable.consentRequired],
                        )
                }
            }
            result
        }

    private sealed interface Verdict {
        data class Send(
            val address: String,
        ) : Verdict

        data class Finish(
            val status: MeetingInvitationDeliveryStatus,
            val error: MeetingInvitationErrorClass?,
            val consentGap: InvitationConsentGap? = null,
        ) : Verdict
    }

    private fun handle(c: Claimed) {
        // Re-check at send time: member still ACTIVE with an address and (if required) a valid consent, Sitzung still PLANNED. The address is
        // read now and never stored. Accepted remaining window: between the commit of this check and sender.send no transaction is open, so a
        // revocation in exactly these milliseconds is not caught any more.
        val verdict =
            transaction {
                val meetingStatus =
                    MeetingTable
                        .select(MeetingTable.status)
                        .where {
                            MeetingTable.id eq c.meetingId
                        }.singleOrNull()
                        ?.get(MeetingTable.status)
                val member =
                    MemberTable
                        .select(MemberTable.email, MemberTable.status, MemberTable.emailVerifiedAt)
                        .where { MemberTable.id eq c.memberId }
                        .singleOrNull()
                when {
                    meetingStatus != MeetingStatus.PLANNED ->
                        Verdict.Finish(
                            status = MeetingInvitationDeliveryStatus.CANCELLED,
                            error = null,
                        )
                    member == null || member[MemberTable.status] != MemberStatus.ACTIVE ->
                        Verdict.Finish(status = MeetingInvitationDeliveryStatus.SKIPPED_INELIGIBLE, error = null)
                    member[MemberTable.email].isBlank() || '@' !in member[MemberTable.email] ->
                        Verdict.Finish(status = MeetingInvitationDeliveryStatus.SKIPPED_NO_ADDRESS, error = null)
                    else -> {
                        // Required when it was at dispatch time OR is now: switching it on stops a running dispatch, switching it off never
                        // widens one that was frozen with the requirement.
                        val switch = InvitationConsentSwitch.state()
                        val gap =
                            InvitationConsentPolicy.gap(
                                facts =
                                    InvitationConsentPolicy.MemberFacts(
                                        memberId = c.memberId,
                                        email = member[MemberTable.email],
                                        emailVerified = member[MemberTable.emailVerifiedAt] != null,
                                    ),
                                settings = switch,
                                required = c.consentRequired || switch.required,
                            )
                        if (gap != null) {
                            Verdict.Finish(
                                status = MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT,
                                error = null,
                                consentGap = gap,
                            )
                        } else {
                            Verdict.Send(member[MemberTable.email].trim())
                        }
                    }
                }
            }
        when (verdict) {
            is Verdict.Finish -> record(c = c, status = verdict.status, error = verdict.error, consentGap = verdict.consentGap)
            is Verdict.Send -> {
                // No transaction is open here: a mail must never leave from inside a retried transaction block.
                val outcome =
                    try {
                        sender.send(to = verdict.address, subject = c.subject, bodyText = c.body)
                    } catch (e: Exception) {
                        logger.warn { "meeting invitation sender threw: ${e::class.simpleName}" }
                        InvitationSendOutcome.TRANSIENT
                    }
                when (outcome) {
                    InvitationSendOutcome.ACCEPTED -> record(c = c, status = MeetingInvitationDeliveryStatus.SENT, error = null)
                    InvitationSendOutcome.PERMANENT ->
                        record(
                            c = c,
                            status = MeetingInvitationDeliveryStatus.FAILED,
                            error = MeetingInvitationErrorClass.PERMANENT,
                        )
                    InvitationSendOutcome.INVALID_ADDRESS ->
                        record(c = c, status = MeetingInvitationDeliveryStatus.FAILED, error = MeetingInvitationErrorClass.INVALID_ADDRESS)
                    InvitationSendOutcome.TRANSIENT ->
                        if (c.attempt >= config.maxAttempts) {
                            record(
                                c = c,
                                status = MeetingInvitationDeliveryStatus.FAILED,
                                error = MeetingInvitationErrorClass.TRANSIENT_EXHAUSTED,
                            )
                        } else {
                            retryLater(c)
                        }
                }
            }
        }
    }

    private fun record(
        c: Claimed,
        status: MeetingInvitationDeliveryStatus,
        error: MeetingInvitationErrorClass?,
        consentGap: InvitationConsentGap? = null,
    ) {
        val now = clock()
        transaction {
            MeetingInvitationDeliveryTable.update({
                (MeetingInvitationDeliveryTable.id eq c.deliveryId) and
                    (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING)
            }) {
                it[MeetingInvitationDeliveryTable.status] = status
                it[errorClass] = error
                it[MeetingInvitationDeliveryTable.consentGap] = consentGap
                it[claimedAt] = null
                it[nextAttemptAt] = null
                it[sentAt] = if (status == MeetingInvitationDeliveryStatus.SENT) now else null
            }
        }
    }

    private fun retryLater(c: Claimed) {
        val delaySeconds = config.retryBaseSeconds * (1L shl (c.attempt - 1).coerceAtMost(20))
        val next = clock().plusDuration(delaySeconds.seconds)
        transaction {
            MeetingInvitationDeliveryTable.update({
                (MeetingInvitationDeliveryTable.id eq c.deliveryId) and
                    (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING)
            }) {
                it[claimedAt] = null
                it[nextAttemptAt] = next
            }
        }
    }

    /** A dispatch whose deliveries are all settled is DONE: the active slot is released and the end is audited (LAST step of the transaction). */
    private fun finishDispatches(now: LocalDateTime) {
        val open =
            transaction {
                MeetingInvitationDispatchTable
                    .select(MeetingInvitationDispatchTable.id)
                    .where {
                        MeetingInvitationDispatchTable.status inList
                            listOf(MeetingInvitationDispatchStatus.QUEUED, MeetingInvitationDispatchStatus.SENDING)
                    }.map { it[MeetingInvitationDispatchTable.id] }
            }
        for (id in open) {
            try {
                transaction {
                    val pending =
                        MeetingInvitationDeliveryTable
                            .select(MeetingInvitationDeliveryTable.id)
                            .where {
                                (MeetingInvitationDeliveryTable.dispatchId eq id) and
                                    (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.PENDING)
                            }.count()
                    if (pending == 0L) {
                        val changed =
                            MeetingInvitationDispatchTable.update({
                                (MeetingInvitationDispatchTable.id eq id) and
                                    (
                                        MeetingInvitationDispatchTable.status inList
                                            listOf(MeetingInvitationDispatchStatus.QUEUED, MeetingInvitationDispatchStatus.SENDING)
                                    )
                            }) {
                                it[status] = MeetingInvitationDispatchStatus.DONE
                                it[activeSlot] = null
                                it[finishedAt] = now
                            }
                        if (changed == 1) {
                            val counts =
                                MeetingInvitationDeliveryTable
                                    .select(MeetingInvitationDeliveryTable.status)
                                    .where { MeetingInvitationDeliveryTable.dispatchId eq id }
                                    .groupingBy { it[MeetingInvitationDeliveryTable.status] }
                                    .eachCount()
                            val dispatch =
                                MeetingInvitationDispatchTable
                                    .selectAll()
                                    .where { MeetingInvitationDispatchTable.id eq id }
                                    .single()
                            MeetingInvitationAudit.record(
                                actor = null,
                                snapshot =
                                    MeetingInvitationAuditSnapshot(
                                        kind = MeetingInvitationAuditKind.FINISHED,
                                        meetingId = dispatch[MeetingInvitationDispatchTable.meetingId].toString(),
                                        dispatchId = id.toString(),
                                        dispatchKind = dispatch[MeetingInvitationDispatchTable.kind],
                                        recipientCount = dispatch[MeetingInvitationDispatchTable.recipientCount],
                                        skippedNoAddress = dispatch[MeetingInvitationDispatchTable.skippedNoAddress],
                                        sentCount = counts[MeetingInvitationDeliveryStatus.SENT] ?: 0,
                                        skippedNoConsent = counts[MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT] ?: 0,
                                        failedCount =
                                            (counts[MeetingInvitationDeliveryStatus.FAILED] ?: 0) +
                                                (counts[MeetingInvitationDeliveryStatus.INTERRUPTED] ?: 0),
                                    ),
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                logger.warn { "meeting invitation dispatch $id could not be finished: ${e::class.simpleName}" }
            }
        }
    }
}
