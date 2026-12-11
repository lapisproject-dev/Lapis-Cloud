package network.lapis.cloud.shared.domain

import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.362 -- proximity audio: the gain curve, the pan, the earshot list and the strict packet parser. */
class EncounterProximityTest {
    private fun pos(
        id: String,
        x: Int,
        y: Int,
    ) = EncounterMapPositionDto(memberId = id, x = x, y = y, facing = EncounterMapFacing.NORTH, initials = "AB")

    private fun parse(text: String) = encounterProximityPacket(fromParticipant = false, payload = text.encodeToByteArray())

    @Test
    fun gainIsOneUpToOnePointFiveAQuarterCosineInBetweenAndZeroFromFour() {
        assertEquals(1.0, encounterProximityGain(0.0))
        assertEquals(1.0, encounterProximityGain(1.5))
        assertTrue(abs(encounterProximityGain(2.75) - 0.7071) < 0.001)
        assertEquals(0.0, encounterProximityGain(4.0))
        assertEquals(0.0, encounterProximityGain(10.0))
    }

    @Test
    fun gainNeverRisesWithDistanceNanIsSilentNegativeIsFull() {
        var last = 1.0
        var d = 0.0
        while (d <= 6.0) {
            val g = encounterProximityGain(d)
            assertTrue(g <= last)
            last = g
            d += 0.05
        }
        assertEquals(0.0, encounterProximityGain(Double.NaN))
        assertEquals(1.0, encounterProximityGain(-3.0))
    }

    @Test
    fun panIsClampedToHalfAndZeroInMono() {
        assertEquals(0.5, encounterProximityPan(dx = 100.0, mono = false))
        assertEquals(-0.5, encounterProximityPan(dx = -100.0, mono = false))
        assertEquals(0.25, encounterProximityPan(dx = 2.0, mono = false))
        assertEquals(0.0, encounterProximityPan(dx = 3.0, mono = true))
        assertEquals(0.0, encounterProximityPan(dx = Double.NaN, mono = false))
    }

    @Test
    fun distanceIsEuclidean() {
        assertEquals(5.0, encounterProximityDistance(ax = 0, ay = 0, bx = 3, by = 4))
    }

    @Test
    fun earshotIsWithinFourTilesWithoutSelfNearestFirstTiesByIdAndCapped() {
        val me = pos(id = "me", x = 5, y = 5)
        val others =
            listOf(
                pos(id = "b", x = 6, y = 5),
                pos(id = "a", x = 4, y = 5),
                pos(id = "far", x = 10, y = 5),
                pos(id = "edge", x = 9, y = 5),
                pos(id = "over", x = 9, y = 6),
                me,
            )
        assertEquals(listOf("a", "b", "edge"), encounterProximityInEarshot(self = me, others = others).map { it.memberId })
        assertEquals(listOf("a"), encounterProximityInEarshot(self = me, others = others, max = 1).map { it.memberId })
        assertEquals(emptyList(), encounterProximityInEarshot(self = null, others = others))
        val many = (0 until 20).map { pos(id = "m$it", x = 5 + it % 2, y = 5) }
        assertEquals(ENCOUNTER_MAP_NEAR_NAMES_MAX, encounterProximityInEarshot(self = me, others = many).size)
    }

    @Test
    fun theStateDtoSurvivesTheWire() {
        val state = EncounterProximityStateDto(active = true, epoch = "abc")
        val text = Json.encodeToString(EncounterProximityStateDto.serializer(), state)
        assertEquals(state, Json.decodeFromString(EncounterProximityStateDto.serializer(), text))
    }

    @Test
    fun thePacketRoundTripsAndRejectsForgeryAndTampering() {
        val payload = encounterProximityPayload(EncounterProximityStateDto(active = true, epoch = "ab12-CD")).encodeToByteArray()
        assertEquals(
            EncounterProximityStateDto(active = true, epoch = "ab12-CD"),
            encounterProximityPacket(fromParticipant = false, payload = payload),
        )
        assertNull(encounterProximityPacket(fromParticipant = true, payload = payload))
        assertNull(parse("""{"v":2,"on":true,"epoch":"x"}"""))
        assertNull(parse("""{"v":1,"on":"true","epoch":"x"}"""))
        assertNull(parse("""{"v":1,"on":true,"epoch":"x","extra":1}"""))
        assertNull(parse("""{"v":1,"on":true}"""))
        assertNull(parse("""{"v":1,"on":true,"epoch":"has space"}"""))
        assertNull(parse("""{"v":1,"on":true,"epoch":""}"""))
        assertNull(parse("""{"v":1,"on":true,"epoch":"${"x".repeat(65)}"}"""))
        assertNull(parse("[]"))
        assertNull(parse("not json"))
        assertNull(encounterProximityPacket(fromParticipant = false, payload = ByteArray(0)))
        assertNull(
            encounterProximityPacket(
                fromParticipant = false,
                payload = ByteArray(ENCOUNTER_PROXIMITY_MAX_PAYLOAD_BYTES + 1) { 'a'.code.toByte() },
            ),
        )
    }

    @Test
    fun anEpochWithUnsafeCharactersCannotBeInjectedIntoThePayload() {
        val text = encounterProximityPayload(EncounterProximityStateDto(active = false, epoch = "a\",\"on\":true"))
        assertFalse(text.contains("\"on\":true"))
    }
}
