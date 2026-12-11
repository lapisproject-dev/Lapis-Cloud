package network.lapis.cloud.client.encounter

import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.encounterProximityDistance
import network.lapis.cloud.shared.domain.encounterProximityGain
import network.lapis.cloud.shared.domain.encounterProximityPan
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * V1.9.362 -- the DOM-free part of "Hoeren in der Naehe" in the browser: reconnect delays, the mapping from a balance to a panner position and the
 * per-source audio settings derived from the positions. Nothing here touches a browser API, stores anything or names a person.
 */

/** Delays (ms) before the 1st..4th reconnect attempt of the proximity room: 2, 5, 10 and 30 seconds. After that the person decides ("Erneut verbinden"). */
internal val ENCOUNTER_PROXIMITY_RECONNECT_MS: List<Long> = listOf(2_000L, 5_000L, 10_000L, 30_000L)

/** The delay before attempt number [attempt] (0-based), or `null` when the automatic attempts are used up. */
internal fun encounterProximityReconnectDelay(attempt: Int): Long? = ENCOUNTER_PROXIMITY_RECONNECT_MS.getOrNull(attempt)

/** The position of a `PannerNode` (x, z) for a balance in -0.5..0.5 (equal-power: x = sin(p * pi / 2), z = -cos(p * pi / 2)). */
internal fun encounterProximityPannerPosition(balance: Double): Pair<Double, Double> = sin(balance * PI / 2) to -cos(balance * PI / 2)

/** What one remote source sounds like right now. */
internal data class EncounterProximitySetting(
    val gain: Double,
    val balance: Double,
)

/** Gain and balance of [other] as heard by [self] (a pure function of the two positions; [mono] switches the balance off). */
internal fun encounterProximitySettingFor(
    self: EncounterMapPositionDto,
    other: EncounterMapPositionDto,
    mono: Boolean,
): EncounterProximitySetting {
    val d = encounterProximityDistance(self.x, self.y, other.x, other.y)
    return EncounterProximitySetting(
        gain = encounterProximityGain(d),
        balance = encounterProximityPan(dx = (other.x - self.x).toDouble(), mono = mono),
    )
}

/** What the map view draws for proximity audio: whether the function is on, and whose microphone is open (ids only, no name). */
internal class EncounterProximityMapView(
    val active: Boolean,
    val openMics: Set<String>,
)
