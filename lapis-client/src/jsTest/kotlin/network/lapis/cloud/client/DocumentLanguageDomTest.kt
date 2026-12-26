package network.lapis.cloud.client

import io.kvision.i18n.I18n
import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** V1.9.398 (UI-07) -- `<html lang>` follows the interface language. */
class DocumentLanguageDomTest {
    private fun lang() = document.documentElement?.getAttribute("lang")

    @AfterTest
    fun reset() {
        localStorage.removeItem(LANGUAGE_STORAGE_KEY)
        I18n.language = "de"
        applyDocumentLanguage("de")
    }

    @Test
    fun setLanguage_setsTheDocumentLanguage() {
        setLanguage("pl")
        assertEquals("pl", lang())
        setLanguage("de")
        assertEquals("de", lang())
    }

    @Test
    fun anUnknownCode_meansGerman() {
        applyDocumentLanguage("xx\" onload=\"x")
        assertEquals("de", lang())
    }

    @Test
    fun bootLanguage_loadedAndNotLoadable(): Promise<Unit> =
        formTest {
            val failing =
                I18nCatalogLoader(manager = I18nCatalogManager(emptyMap()), source = I18nCatalogSource { Promise.reject(Error("gone")) })
            var started = 0
            document.documentElement?.setAttribute("lang", "fr")
            bootLanguage(wanted = "de", loader = failing) { started++ }
            assertEquals("de", lang())
            document.documentElement?.setAttribute("lang", "fr")
            bootLanguage(wanted = "en", loader = failing) { started++ }
            awaitUntil("the fallback start") { started == 2 }
            assertEquals("de", lang())
        }
}
