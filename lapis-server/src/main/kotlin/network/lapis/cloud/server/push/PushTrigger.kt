package network.lapis.cloud.server.push

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** What a committed message hands to the push poller: ids only, never a name or a text. */
internal sealed interface PushEvent {
    data class Direct(
        val senderId: Uuid,
        val recipientId: Uuid,
    ) : PushEvent

    /** V1.9.384 -- recipients are resolved by the poller after the commit (current open, unmuted, eligible members only). */
    data class GroupMessage(
        val groupId: Uuid,
        val senderId: Uuid,
    ) : PushEvent
}

/** Receives the events of committed messages. Must not block and must not touch the database. */
internal fun interface PushTriggerSink {
    fun offer(events: List<PushEvent>)
}

/**
 * V1.9.379 -- the after-commit trigger of a direct message. One interceptor per transaction collects the pairs; after the commit it only
 * hands them to the [sink]. **No database work in the hook** (a `transaction {}` there would nest into the finishing one). A failure here
 * never fails the send. Known limit: a crash between commit and enqueue loses the notification, not the message.
 */
internal object PushTrigger {
    /** `null` = push is off: nothing is collected. */
    @Volatile
    var sink: PushTriggerSink? = null

    private val COLLECTOR = Key<Collector>()

    fun onDirectMessageInTx(
        senderId: Uuid,
        recipientId: Uuid,
    ) = collect(PushEvent.Direct(senderId = senderId, recipientId = recipientId))

    /** V1.9.384 -- the ONLY push entry of the group chat; called by GroupChatService.sendGroupMessage after insertText. */
    fun onGroupMessageInTx(
        groupId: Uuid,
        senderId: Uuid,
    ) = collect(PushEvent.GroupMessage(groupId = groupId, senderId = senderId))

    private fun collect(event: PushEvent) {
        val target = sink ?: return
        try {
            val transaction = TransactionManager.current()
            val collector = transaction.getOrCreate(COLLECTOR) { Collector(target).also { transaction.registerInterceptor(it) } }
            collector.events += event
        } catch (e: Exception) {
            logger.warn { "Push trigger could not be registered (${e::class.simpleName})" }
        }
    }

    private class Collector(
        private val target: PushTriggerSink,
    ) : StatementInterceptor {
        val events = LinkedHashSet<PushEvent>()

        override fun afterCommit(transaction: Transaction) {
            if (events.isEmpty()) return
            val batch = events.toList()
            events.clear()
            try {
                target.offer(batch)
            } catch (e: Exception) {
                logger.warn { "Push trigger failed after commit (${e::class.simpleName})" }
            }
        }

        override fun afterRollback(transaction: Transaction) {
            events.clear()
        }
    }
}
