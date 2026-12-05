package network.lapis.cloud.client

import network.lapis.cloud.shared.domain.PartnerOriginInfoDto
import network.lapis.cloud.shared.domain.PartnerServerKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** V1.9.357 -- the origin lookup of the hint pages. */
class PartnerOriginUiTest {
    @Test
    fun aKnownHostKeepsItsInfoAndAnUnknownOneIsForeignWithoutACountry() {
        val known = PartnerOriginInfoDto(host = "a.example", kind = PartnerServerKind.PARTNER, countryCode = "AT")
        val map = mapOf(known.host to known)
        assertEquals(known, originInfoFor("a.example", map))
        val unknown = originInfoFor("b.example", map)
        assertEquals(PartnerServerKind.FOREIGN, unknown.kind)
        assertNull(unknown.countryCode)
    }
}
