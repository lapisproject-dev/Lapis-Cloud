package network.lapis.cloud.client

import kotlin.test.Test
import kotlin.test.assertEquals

class UuidAbbreviationTest {
    private val a = "3f2a9c1e-1b2c-4d3e-8f90-0123456789ab"
    private val b = "AABBCCDD-0000-1111-2222-333344445555"

    @Test
    fun shortensASingleUuid() = assertEquals("Beitrag 3f2a9c1e…", abbreviateUuids("Beitrag $a"))

    @Test
    fun shortensSeveralUuidsAndKeepsCase() {
        assertEquals("x 3f2a9c1e… und AABBCCDD… y", abbreviateUuids("x $a und $b y"))
    }

    @Test
    fun textWithoutUuidIsUnchanged() {
        assertEquals("Mitgliedsbeitrag 2026", abbreviateUuids("Mitgliedsbeitrag 2026"))
        assertEquals("", abbreviateUuids(""))
    }

    @Test
    fun noPartialMatchInsideALongerHexRun() {
        val longer = "ff$a"
        assertEquals(longer, abbreviateUuids(longer))
        assertEquals("$a-ff", abbreviateUuids("$a-ff"))
        assertEquals("${a}0", abbreviateUuids("${a}0"))
    }

    @Test
    fun uuidNextToPunctuationIsShortened() {
        assertEquals("(3f2a9c1e…), 3f2a9c1e….", abbreviateUuids("($a), $a."))
        assertEquals("[AABBCCDD…]", abbreviateUuids("[$b]"))
    }
}
