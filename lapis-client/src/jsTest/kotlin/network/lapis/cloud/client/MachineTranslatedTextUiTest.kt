package network.lapis.cloud.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.347 (T6) -- the pure logic behind a machine translated text and the carpool consent box. */
class MachineTranslatedTextUiTest {
    @Test
    fun withoutATranslationThereIsNoView_andNoMarkingLine() {
        assertNull(MachineTranslatedTextUi.initial(original = "Hallo", translated = null, sourceLang = "de", targetLang = "en"))
        assertNull(MachineTranslatedTextUi.initial(original = "Hallo", translated = "  ", sourceLang = "de", targetLang = "en"))
        assertNull(MachineTranslatedTextUi.initial(original = "", translated = "Hello", sourceLang = "de", targetLang = "en"))
    }

    @Test
    fun theTranslationComesFirst_theSwitchOffersTheOriginal_andBack() {
        val first = assertNotNull(MachineTranslatedTextUi.initial("Hallo", "Hello", sourceLang = "de", targetLang = "en"))
        assertEquals("Hello", first.text)
        assertEquals("en", first.lang)
        assertEquals("Original anzeigen", first.linkLabel)
        assertFalse(first.pressed)

        val original = MachineTranslatedTextUi.toggle(first, "Hallo", "Hello", sourceLang = "de", targetLang = "en")
        assertEquals("Hallo", original.text)
        assertEquals("de", original.lang)
        assertEquals("Übersetzung anzeigen", original.linkLabel)
        assertTrue(original.pressed)

        assertEquals(first, MachineTranslatedTextUi.toggle(original, "Hallo", "Hello", sourceLang = "de", targetLang = "en"))
    }

    @Test
    fun onlyTheEightCodesEverReachTheLangAttribute() {
        listOf("de", "en", "es", "fr", "it", "nl", "pl", "ru").forEach { assertTrue(MachineTranslatedTextUi.isSupportedLang(it), it) }
        listOf(
            null,
            "",
            "xx",
            "EN",
            "en-US",
            "\" onload=\"x",
            "<b>",
        ).forEach { assertFalse(MachineTranslatedTextUi.isSupportedLang(it), "$it") }
        val view = assertNotNull(MachineTranslatedTextUi.initial("Hallo", "Hello", sourceLang = "\"><x", targetLang = "xx"))
        assertNull(view.lang)
        assertNull(MachineTranslatedTextUi.toggle(view, "Hallo", "Hello", sourceLang = "\"><x", targetLang = "xx").lang)
    }

    @Test
    fun theRequestLanguageIsTheUiLanguageWhenSupportedAndNothingOtherwise() {
        assertEquals("de", MachineTranslatedTextUi.requestLanguage("de"))
        assertEquals("en", MachineTranslatedTextUi.requestLanguage("EN-us"))
        assertEquals("fr", MachineTranslatedTextUi.requestLanguage(" fr_CH "))
        assertNull(MachineTranslatedTextUi.requestLanguage("xx"))
        assertNull(MachineTranslatedTextUi.requestLanguage(""))
        assertNull(MachineTranslatedTextUi.requestLanguage(null))
    }

    @Test
    fun theCarpoolConsentBoxStartsUntickedForANewAndADuplicatedTrip_andFollowsTheRulesOfTheEventBox() {
        assertFalse(CarpoolTranslationUiLogic.initialConsent(null))
        assertFalse(CarpoolTranslationUiLogic.initialConsent(CarpoolFormPrefill(editing = null, duplicateFrom = null)))
        // shown only when the availability is known; a stored consent keeps the box (so it can be withdrawn)
        assertFalse(CarpoolTranslationUiLogic.shown(available = null, stored = true))
        assertTrue(CarpoolTranslationUiLogic.shown(available = true, stored = false))
        assertTrue(CarpoolTranslationUiLogic.shown(available = false, stored = true))
        assertFalse(CarpoolTranslationUiLogic.shown(available = false, stored = false))
        // nothing to save when invisible or unchanged
        assertNull(CarpoolTranslationUiLogic.valueToSave(visible = false, stored = false, checked = true))
        assertNull(CarpoolTranslationUiLogic.valueToSave(visible = true, stored = true, checked = true))
        assertEquals(true, CarpoolTranslationUiLogic.valueToSave(visible = true, stored = false, checked = true))
        assertEquals(false, CarpoolTranslationUiLogic.valueToSave(visible = true, stored = true, checked = false))
    }
}
