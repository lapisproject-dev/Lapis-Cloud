package network.lapis.cloud.client

import network.lapis.cloud.shared.domain.EventVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.344 -- the pure decisions of the consent box in the event form. */
class TranslationConsentUiTest {
    @Test
    fun theBoxIsOfferedWhenTheInstanceCanTranslateOrAConsentMustStayRevocableButNeverForASeries() {
        assertTrue(TranslationConsentUi.shouldShowConsent(available = true, storedConsent = false, seriesLocked = false))
        assertTrue(TranslationConsentUi.shouldShowConsent(available = false, storedConsent = true, seriesLocked = false))
        assertFalse(TranslationConsentUi.shouldShowConsent(available = false, storedConsent = false, seriesLocked = false))
        assertFalse(TranslationConsentUi.shouldShowConsent(available = true, storedConsent = false, seriesLocked = true))
        assertFalse(TranslationConsentUi.shouldShowConsent(available = true, storedConsent = true, seriesLocked = true))
    }

    @Test
    fun theHintAddsTheNotPublicLineForEveryVisibilityButPublic() {
        assertEquals(1, TranslationConsentUi.hintLines(EventVisibility.PUBLIC).size)
        for (visibility in EventVisibility.entries.filter { it != EventVisibility.PUBLIC }) {
            val lines = TranslationConsentUi.hintLines(visibility)
            assertEquals(2, lines.size)
            assertTrue(lines.last().contains("öffentlichen Veranstaltungen"), lines.last())
        }
    }

    @Test
    fun theRevokeNoticeAppearsOnlyWhenAStoredConsentIsBeingWithdrawn() {
        assertNotNull(TranslationConsentUi.revokeNotice(storedConsent = true, checked = false))
        assertNull(TranslationConsentUi.revokeNotice(storedConsent = true, checked = true))
        assertNull(TranslationConsentUi.revokeNotice(storedConsent = false, checked = false))
        assertNull(TranslationConsentUi.revokeNotice(storedConsent = false, checked = true))
    }

    @Test
    fun theInputValueIsNullWhenInvisibleOrUnchanged() {
        assertNull(TranslationConsentUi.inputValue(visible = false, storedConsent = false, checked = true))
        assertNull(TranslationConsentUi.inputValue(visible = true, storedConsent = true, checked = true))
        assertNull(TranslationConsentUi.inputValue(visible = true, storedConsent = false, checked = false))
        assertEquals(true, TranslationConsentUi.inputValue(visible = true, storedConsent = false, checked = true))
        assertEquals(false, TranslationConsentUi.inputValue(visible = true, storedConsent = true, checked = false))
    }
}
