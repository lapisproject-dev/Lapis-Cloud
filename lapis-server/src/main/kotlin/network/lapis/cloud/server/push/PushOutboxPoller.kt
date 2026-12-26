package network.lapis.cloud.server.push

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.crypto.SecretBoxException
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.groupchat.GroupChatStore
import network.lapis.cloud.server.groupchat.GroupChatSwitch
import network.lapis.cloud.server.messaging.DirectMessageBlockStore
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.isFatalForBackgroundWork
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.shared.domain.MemberStatusSets
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.379 -- persists the triggers of [PushTrigger] into the outbox and delivers it. Sends happen **outside** every transaction. Safe
 * for several server instances on PostgreSQL (`SKIP LOCKED` claim, fenced results). Logs name a class, a category and a device id --
 * never a token, an endpoint, a host, a member or a sender. Only a permanent, device-specific rejection counts towards disabling a
 * device; transient results (including an operator's key or configuration error) never do.
 */
internal class PushOutboxPoller(
    private val secretBox: SecretBox,
    private val webPush: WebPushSender?,
    private val fcm: FcmSender?,
    private val scope: CoroutineScope = pollerScope("PushOutboxPoller"),
    private val pollInterval: Duration = 15.seconds,
    private val batchSize: Int = 50,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
    private val sendTimeout: Duration = SEND_TIMEOUT,
) : PushTriggerSink {
    private val handoff = Channel<List<PushEvent>>(capacity = HANDOFF_CAPACITY)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val liveness = PollerLiveness(name = "PushOutboxPoller", expectedInterval = { pollInterval })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "PushOutboxPoller", scope = scope, liveness = liveness) { stop() }
    private var persisterJob: Job? = null
    private var pollerJob: Job? = null
    private var nextPurgeAt: LocalDateTime? = null

    data class TickResult(
        val claimed: Int,
    )

    override fun offer(events: List<PushEvent>) {
        if (handoff.trySend(events).isFailure) logger.warn { "Push notifications dropped, hand-off saturated: ${events.size}" }
    }

    fun start() {
        if (persisterJob != null) return
        persisterJob =
            scope.launch {
                for (events in handoff) {
                    try {
                        // V1.9.395: not while an organisation restore rewrites the settings and devices.
                        MaintenanceGate.shared.awaitBackground { persist(events) }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        if (t.isFatalForBackgroundWork()) throw t
                        logger.warn { "Push persist failed (${t::class.simpleName})" }
                    }
                    wake.trySend(Unit)
                }
            }
        pollerJob = scope.launchPollerLoop(liveness = liveness, interval = { pollInterval }, wake = wake) { tick() }
    }

    fun stop() {
        handoff.close()
        scope.cancel()
    }

    /** One transaction per recipient, so that one failure does not lose the others (a group send has many). */
    internal fun persist(events: List<PushEvent>) {
        for (event in events.distinct()) {
            when (event) {
                is PushEvent.Direct -> persistDirect(sender = event.senderId, recipient = event.recipientId)
                is PushEvent.GroupMessage -> persistGroupMessage(event)
            }
        }
    }

    private fun persistDirect(
        sender: Uuid,
        recipient: Uuid,
    ) {
        try {
            transaction {
                if (PushEnabledSwitch.load() && mayNotify(sender = sender, recipient = recipient)) {
                    PushDeviceStore.enqueueForMemberInTx(memberId = recipient, now = clock())
                }
            }
        } catch (e: Exception) {
            logger.warn { "Push notification could not be enqueued (${e::class.simpleName})" }
        }
    }

    /** V1.9.384 -- one bounded read (at most MAX_MEMBERS ids), then one transaction per recipient (a failure loses only that one). */
    private fun persistGroupMessage(event: PushEvent.GroupMessage) {
        val recipients =
            try {
                transaction {
                    if (!PushEnabledSwitch.load() || !GroupChatSwitch.load()) {
                        emptyList()
                    } else {
                        GroupChatStore.pushRecipientIds(groupId = event.groupId, senderId = event.senderId)
                    }
                }
            } catch (e: Exception) {
                logger.warn { "Group push recipients could not be resolved (${e::class.simpleName})" }
                return
            }
        for (recipient in recipients) {
            try {
                transaction {
                    if (PushEnabledSwitch.load()) PushDeviceStore.enqueueForMemberInTx(memberId = recipient, now = clock())
                }
            } catch (e: Exception) {
                logger.warn { "Push notification could not be enqueued (${e::class.simpleName})" }
            }
        }
    }

    private fun mayNotify(
        sender: Uuid,
        recipient: Uuid,
    ): Boolean {
        val row =
            MemberTable
                .select(MemberTable.status, MemberTable.anonymizedAt)
                .where { MemberTable.id eq recipient }
                .singleOrNull() ?: return false
        return row[MemberTable.anonymizedAt] == null &&
            row[MemberTable.status] in MemberStatusSets.ORGANIZATION_MEMBER &&
            // insertDirectMessage already refuses blocked senders; checked again against later changes.
            !DirectMessageBlockStore.isBlockedEitherWay(a = sender, b = recipient)
    }

    /** One poll pass. `internal` so tests can drive it deterministically. */
    internal suspend fun tick(): TickResult {
        val now = clock()
        var expired = 0
        val enabled =
            transaction {
                val on = PushEnabledSwitch.load()
                expired = 0
                if (on) {
                    PushDeviceStore.reapStaleInTx(now)
                    expired = PushDeviceStore.expireOutboxInTx(now)
                } else {
                    PushDeviceStore.deleteAllOutboxInTx()
                }
                on
            }
        if (expired > 0) logger.info { "Dropped $expired expired push notification(s)" }
        purgeIfDue(now)
        if (!enabled) return TickResult(claimed = 0)
        var total = 0
        // Claimed in waves of the concurrency limit: no claim waits behind other sends long enough to look stale.
        while (total < batchSize) {
            val claimNow = clock()
            val wave = transaction { PushDeviceStore.claimInTx(now = claimNow, limit = minOf(CONCURRENCY, batchSize - total)) }
            if (wave.isEmpty()) break
            coroutineScope { wave.map { job -> async { deliver(job) } }.awaitAll() }
            total += wave.size
        }
        return TickResult(claimed = total)
    }

    private fun purgeIfDue(now: LocalDateTime) {
        val due = nextPurgeAt
        if (due != null && now < due) return
        nextPurgeAt = now.plusPush(1.hours)
        val purged = transaction { PushDeviceStore.purgeStaleInTx(now) }
        if (purged > 0) logger.info { "Removed $purged stale push device(s)" }
    }

    private suspend fun deliver(job: PushJob) {
        val outcome = send(job)
        if (outcome != PushOutcome.SUCCESS) logger.info { "Push to device ${job.deviceId}: $outcome" }
        val now = clock()
        var givenUp = false
        try {
            transaction {
                givenUp = false
                when (outcome) {
                    PushOutcome.SUCCESS -> PushDeviceStore.finishSuccessInTx(job = job, now = now)
                    PushOutcome.GONE -> PushDeviceStore.finishGoneInTx(job)
                    PushOutcome.TRANSIENT -> {
                        givenUp = PushDeviceStore.finishTransientInTx(job = job, now = now) == TransientFinish.GIVEN_UP
                    }
                    PushOutcome.PERMANENT -> PushDeviceStore.finishPermanentInTx(job = job, now = now)
                    PushOutcome.SKIPPED -> PushDeviceStore.finishSkippedInTx(job)
                }
            }
            // Logged after the commit: a retried transaction must not write it twice.
            if (givenUp) {
                logger.info {
                    "Push to device ${job.deviceId} given up after ${PushDeviceStore.MAX_ATTEMPTS} transient failures; device stays enabled"
                }
            }
        } catch (e: Exception) {
            logger.warn { "Push result for device ${job.deviceId} not stored (${e::class.simpleName})" }
        }
    }

    private suspend fun send(job: PushJob): PushOutcome {
        val token =
            try {
                secretBox.open(sealed = job.tokenSealed, aad = PushDeviceStore.tokenAad(job.deviceId))
            } catch (_: SecretBoxException) {
                // A wrong or rotated server key is the operator's problem; it must not disable every device.
                logger.warn { "Push token of device ${job.deviceId} could not be opened (server key?)" }
                return PushOutcome.TRANSIENT
            }
        return try {
            withTimeout(sendTimeout) {
                when (job.channel) {
                    "WEB" -> webPush?.send(endpoint = token, ttlSeconds = job.ttlSeconds) ?: PushOutcome.SKIPPED
                    "FCM" -> fcm?.send(token = token, ttlSeconds = job.ttlSeconds) ?: PushOutcome.SKIPPED
                    else -> PushOutcome.SKIPPED
                }
            }
        } catch (_: TimeoutCancellationException) {
            PushOutcome.TRANSIENT
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // Only the class name: a client or network exception message may contain the endpoint.
            logger.warn { "Push send failed for device ${job.deviceId} (${e::class.simpleName})" }
            PushOutcome.TRANSIENT
        }
    }

    private companion object {
        const val HANDOFF_CAPACITY = 1000
        const val CONCURRENCY = 4
        val SEND_TIMEOUT: Duration = 20.seconds
    }
}
