package network.lapis.cloud.server.notice

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.server.push.PushDeviceStore
import network.lapis.cloud.server.push.PushEnabledSwitch
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.NotificationChannel
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.temporal.ChronoUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

internal val DAY: Duration = 1.days

internal fun LocalDateTime.plusNotice(duration: Duration): LocalDateTime =
    toJavaLocalDateTime().plus(duration.toJavaDuration()).truncatedTo(ChronoUnit.MICROS).toKotlinLocalDateTime()

internal fun LocalDateTime.minusNotice(duration: Duration): LocalDateTime = plusNotice(-duration)

/**
 * V1.9.396 -- plans the reminders and works off `notice_delivery`: claim, re-check, push (first attempt only), mail into the durable outbox
 * (outside every transaction). A claim without an outcome is never repeated. Logs name an id and a class, never an address or a title.
 */
internal class NoticeDeliveryWorker(
    private val sender: NoticeMailSender,
    votingRightPolicy: VotingRightPolicy,
    publicBaseUrl: () -> String,
    language: () -> String,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
    private val pollInterval: Duration = 60.seconds,
    private val batchSize: Int = 100,
) {
    private val policy = votingRightPolicy
    private val resolver =
        NoticeContentResolver(votingRightPolicy = votingRightPolicy, publicBaseUrl = publicBaseUrl, language = language)
    private val scope = pollerScope("NoticeDeliveryWorker")
    private val liveness = PollerLiveness(name = "NoticeDeliveryWorker", expectedInterval = { pollInterval })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "NoticeDeliveryWorker", scope = scope, liveness = liveness) { stop() }
    private var loopJob: Job? = null
    private var nextPurgeAt: LocalDateTime? = null

    /** Idempotent -- a second call while already running is a no-op. */
    fun start() {
        if (loopJob != null) return
        loopJob = scope.launchPollerLoop(liveness = liveness, interval = { pollInterval }) { tick() }
    }

    fun stop() {
        scope.cancel()
    }

    /** One pass. Never throws. `internal` so tests can drive it deterministically. */
    internal fun tick() {
        try {
            plan()
            val claimNow = clock()
            val claimed = transaction { NoticeDeliveryStore.claimInTx(now = claimNow, limit = batchSize) }
            for (notice in claimed) {
                try {
                    handle(notice)
                } catch (e: Exception) {
                    logger.warn { "notice ${notice.id} failed unexpectedly: ${e::class.simpleName}" }
                }
            }
            purgeIfDue(clock())
        } catch (e: Exception) {
            logger.warn { "notice worker tick failed: ${e::class.simpleName}" }
        }
    }

    private fun plan() {
        val now = clock()
        val wallNow = OrganizationTimeZone.wallNowOf(now)
        transaction { NoticeDeliveryStore.recoverAbandonedInTx(claimedBefore = now.minusNotice(CLAIM_TIMEOUT), now = now) }
        // Separate transactions: a failing planner must not stop the other one.
        guarded(what = "decision reminders") {
            transaction {
                if (NotificationSwitch.decisionNoticesEnabled()) {
                    DecisionNoticePlanner.planRemindersInTx(policy = policy, wallNow = wallNow, now = now)
                } else {
                    NoticeDeliveryStore.cancelOpenInTx(kinds = NoticeKind.entries.filter { it.isDecision }, now = now)
                }
            }
        }
        guarded(what = "appointment reminders") {
            transaction {
                if (NotificationSwitch.appointmentRemindersEnabled()) {
                    AppointmentReminderPlanner.planInTx(wallNow = wallNow, now = now)
                } else {
                    NoticeDeliveryStore.cancelOpenInTx(kinds = NoticeKind.entries.filterNot { it.isDecision }, now = now)
                }
            }
        }
    }

    private fun guarded(
        what: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: Exception) {
            logger.warn { "planning of $what failed: ${e::class.simpleName}" }
        }
    }

    private fun handle(notice: ClaimedNotice) {
        val now = clock()
        val action = transaction { resolver.resolve(notice = notice, now = now) }
        if (action == null) {
            finish(notice = notice, status = NoticeStatus.SKIPPED)
            return
        }
        // Push only on the first attempt: a mail retry must not notify the device again.
        val pushed = notice.attempt == 1 && push(notice = notice, action = action, now = now)
        val mail = action.mail
        if (mail == null) {
            finish(notice = notice, status = if (pushed) NoticeStatus.ACCEPTED else NoticeStatus.SKIPPED)
            return
        }
        // No transaction is open here: a mail must never leave from inside a retried transaction block.
        val outcome =
            try {
                sender.send(to = mail.to, subject = mail.subject, bodyText = mail.body, purpose = mail.purpose)
            } catch (e: Exception) {
                logger.warn { "notice sender threw: ${e::class.simpleName}" }
                NoticeSendOutcome.TRANSIENT
            }
        when (outcome) {
            NoticeSendOutcome.ACCEPTED -> finish(notice = notice, status = NoticeStatus.ACCEPTED)
            NoticeSendOutcome.INVALID_ADDRESS -> finish(notice = notice, status = NoticeStatus.FAILED, errorClass = "INVALID_ADDRESS")
            NoticeSendOutcome.TRANSIENT ->
                if (notice.attempt >= MAX_ATTEMPTS) {
                    finish(notice = notice, status = NoticeStatus.FAILED, errorClass = "TRANSIENT_EXHAUSTED")
                } else {
                    val next = clock().plusNotice(1.minutes * (1 shl (notice.attempt - 1)))
                    transaction { NoticeDeliveryStore.retryInTx(id = notice.id, nextAttemptAt = next) }
                }
        }
    }

    /** Returns whether a push was enqueued. */
    private fun push(
        notice: ClaimedNotice,
        action: NoticeAction,
        now: LocalDateTime,
    ): Boolean {
        val memberId = action.pushMemberId ?: return false
        return try {
            transaction {
                val category = notice.kind.category
                val wanted =
                    PushEnabledSwitch.load() &&
                        NotificationSettings.isEnabled(memberId = memberId, category = category, channel = NotificationChannel.PUSH) &&
                        PushDeviceStore.hasDevices(memberId = memberId, now = now)
                if (wanted) {
                    PushDeviceStore.enqueueForMemberInTx(
                        memberId = memberId,
                        now = now,
                        category = category,
                        deliverUntil = action.deliverUntil,
                    )
                }
                wanted
            }
        } catch (e: Exception) {
            logger.warn { "push of notice ${notice.id} could not be enqueued: ${e::class.simpleName}" }
            false
        }
    }

    private fun finish(
        notice: ClaimedNotice,
        status: NoticeStatus,
        errorClass: String? = null,
    ) {
        val now = clock()
        transaction { NoticeDeliveryStore.finishInTx(id = notice.id, status = status, now = now, errorClass = errorClass) }
    }

    private fun purgeIfDue(now: LocalDateTime) {
        val due = nextPurgeAt
        if (due != null && now < due) return
        nextPurgeAt = now.plusNotice(1.hours)
        transaction { NoticeDeliveryStore.purgeFinishedInTx(now.minusNotice(RETENTION)) }
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
        val CLAIM_TIMEOUT: Duration = 10.minutes
        val RETENTION: Duration = 90.days
    }
}
