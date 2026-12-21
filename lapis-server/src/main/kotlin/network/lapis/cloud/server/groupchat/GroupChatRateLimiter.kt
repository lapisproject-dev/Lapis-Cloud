package network.lapis.cloud.server.groupchat

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** V1.9.380 -- at most this many messages per member within [SEND_WINDOW]. */
internal const val GROUP_CHAT_MAX_SENDS = 30
internal val GROUP_CHAT_SEND_WINDOW: Duration = 10.minutes

/** At most this many invitations per member per hour. */
internal const val GROUP_CHAT_MAX_INVITES = 20
internal val GROUP_CHAT_INVITE_WINDOW: Duration = 1.hours

/** At most this many groups created per member per day. */
internal const val GROUP_CHAT_MAX_CREATES = 10
internal val GROUP_CHAT_CREATE_WINDOW: Duration = 1.days

/** At most this many reports per member per hour. */
internal const val GROUP_CHAT_MAX_REPORTS = 30
internal val GROUP_CHAT_REPORT_WINDOW: Duration = 1.hours

/**
 * V1.9.380 -- sliding-window limits of the group chats (sends, invitations, group creations, reports). Same shape as
 * [network.lapis.cloud.server.messaging.DirectMessageRateLimiter]: in-process, bounded map, opportunistic eviction. **State is per JVM and
 * resets on restart.** Every `checkAndRecord*` is atomic and records an ALLOWED attempt the moment it is allowed; a refused attempt is not recorded.
 *
 * **Must never be called inside a `transaction {}`**: Exposed retries the block on an SQLException, which would count the attempt twice
 * (`GroupChatTripwireTest` pins this).
 */
class GroupChatRateLimiter(
    private val maxTrackedMembers: Int = 100_000,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val lock = Any()
    private val sends = HashMap<Uuid, ArrayDeque<Instant>>()
    private val invites = HashMap<Uuid, ArrayDeque<Instant>>()
    private val creates = HashMap<Uuid, ArrayDeque<Instant>>()
    private val reports = HashMap<Uuid, ArrayDeque<Instant>>()

    fun checkAndRecordSend(memberId: Uuid): Boolean =
        check(map = sends, memberId = memberId, span = GROUP_CHAT_SEND_WINDOW, max = GROUP_CHAT_MAX_SENDS)

    fun checkAndRecordInvite(memberId: Uuid): Boolean =
        check(map = invites, memberId = memberId, span = GROUP_CHAT_INVITE_WINDOW, max = GROUP_CHAT_MAX_INVITES)

    fun checkAndRecordCreate(memberId: Uuid): Boolean =
        check(map = creates, memberId = memberId, span = GROUP_CHAT_CREATE_WINDOW, max = GROUP_CHAT_MAX_CREATES)

    fun checkAndRecordReport(memberId: Uuid): Boolean =
        check(map = reports, memberId = memberId, span = GROUP_CHAT_REPORT_WINDOW, max = GROUP_CHAT_MAX_REPORTS)

    private fun check(
        map: HashMap<Uuid, ArrayDeque<Instant>>,
        memberId: Uuid,
        span: Duration,
        max: Int,
    ): Boolean =
        synchronized(lock) {
            val current = now()
            val window = map.getOrPut(memberId) { ArrayDeque() }
            prune(window = window, cutoff = current - span)
            if (window.size >= max) return@synchronized false
            window.addLast(current)
            if (map.size > maxTrackedMembers) {
                map.entries.removeIf { (_, w) ->
                    prune(window = w, cutoff = current - span)
                    w.isEmpty()
                }
            }
            true
        }

    private fun prune(
        window: ArrayDeque<Instant>,
        cutoff: Instant,
    ) {
        while (window.isNotEmpty() && window.first() <= cutoff) window.removeFirst()
    }
}
