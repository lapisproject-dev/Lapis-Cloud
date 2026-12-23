package network.lapis.cloud.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DonationWidgetReasonTest {
    @Test
    fun everyKnownCode_isPlainLanguageWithoutTheCode() {
        for (code in listOf("EMBED_DISABLED", "STRIPE_NOT_CONFIGURED", "GATEWAY_DISABLED", "AMOUNT_RANGE_EMPTY")) {
            val text = donationWidgetReasonText(code)
            assertTrue(text.isNotBlank())
            assertFalse(text.contains("_"), text)
            assertFalse(text == donationWidgetReasonText(null), code)
        }
    }

    @Test
    fun unknownOrMissingCode_saysTheReasonIsUnknown() {
        assertEquals("Der Grund ist nicht bekannt.", donationWidgetReasonText(null))
        assertEquals("Der Grund ist nicht bekannt.", donationWidgetReasonText("SOMETHING_NEW"))
    }
}
