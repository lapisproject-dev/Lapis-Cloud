package network.lapis.cloud.server.messaging

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.382 -- the after-commit trigger of the live signal (same pattern as `PushTrigger`). One interceptor per transaction collects the member ids
 * whose VISIBLE state changed; after the commit it only calls [MessagingEventHub.notifyMembers]. **No database work in the hook.**
 *
 * **Recipient rule:** a signal goes to exactly the people whose own view changes. A signal to anybody else would be a side channel (for example a
 * "changed" without a visible change would reveal that a report exists). A failure here never fails the write; a crash between commit and signal
 * loses the signal, not the data (the client's fallback poll catches up).
 */
internal object MessagingEventTrigger {
    /** `null` = the live signal is off (tests, or before the application is wired): nothing is collected. */
    @Volatile
    var hub: MessagingEventHub? = null

    private val COLLECTOR = Key<Collector>()

    /** Must be called inside the open `transaction {}` of the change. */
    fun onMembersChangedInTx(memberIds: Collection<Uuid>) {
        val target = hub ?: return
        if (memberIds.isEmpty()) return
        try {
            val transaction = TransactionManager.current()
            val collector = transaction.getOrCreate(COLLECTOR) { Collector(target).also { transaction.registerInterceptor(it) } }
            collector.memberIds += memberIds
        } catch (e: Exception) {
            logger.warn { "Messaging trigger could not be registered (${e::class.simpleName})" }
        }
    }

    /** Logout / session revocation: ends the stream of that session. */
    fun closeSessionStream(sessionTokenHash: String) {
        hub?.closeSession(sessionTokenHash)
    }

    /** Password change / reset: ends the streams of every session of the member except the caller's own. */
    fun closeMemberStreams(
        memberId: Uuid,
        exceptSessionTokenHash: String? = null,
    ) {
        hub?.closeMember(memberId = memberId, exceptSessionTokenHash = exceptSessionTokenHash)
    }

    /** Group chats switched off: ends every stream after the commit. */
    fun onSwitchOffInTx() {
        val target = hub ?: return
        try {
            val transaction = TransactionManager.current()
            val collector = transaction.getOrCreate(COLLECTOR) { Collector(target).also { transaction.registerInterceptor(it) } }
            collector.closeAll = true
        } catch (e: Exception) {
            logger.warn { "Messaging trigger could not be registered (${e::class.simpleName})" }
        }
    }

    private class Collector(
        private val target: MessagingEventHub,
    ) : StatementInterceptor {
        // A set: an Exposed retry of the transaction body must not signal twice.
        val memberIds = LinkedHashSet<Uuid>()
        var closeAll = false

        override fun afterCommit(transaction: Transaction) {
            val batch = memberIds.toList()
            val close = closeAll
            memberIds.clear()
            closeAll = false
            try {
                if (batch.isNotEmpty()) target.notifyMembers(batch)
                if (close) target.closeAll()
            } catch (e: Exception) {
                logger.warn { "Messaging trigger failed after commit (${e::class.simpleName})" }
            }
        }

        override fun afterRollback(transaction: Transaction) {
            memberIds.clear()
            closeAll = false
        }
    }
}
