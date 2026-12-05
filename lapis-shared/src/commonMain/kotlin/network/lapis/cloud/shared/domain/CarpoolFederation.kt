package network.lapis.cloud.shared.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable

/*
 * V1.9.311 "Mitfahrzentrale-Foederation" W1 (foundation) -- see docs/architecture/carpool-federation.adoc.
 *
 * Nothing is sent to another server in this wave. This file holds the ONE projection from a trip to the short hint a partner organisation may
 * see, and the ONE eligibility rule. The client preview and (from wave 2) the server feed call the SAME functions, so what the owner sees in the
 * preview is by construction what a partner receives. No Lookbehind and no `\d` here: the code runs on the JVM and in Kotlin/JS alike.
 */

/**
 * The short hint about a trip that a partner organisation may receive: the day and the first two digits of the postcode of the start and of the
 * destination (a rough region of roughly a hundred kilometres across). NOTHING else: no place text, no time, no seats, no notes, no name, no
 * internal id. [teaserId] is a pseudonymous id that is NOT derivable from the trip id by anyone outside this server (wave 2).
 */
@Serializable
data class CarpoolTeaser(
    val teaserId: String,
    val departureDate: LocalDate,
    val fromPostcodeArea: String,
    val toPostcodeArea: String,
) {
    init {
        require(AREA.matches(fromPostcodeArea)) { "invalid from postcode area" }
        require(AREA.matches(toPostcodeArea)) { "invalid to postcode area" }
        require(ID.matches(teaserId)) { "invalid teaser id" }
    }

    companion object {
        private val AREA = Regex("^[0-9]{2}$")
        private val ID = Regex("^[A-Za-z0-9_-]{16,64}$")

        /** A syntactically valid id used ONLY for the local preview in the client. It is never sent anywhere. */
        const val PREVIEW_ID = "local-preview-only"
    }
}

object CarpoolFederationLimits {
    const val MIN_HOPS = 1
    const val DEFAULT_HOPS = 2
    const val MAX_HOPS = 3

    /** A trip is shared at most this many days before departure. */
    const val MAX_DAYS_AHEAD = 90
}

fun clampHopLimit(n: Int): Int = n.coerceIn(CarpoolFederationLimits.MIN_HOPS, CarpoolFederationLimits.MAX_HOPS)

/**
 * The first two digits of the postcode in [place], or null. A postcode is the FIRST run of exactly five ASCII digits `0-9` (a longer or shorter
 * run is no postcode; `D-` / `DE-` stand before the digits and do not matter). The value must lie in 01001..99998. If the FIRST such run is out of
 * range the result is null -- the next run is NOT tried. Fullwidth or other Unicode digits never match.
 */
fun extractPostcodeArea(place: String): String? {
    var i = 0
    while (i < place.length) {
        if (place[i] in '0'..'9') {
            var j = i
            while (j < place.length && place[j] in '0'..'9') j++
            if (j - i == 5) {
                val value = place.substring(i, j).toInt()
                return if (value in 1001..99998) place.substring(i, i + 2) else null
            }
            i = j
        } else {
            i++
        }
    }
    return null
}

/**
 * THE projection. It takes only the three source fields on purpose -- no row, no DTO -- so it structurally cannot see anything else. Null when
 * the start or the destination carries no postcode (such a trip cannot be shared).
 */
fun projectCarpoolTeaser(
    fromPlace: String,
    toPlace: String,
    departureDate: LocalDate,
    teaserId: String,
): CarpoolTeaser? {
    val from = extractPostcodeArea(fromPlace) ?: return null
    val to = extractPostcodeArea(toPlace) ?: return null
    return CarpoolTeaser(teaserId = teaserId, departureDate = departureDate, fromPostcodeArea = from, toPostcodeArea = to)
}

/**
 * Everything the eligibility decision needs. "The trip still exists" is implied: only existing rows are loaded. There is no event link and no
 * cancelled status on `carpool_posting`, so nothing of that kind is checked.
 */
data class CarpoolTeaserEligibility(
    val type: CarpoolPostingType,
    val optIn: Boolean,
    val instanceEnabled: Boolean,
    val partnerSharing: Boolean,
    val partnerActive: Boolean,
    val partnerBlocked: Boolean,
    val authorActive: Boolean,
    val departureDate: LocalDate,
    val seatsOffered: Int?,
    val confirmedCount: Int,
    val fromPlace: String,
    val toPlace: String,
)

/** True only if EVERY condition holds. [today] is the organisation's day (not a fixed zone). */
fun isCarpoolTeaserEligible(
    e: CarpoolTeaserEligibility,
    today: LocalDate,
): Boolean {
    if (e.type != CarpoolPostingType.OFFER || !e.optIn || !e.instanceEnabled) return false
    if (!e.partnerSharing || !e.partnerActive || e.partnerBlocked) return false
    if (!e.authorActive) return false
    if (e.departureDate < today || e.departureDate > today.plus(CarpoolFederationLimits.MAX_DAYS_AHEAD, DateTimeUnit.DAY)) return false
    val seats = e.seatsOffered ?: return false
    if (e.confirmedCount >= seats) return false
    return projectCarpoolTeaser(
        fromPlace = e.fromPlace,
        toPlace = e.toPlace,
        departureDate = e.departureDate,
        teaserId = CarpoolTeaser.PREVIEW_ID,
    ) != null
}

/** Settings of the exchange (admin view). */
@Serializable
data class CarpoolFederationSettingsDto(
    val enabled: Boolean,
    val hopLimit: Int,
    /** V1.9.312: the key that derives the pseudonymous teaser ids is configured (`LAPIS_SECRET_ENCRYPTION_KEY`); without it the teaser feed refuses every request. */
    val feedKeyAvailable: Boolean = false,
    /** V1.9.312: requests the teaser feed refused since the server started (all causes together; never says which). */
    val feedRefusedSinceStart: Long = 0,
    /** V1.9.312: requests the teaser feed answered with 429 since the server started. */
    val feedRateLimitedSinceStart: Long = 0,
    /** V1.9.313: withdrawals still live (reported to partners for up to 14 days): pseudonymous id and day only. */
    val carpoolWithdrawalsActive: Int = 0,
    /** V1.9.314 (wave 4): hints received from partners that are cached right now (pseudonymous, not shown to members yet). */
    val carpoolReceivedHintsTotal: Int = 0,
    /** V1.9.314: received hints this server rejected since it started (bad signature, bad format, over a limit; all causes together). */
    val carpoolReceivedRejectedSinceStart: Long = 0,
    /** V1.9.314: received hints dropped because no key of their origin is known (hop 2 and further need the partner recursion). */
    val carpoolReceivedUnknownOriginKeySinceStart: Long = 0,
    /** V1.9.318 (wave 6): when this server process started (the counters below count from then; they are in memory and start at 0 after every restart). */
    val serverStartedAt: LocalDateTime? = null,
    val feedServedSinceStart: Long = 0,
    val feedNotModifiedSinceStart: Long = 0,
    /** Stored received rows INCLUDING expired ones that the retention sweep has not deleted yet (makes a lagging retention visible). */
    val carpoolReceivedStoredRows: Int = 0,
    /** Live local blocks set by a partner's withdrawal report. */
    val carpoolReceivedBlocksActive: Int = 0,
    val carpoolReceivedAcceptedSinceStart: Long = 0,
    val carpoolReceivedExpiredDeletedSinceStart: Long = 0,
    /** Rejected received hints by cause; the keys are [CarpoolReceivedRejectReason] names, nothing else. */
    val carpoolReceivedRejectedByReason: Map<String, Long> = emptyMap(),
    /** Pulls that were postponed to the next tick because the per-tick item budget was used up. */
    val carpoolPullBudgetDeferredSinceStart: Long = 0,
    /** Pass-on withdrawals that were not written because the relay tombstone cap was reached. */
    val carpoolRelayTombstonesSkippedSinceStart: Long = 0,
)

/**
 * V1.9.318 (wave 6): the state of the pull of one partner, derived from the failure counter alone. READY = no failure; BACKING_OFF = failing, the
 * retry interval grows; PAUSED = from [CarpoolPullStates.PAUSE_AFTER_FAILURES] failures on, the interval sits at its 24-hour cap (one trial a day).
 */
@Serializable
enum class CarpoolPullState {
    READY,
    BACKING_OFF,
    PAUSED,
}

object CarpoolPullStates {
    /** The retry interval doubles from 15 minutes; after 8 failures it reaches the 24-hour cap. */
    const val PAUSE_AFTER_FAILURES = 8

    fun of(failures: Int): CarpoolPullState =
        when {
            failures <= 0 -> CarpoolPullState.READY
            failures < PAUSE_AFTER_FAILURES -> CarpoolPullState.BACKING_OFF
            else -> CarpoolPullState.PAUSED
        }
}

/** V1.9.318 (wave 6): why a received hint was not taken. Names only ever leave the server as counts. */
@Serializable
enum class CarpoolReceivedRejectReason {
    SIGNATURE,
    UNKNOWN_ORIGIN_KEY,
    FORMAT,
    HOP_LIMIT,
    EXPIRED,
    BLOCKED,
    CAPACITY,
}

/** V1.9.314 (wave 4): why the last pull of the carpool teaser feed of a partner failed. Codes only; never a body, never an address. */
@Serializable
enum class CarpoolPullErrorCode {
    NOT_PUBLIC_ADDRESS,
    REDIRECT,
    HTTP_STATUS,
    UNAVAILABLE,
    RATE_LIMITED,
    WRONG_CONTENT_TYPE,
    TOO_LARGE,
    TIMEOUT,
    TLS,
    UNREACHABLE,
    MALFORMED,
    SCHEMA,
    NO_OWN_KEY,
    INTERNAL,
}

/** V1.9.314 (wave 4): the outcome of the last pull of a partner. */
@Serializable
enum class CarpoolPullStatus {
    OK,
    NOT_MODIFIED,
    FAILED,
}

/** What a member needs to know: is the exchange switched on at all (the owner dialog shows the consent box only then). */
@Serializable
data class CarpoolFederationAvailabilityDto(
    val enabled: Boolean,
)

/** After-snapshot of an [AuditEntityType.CARPOOL_FEDERATION_OPT_IN] entry: the new state only -- no place, no date, no text. */
@Serializable
data class CarpoolFederationOptInAuditSnapshot(
    val optIn: Boolean,
)

/** After-snapshot of an [AuditEntityType.CARPOOL_FEDERATION_FEED] entry: how many hints were handed out and whether the list was complete -- nothing else. */
@Serializable
data class CarpoolFederationFeedAuditSnapshot(
    val itemCount: Int,
    val complete: Boolean,
    /** V1.9.313: how many withdrawals the answer carried (the count only). */
    val withdrawnCount: Int = 0,
)

/**
 * V1.9.317 (wave 5): a hint of a partner organisation as an ACTIVE member sees it. Exactly four fields: the day, the two postcode areas and the host of
 * the origin server. No teaser id, no hops, no path, no source, no timestamps (pinned by a tripwire).
 */
@Serializable
data class PartnerCarpoolHintDto(
    val departureDate: LocalDate,
    val fromPostcodeArea: String,
    val toPostcodeArea: String,
    val originHost: String,
)

/** One page of received hints, sorted by day. [hasMore] is `false` on the last reachable page ([PartnerCarpoolHintLimits.MAX_PAGE]). */
@Serializable
data class PartnerCarpoolHintPageDto(
    val items: List<PartnerCarpoolHintDto>,
    val hasMore: Boolean,
    /** V1.9.357: one entry per distinct origin host of [items]. */
    val origins: List<PartnerOriginInfoDto> = emptyList(),
)

/**
 * V1.9.317 (wave 5): where an own hint can go. [partners] are the labels of the direct partners that can really pull our feed right now (at most
 * [PartnerCarpoolHintLimits.MAX_REACH_PARTNERS]; [partnersTruncated] says that more exist -- a flag, not a count). [maxHops] is the upper bound of the
 * pass-on (1 = direct partners only). Empty / 0 while the exchange is off.
 */
@Serializable
data class CarpoolFederationReachDto(
    val enabled: Boolean,
    val partners: List<String>,
    val maxHops: Int,
    val partnersTruncated: Boolean = false,
)

object PartnerCarpoolHintLimits {
    const val PAGE_SIZE = 100
    const val MAX_PAGE = 9
    const val MAX_REACH_PARTNERS = 50
}
