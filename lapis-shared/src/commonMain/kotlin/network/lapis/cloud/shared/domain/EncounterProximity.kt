package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/*
 * Welle V1.9.362 (encounter room stage 3, wave 4) -- "Hoeren in der Naehe" (proximity audio). Pure functions and constants shared between
 * server (subscription planner) and client (gain/balance of the audio graph). No platform API.
 *
 * **Privacy by construction**: nothing here carries a person, a position or a time. Subscriptions and proximity relations exist only in
 * memory (server planner, browser audio graph). The open area is NOT a confidentiality boundary: others nearby may hear along.
 */

/** Inside this distance (tiles) the gain is full. */
const val ENCOUNTER_PROXIMITY_FULL_GAIN_TILES = 1.5

/** Subscribe within this distance; the gain is exactly 0 from here on (also the radius of the ring on the map). */
const val ENCOUNTER_PROXIMITY_HEAR_TILES = 4.0

/** Hysteresis: a subscription is kept up to this distance. */
const val ENCOUNTER_PROXIMITY_KEEP_TILES = 5.0

/** A subscription outside [ENCOUNTER_PROXIMITY_KEEP_TILES] is dropped only after this long. */
const val ENCOUNTER_PROXIMITY_LINGER_MS = 1_500L

/** Sources a listener normally holds. */
const val ENCOUNTER_PROXIMITY_TARGET_SOURCES = 6

/** Hard upper bound of simultaneous subscriptions per listener (including lingering and pending ones). */
const val ENCOUNTER_PROXIMITY_MAX_SOURCES = 8

/** A new candidate displaces the worst kept source only with at least this much distance advantage (tiles). */
const val ENCOUNTER_PROXIMITY_DISPLACE_MARGIN = 1.0

/** Horizontal distance (tiles) that maps to the full balance. */
const val ENCOUNTER_PROXIMITY_PAN_SPAN_TILES = 4.0

/** Largest balance magnitude (the stereo image is deliberately narrow). */
const val ENCOUNTER_PROXIMITY_PAN_MAX = 0.5

/** Coordinator tick. */
const val ENCOUNTER_PROXIMITY_TICK_MS = 200L

/** At most one subscription call per listener in this interval (also: no flip of one pair faster than this). */
const val ENCOUNTER_PROXIMITY_LISTENER_MIN_INTERVAL_MS = 400L

/** Global budget of subscription calls per second. */
const val ENCOUNTER_PROXIMITY_GLOBAL_CALLS_PER_SECOND = 40

/** Time constant of the gain ramp in the browser. */
const val ENCOUNTER_PROXIMITY_GAIN_TIME_CONSTANT_S = 0.08

/** Most listeners handled per session. */
const val ENCOUNTER_PROXIMITY_MAX_LISTENERS = 25

/** Data-channel topic of the proximity state packet. Sent ONLY by the server through `sendDataTo`, only to members. */
const val ENCOUNTER_PROXIMITY_TOPIC = "lapis-encounter-proximity"

/** Largest proximity packet in bytes. Longer packets are dropped unread. */
const val ENCOUNTER_PROXIMITY_MAX_PAYLOAD_BYTES = 96

/** Wire version (field `v`). */
const val ENCOUNTER_PROXIMITY_WIRE_VERSION = 1

/** Euclidean distance in tiles. */
fun encounterProximityDistance(
    ax: Int,
    ay: Int,
    bx: Int,
    by: Int,
): Double {
    val dx = (ax - bx).toDouble()
    val dy = (ay - by).toDouble()
    return sqrt(dx * dx + dy * dy)
}

/** Gain for distance [d] (tiles): 1 up to 1.5, a quarter cosine down to exactly 0 at 4.0. NaN yields 0, negative values 1. */
fun encounterProximityGain(d: Double): Double {
    if (d.isNaN()) return 0.0
    if (d <= ENCOUNTER_PROXIMITY_FULL_GAIN_TILES) return 1.0
    if (d >= ENCOUNTER_PROXIMITY_HEAR_TILES) return 0.0
    val t = (d - ENCOUNTER_PROXIMITY_FULL_GAIN_TILES) / (ENCOUNTER_PROXIMITY_HEAR_TILES - ENCOUNTER_PROXIMITY_FULL_GAIN_TILES)
    return cos(t * PI / 2).coerceIn(0.0, 1.0)
}

/** Narrow stereo balance in -0.5..0.5 for a horizontal offset [dx] (tiles); 0 when [mono]. */
fun encounterProximityPan(
    dx: Double,
    mono: Boolean,
): Double {
    if (mono || dx.isNaN()) return 0.0
    return (dx / ENCOUNTER_PROXIMITY_PAN_SPAN_TILES).coerceIn(-1.0, 1.0) * ENCOUNTER_PROXIMITY_PAN_MAX
}

/** Everybody within [ENCOUNTER_PROXIMITY_HEAR_TILES] of [self] (not [self] itself), nearest first, ties by member id, at most [max]. */
fun encounterProximityInEarshot(
    self: EncounterMapPositionDto?,
    others: List<EncounterMapPositionDto>,
    max: Int = ENCOUNTER_MAP_NEAR_NAMES_MAX,
): List<EncounterMapPositionDto> {
    if (self == null) return emptyList()
    return others
        .asSequence()
        .filter { it.memberId != self.memberId }
        .map { it to encounterProximityDistance(ax = self.x, ay = self.y, bx = it.x, by = it.y) }
        .filter { it.second <= ENCOUNTER_PROXIMITY_HEAR_TILES }
        .sortedWith(compareBy({ it.second }, { it.first.memberId }))
        .take(max)
        .map { it.first }
        .toList()
}

/** State of the room function: [active] and an opaque [epoch] (changes with every activation). No person, no position. */
@Serializable
data class EncounterProximityStateDto(
    val active: Boolean,
    val epoch: String,
    /**
     * V1.9.366: monotonic generation of the state (bumped by the server on EVERY activate/deactivate). A client ignores any state whose
     * generation is lower than the highest it has seen, so a late "off" can never undo a newer "on". 0 = legacy (always applied).
     */
    val generation: Long = 0,
)

/** Short-lived join credential for the proximity room (microphone publish only, no subscribe, no data). */
@Serializable
data class EncounterProximityTokenDto(
    val url: String,
    val token: String,
    val expiresAt: LocalDateTime,
)

/** The wire payload `{"v":1,"on":true,"epoch":"...","g":123}` (`g` = [EncounterProximityStateDto.generation], V1.9.366). */
fun encounterProximityPayload(state: EncounterProximityStateDto): String =
    """{"v":$ENCOUNTER_PROXIMITY_WIRE_VERSION,"on":${state.active},"epoch":"${state.epoch.filter {
        it.isLetterOrDigit() || it == '-'
    }}","g":${state.generation.coerceAtLeast(
        0,
    )}}"""

/**
 * Parses a proximity packet. `null` if [fromParticipant] (a forgery), the size is outside the limit, keys other than `v`/`on`/`epoch`/`g` occur, `g` (optional, absent = 0) is not a non-negative integer,
 * the version differs, `on` is not a boolean or the epoch is not 1..64 characters of letters, digits and `-`. Never throws.
 */
fun encounterProximityPacket(
    fromParticipant: Boolean,
    payload: ByteArray,
): EncounterProximityStateDto? {
    if (fromParticipant || payload.size !in 1..ENCOUNTER_PROXIMITY_MAX_PAYLOAD_BYTES) return null
    return try {
        val obj = Json.parseToJsonElement(payload.decodeToString()) as? JsonObject ?: return null
        if (!obj.keys.all { it == "v" || it == "on" || it == "epoch" || it == "g" }) return null
        val v = (obj["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
        if (v != ENCOUNTER_PROXIMITY_WIRE_VERSION) return null
        val onPrimitive = (obj["on"] as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
        val on =
            when (onPrimitive.content) {
                "true" -> true
                "false" -> false
                else -> return null
            }
        val epoch = (obj["epoch"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (epoch.length !in 1..64 || !epoch.all { it.isLetterOrDigit() || it == '-' }) return null
        val generation =
            if ("g" in obj) {
                (obj["g"] as? JsonPrimitive)
                    ?.takeIf { !it.isString }
                    ?.content
                    ?.toLongOrNull()
                    ?.takeIf { it >= 0 } ?: return null
            } else {
                0L
            }
        EncounterProximityStateDto(active = on, epoch = epoch, generation = generation)
    } catch (e: Exception) {
        null
    }
}

/** V1.9.363: calls per second one session may send to LiveKit (own bucket, in addition to the global one). */
const val ENCOUNTER_PROXIMITY_SESSION_CALLS_PER_SECOND = 20

/** V1.9.363: hard bound of believed subscriptions of one session (every listener at the per-listener maximum). */
const val ENCOUNTER_PROXIMITY_MAX_SESSION_SUBSCRIPTIONS = ENCOUNTER_PROXIMITY_MAX_LISTENERS * ENCOUNTER_PROXIMITY_MAX_SOURCES

/** V1.9.363: after a moderator switches proximity audio off the sound runs on this long, so clients fade it out softly. */
const val ENCOUNTER_PROXIMITY_FADE_GRACE_MS = 300L
