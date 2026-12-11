package network.lapis.cloud.client.encounter

import io.kvision.i18n.gettext
import kotlinx.coroutines.CancellationException
import network.lapis.cloud.client.rpcService
import network.lapis.cloud.shared.domain.EncounterKnockIncomingDto
import network.lapis.cloud.shared.domain.EncounterKnockOutcome
import network.lapis.cloud.shared.domain.EncounterKnockOwnDto
import network.lapis.cloud.shared.domain.EncounterKnockReply
import network.lapis.cloud.shared.domain.EncounterKnockStateDto
import network.lapis.cloud.shared.domain.EncounterKnockStatus
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IEncounterSpaceService

/*
 * Welle V1.9.366 (stage 3 wave 7) -- optional knocking at occupied tables, the browser side.
 *
 * Memory only: nothing here is stored in the browser, nothing reaches a log, a URL or a hash. Countdowns run on the monotonic clock
 * (`performance.now()`), never on the wall clock. The server decides everything; this file mirrors what `knockState` answered.
 */

/** How often the own and the incoming requests are asked for while the person sits at a table or waits (the 20 s room poll is too slow for 60 s). */
internal const val ENCOUNTER_KNOCK_POLL_MS = 4_000

/** A request of another person at the viewer's own table, with the seconds left as of the moment the model learned it. */
internal class KnockIncomingRow(
    val requestId: String,
    val initials: String,
    val secondsLeft: Int,
)

/**
 * The pure state machine: what the last `knockState` said plus the elapsed monotonic time, and the fixed sentences for the polite live region.
 * [apply] returns the sentences (at most one per new request and one per change of the own status) -- never for a countdown tick.
 */
internal class EncounterKnockModel(
    private val now: () -> Double,
) {
    var enabled: Boolean = false
        private set
    var own: EncounterKnockOwnDto = EncounterKnockOwnDto()
        private set
    private var incomingRaw: List<EncounterKnockIncomingDto> = emptyList()
    private var learnedAt: Double = 0.0
    private val announced = HashSet<String>()
    private var lastStatus: EncounterKnockStatus = EncounterKnockStatus.NONE
    private var lastFull = false

    private fun elapsedSeconds(): Int = ((now() - learnedAt) / MS_PER_SECOND).toInt().coerceAtLeast(0)

    val status: EncounterKnockStatus get() = own.status

    /** Seconds left of the own pending request or grant. */
    fun ownSecondsLeft(): Int = (own.secondsLeft - elapsedSeconds()).coerceAtLeast(0)

    /** Seconds until the person may knock again (after a closed request). */
    fun retrySecondsLeft(): Int = (own.retryAfterSeconds - elapsedSeconds()).coerceAtLeast(0)

    val incoming: List<KnockIncomingRow>
        get() {
            val elapsed = elapsedSeconds()
            return incomingRaw.map { KnockIncomingRow(it.requestId, it.initials, (it.secondsLeft - elapsed).coerceAtLeast(0)) }
        }

    /** `true` while a countdown or an open request is on screen (the room then re-draws once a second). */
    val ticking: Boolean
        get() = own.status != EncounterKnockStatus.NONE || incomingRaw.isNotEmpty()

    /** `true` while the person waits for or holds an answer (the poll must run even without a seat). */
    val waiting: Boolean get() = own.status == EncounterKnockStatus.PENDING || own.status == EncounterKnockStatus.GRANTED

    fun apply(dto: EncounterKnockStateDto): List<String> {
        learnedAt = now()
        enabled = dto.enabled
        own = dto.own
        incomingRaw = dto.incoming
        val sentences = mutableListOf<String>()
        announced.retainAll(dto.incoming.map { it.requestId }.toSet())
        dto.incoming.forEach { row ->
            if (announced.add(row.requestId)) sentences += gettext("Jemand klopft an Ihren Tisch.")
        }
        val status = dto.own.status
        val full = dto.own.tableFull && (status == EncounterKnockStatus.GRANTED || status == EncounterKnockStatus.CLOSED)
        when {
            full && !lastFull -> sentences += gettext("Der Tisch ist inzwischen voll.")
            status != lastStatus && status == EncounterKnockStatus.GRANTED ->
                sentences += gettext("Sie sind willkommen. Bitte setzen Sie sich jetzt.")
            // a refusal and a timeout read the same, on purpose
            status != lastStatus && status == EncounterKnockStatus.CLOSED && !full ->
                sentences += gettext("Gerade keine Antwort vom Tisch. Sie können es gleich noch einmal versuchen.")
        }
        lastStatus = status
        lastFull = full
        return sentences
    }

    /** Forgets everything (the person sat down, left the room, or the room option went off). */
    fun reset() {
        enabled = false
        own = EncounterKnockOwnDto()
        incomingRaw = emptyList()
        announced.clear()
        lastStatus = EncounterKnockStatus.NONE
        lastFull = false
    }

    private companion object {
        const val MS_PER_SECOND = 1_000.0
    }
}

/** What the controller needs from the room. Every sentence is a fixed text, never data of a person. */
internal interface EncounterKnockHost {
    /** The knock picture changed: draw the tables again. */
    fun knockChanged()

    /** A fixed sentence for the polite live region of the table events. */
    fun announce(sentence: String)

    /** The table list is stale (`NOT_NEEDED`, a full table): reload it soon. */
    fun requestTablesRefresh()

    /**
     * The server says knocking is off (the room option was switched off while the room was open): knock no more. [table]/[seat] = the
     * request that was refused for this reason (`null` = found out by the poll): the host sits the person down the ordinary way.
     */
    fun knockingOff(
        table: Int?,
        seat: Int?,
    ) {}

    /** The server says knocking is on (the room option was switched on while the room was open, the poll found out). */
    fun knockingOn() {}

    /** Nobody sits at the table (any more): sit down the ordinary way. */
    fun sitDownFree(
        table: Int,
        seat: Int?,
    )
}

/** The RPCs of knocking. Never throws except for cancellation; a failed poll is silent (the next one corrects). */
internal class EncounterKnockController(
    private val spaceId: String,
    private val host: EncounterKnockHost,
    now: () -> Double,
    private val service: () -> IEncounterSpaceService = { rpcService<IEncounterSpaceService>() },
) {
    val model = EncounterKnockModel(now)

    /** The seat the person clicked at the occupied table; used when the grant arrives. Memory only. */
    var wishSeat: Int? = null
        private set
    private var busy = false

    /** Asks the server for the own request and the requests at the own table, and says what is new. */
    suspend fun refresh() {
        val dto =
            try {
                service().knockState(spaceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return
            }
        model.apply(dto).forEach { host.announce(it) }
        if (dto.enabled) host.knockingOn() else host.knockingOff(table = null, seat = null)
        host.knockChanged()
    }

    /** The person asks to sit at the occupied [table]; [seat] is the seat they clicked (or `null`). */
    suspend fun knock(
        table: Int,
        seat: Int?,
    ) {
        if (busy) return
        busy = true
        try {
            wishSeat = seat
            val answer =
                try {
                    service().knock(spaceId, table)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ForbiddenException) {
                    // knocking was switched off meanwhile (or the person may not sit): the host decides whether the plain join is still open
                    host.knockingOff(table = table, seat = seat)
                    return
                } catch (e: Throwable) {
                    host.announce(gettext("Bitte warten Sie einen Moment und versuchen Sie es erneut."))
                    return
                }
            when (answer.outcome) {
                EncounterKnockOutcome.PENDING -> host.announce(gettext("Sie haben angeklopft. Bitte warten Sie auf die Antwort."))
                EncounterKnockOutcome.NOT_NEEDED -> {
                    host.requestTablesRefresh()
                    host.sitDownFree(table, seat)
                }
                EncounterKnockOutcome.COOLDOWN ->
                    host.announce(gettext("Bitte warten Sie noch %1 Sekunden, bevor Sie erneut anklopfen.", answer.retryAfterSeconds))
                EncounterKnockOutcome.BUSY -> host.announce(gettext("Sie haben bereits angeklopft."))
                EncounterKnockOutcome.TABLE_BUSY -> host.announce(gettext("Der Tisch ist inzwischen voll."))
            }
        } finally {
            busy = false
        }
        refresh()
    }

    /** Takes the request back (and drops a grant). */
    suspend fun withdraw() {
        try {
            service().withdrawKnock(spaceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // the request ends by itself within a minute
        }
        wishSeat = null
        refresh()
    }

    /** A person at the table answers; the sentence is the same for yes and no. */
    suspend fun answer(
        requestId: String,
        accept: Boolean,
    ) {
        val reply =
            try {
                service().answerKnock(spaceId, requestId, accept)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                host.announce(gettext("Bitte warten Sie einen Moment und versuchen Sie es erneut."))
                return
            }
        host.announce(
            when (reply) {
                EncounterKnockReply.ACCEPTED, EncounterKnockReply.DECLINED -> gettext("Antwort gesendet.")
                EncounterKnockReply.TABLE_FULL -> gettext("Der Tisch ist voll.")
                EncounterKnockReply.GONE, EncounterKnockReply.ALREADY_ANSWERED -> gettext("Die Anfrage ist nicht mehr offen.")
            },
        )
        refresh()
    }

    /** The person sits down (or the room option is off): nothing of the knock state is kept. */
    fun reset() {
        wishSeat = null
        model.reset()
        host.knockChanged()
    }
}
