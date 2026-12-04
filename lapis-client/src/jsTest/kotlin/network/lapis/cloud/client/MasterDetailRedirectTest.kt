package network.lapis.cloud.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** V1.9.355: old query deep links -> the record page; anything that is not a UUID stays on the list. */
class MasterDetailRedirectTest {
    private val id = "0b8a1d2e-1c3f-4a5b-9c7d-1234567890ab"

    @Test
    fun anOpenItemQueryLeadsToItsPage() {
        assertEquals("/open-items/$id", legacyRecordRedirect("#/open-items?item=$id", "item", Routes.OPEN_ITEMS))
    }

    @Test
    fun anImportQueryLeadsToItsPage() {
        assertEquals("/bank-import/$id", legacyRecordRedirect("#/bank-import?import=$id", "import", Routes.BANK_IMPORT))
    }

    @Test
    fun anythingThatIsNotAUuidStaysOnTheList() {
        for (value in listOf("", "../x", "..%2Fx", "%3Cscript%3E", "https%3A%2F%2Fevil.example", "$id%2F..%2Fadmin", "abc")) {
            assertNull(legacyRecordRedirect("#/open-items?item=$value", "item", Routes.OPEN_ITEMS), value)
            assertNull(legacyRecordRedirect("#/bank-import?import=$value", "import", Routes.BANK_IMPORT), value)
        }
        assertNull(legacyRecordRedirect("#/open-items", "item", Routes.OPEN_ITEMS))
    }

    @Test
    fun theAuditLogLinksToThePageOfAnOpenItem() {
        assertEquals(
            detailRoute(Routes.OPEN_ITEMS, id),
            auditEntityRoute(network.lapis.cloud.shared.domain.AuditEntityType.OPEN_ITEM, id),
        )
    }
}
