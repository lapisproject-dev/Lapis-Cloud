package network.lapis.cloud.server.governance.deadline

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import network.lapis.cloud.server.conference.SecretBallotStreamGuard
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.governance.written.WrittenResolutionOperations
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.server.rpc.ClosedBallot
import network.lapis.cloud.server.rpc.closeRatingLocked
import network.lapis.cloud.server.rpc.closeVoteLocked
import network.lapis.cloud.server.rpc.closeVotingLocked
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.domain.VoteStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.396 -- closes votes, elections and consensus rounds whose deadline has passed, through the SAME functions as the manual close (there
 * is no second settlement path for the LTR stakes). One transaction per decision. Safe for several instances: row locks plus a status check.
 * Ballots are refused from the deadline on anyway, so a late tick changes nothing in the result.
 *
 * Every due decision is tried in every pass, without a page limit: a decision blocked by a guard stays due for ever and, with a limit, the
 * blocked ones (oldest deadline first) would keep all later ones from being closed. The number is bounded by the open decisions.
 */
internal class DecisionDeadlinePoller(
    private val votingRightPolicy: VotingRightPolicy,
    private val streamGuard: SecretBallotStreamGuard,
    private val pollInterval: Duration = 60.seconds,
) {
    private val scope = pollerScope("DecisionDeadlinePoller")
    private val liveness = PollerLiveness(name = "DecisionDeadlinePoller", expectedInterval = { pollInterval })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "DecisionDeadlinePoller", scope = scope, liveness = liveness) { stop() }
    private var loopJob: Job? = null

    private val writtenResolutions = WrittenResolutionOperations(votingRightPolicy)

    /** Decisions already warned about, so a blocked one does not fill the log every minute. */
    private val warned = ConcurrentHashMap.newKeySet<Uuid>()

    fun start() {
        if (loopJob != null) return
        loopJob = scope.launchPollerLoop(liveness = liveness, interval = { pollInterval }) { tick() }
    }

    fun stop() {
        scope.cancel()
    }

    /** One pass. `internal` so tests can drive it deterministically. */
    internal suspend fun tick() {
        for ((kind, id) in transaction { candidates() }) {
            try {
                close(kind = kind, id = id)
            } catch (e: Exception) {
                // A guard (pending amendment, running election) keeps it open; the ballots stay locked and the chair closes it by hand.
                if (warned.add(id)) logger.warn { "deadline close of $kind $id not possible: ${e::class.simpleName}" }
            }
        }
        // V1.9.402: written resolutions are not a DecisionKind (no meeting, no notice). All open ones are looked at, so a change of the
        // frozen circle (R14) ends one within a tick; bounded by the number of open ones.
        for (id in transaction { writtenResolutions.openIds() }) {
            try {
                writtenResolutions.settle(id)
            } catch (e: Exception) {
                if (warned.add(id)) logger.warn { "settling written resolution $id not possible: ${e::class.simpleName}" }
            }
        }
    }

    private fun candidates(): List<Pair<DecisionKind, Uuid>> {
        val wallNow = OrganizationTimeZone.wallNow()
        val votes =
            VoteTable
                .select(VoteTable.id)
                .where { (VoteTable.status eq VoteStatus.OPEN) and (VoteTable.closesAt lessEq wallNow) }
                .orderBy(VoteTable.closesAt to SortOrder.ASC, VoteTable.id to SortOrder.ASC)
                .map { DecisionKind.VOTE to it[VoteTable.id] }
        val elections =
            ElectionTable
                .select(ElectionTable.id)
                .where { (ElectionTable.status eq ElectionStatus.OPEN) and (ElectionTable.closesAt lessEq wallNow) }
                .orderBy(ElectionTable.closesAt to SortOrder.ASC, ElectionTable.id to SortOrder.ASC)
                .map { DecisionKind.ELECTION to it[ElectionTable.id] }
        val rounds =
            SystemicConsensusTable
                .select(SystemicConsensusTable.id)
                .where {
                    (SystemicConsensusTable.status eq SystemicConsensusStatus.RATING) and (SystemicConsensusTable.closesAt lessEq wallNow)
                }.orderBy(SystemicConsensusTable.closesAt to SortOrder.ASC, SystemicConsensusTable.id to SortOrder.ASC)
                .map { DecisionKind.CONSENSUS to it[SystemicConsensusTable.id] }
        return votes + elections + rounds
    }

    private suspend fun close(
        kind: DecisionKind,
        id: Uuid,
    ) {
        val closed: ClosedBallot? =
            transaction {
                when (kind) {
                    DecisionKind.VOTE -> {
                        closeVoteLocked(policy = votingRightPolicy, voteId = id, actor = DecisionCloseActor.Deadline)
                        null
                    }
                    DecisionKind.ELECTION -> closeVotingLocked(electionId = id, actor = DecisionCloseActor.Deadline)
                    DecisionKind.CONSENSUS -> closeRatingLocked(systemicConsensusId = id, actor = DecisionCloseActor.Deadline)
                }
            }
        // AFTER the commit (D7): a secret ballot had paused the streams of the meeting.
        if (closed != null && closed.secret) streamGuard.resumeStreamsForMeeting(closed.meetingId)
    }
}
