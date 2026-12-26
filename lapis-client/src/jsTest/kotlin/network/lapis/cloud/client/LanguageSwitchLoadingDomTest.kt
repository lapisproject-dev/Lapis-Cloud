package network.lapis.cloud.client

import io.kvision.html.div
import io.kvision.i18n.I18n
import io.kvision.i18n.tr
import kotlinx.browser.localStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import org.w3c.dom.get
import org.w3c.dom.set
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** V1.9.394: the start language and the switcher wait for the catalogue of the chosen language. */
class LanguageSwitchLoadingDomTest {
    private class Setup {
        var deliver: (() -> Unit)? = null
        var reject: (() -> Unit)? = null
        val source =
            FakeCatalogSource {
                Promise { resolve, fail ->
                    deliver = { resolve(fakeCatalog("Mitgliederbereich", "Members area")) }
                    reject = { fail(IllegalStateException("offline")) }
                }
            }
        val manager = I18nCatalogManager(emptyMap())
        val loader = I18nCatalogLoader(manager = manager, source = source)
    }

    private fun test(block: suspend Setup.() -> Unit): Promise<Unit> =
        CoroutineScope(SupervisorJob()).promise {
            val previous = I18n.manager
            val setup = Setup()
            localStorage.removeItem(LANGUAGE_STORAGE_KEY)
            try {
                I18n.manager = setup.manager
                setup.block()
            } finally {
                I18n.language = "de"
                I18n.manager = previous
                localStorage.removeItem(LANGUAGE_STORAGE_KEY)
            }
        }

    @Test
    fun theLanguageChangesOnlyAfterTheCatalogueIsThere_andTheTextIsTranslated(): Promise<Unit> =
        test {
            var switched = 0
            switchLanguage(code = "en", loader = loader) { switched++ }
            assertEquals("de", I18n.language)
            assertEquals(0, switched)
            assertNull(localStorage[LANGUAGE_STORAGE_KEY])
            // a second choice while the first is loading is ignored
            switchLanguage(code = "fr", loader = loader) { switched += 100 }
            assertEquals(listOf("en"), source.calls)
            deliver!!()
            delay(20)
            assertEquals("en", I18n.language)
            assertEquals(1, switched)
            assertEquals("en", localStorage[LANGUAGE_STORAGE_KEY])
            withMountedRoot("language-switch-loading") { root, element ->
                root.div(tr("Mitgliederbereich"))
                assertEquals("Members area", element().textContent)
            }
        }

    @Test
    fun aFailedLoadKeepsTheOldLanguage_andTheSwitcherStaysUsable(): Promise<Unit> =
        test {
            var switched = 0
            switchLanguage(code = "en", loader = loader) { switched++ }
            reject!!()
            delay(20)
            assertEquals("de", I18n.language)
            assertEquals(0, switched)
            assertNull(localStorage[LANGUAGE_STORAGE_KEY])
            switchLanguage(code = "en", loader = loader) { switched++ }
            deliver!!()
            delay(20)
            assertEquals("en", I18n.language)
            assertEquals(1, switched)
            assertEquals(listOf("en", "en"), source.calls)
        }

    @Test
    fun boot_waitsForTheCatalogue(): Promise<Unit> =
        test {
            var started = 0
            bootLanguage(wanted = "en", loader = loader) { started++ }
            assertEquals(0, started)
            deliver!!()
            delay(20)
            assertEquals(1, started)
            assertEquals("en", I18n.language)
        }

    @Test
    fun boot_startsInGermanWhenTheCatalogueCannotBeHad_andKeepsTheStoredChoice(): Promise<Unit> =
        test {
            localStorage[LANGUAGE_STORAGE_KEY] = "en"
            var started = 0
            bootLanguage(wanted = initialLanguage(), loader = loader) { started++ }
            reject!!()
            delay(20)
            assertEquals(1, started)
            assertEquals("de", I18n.language)
            assertEquals("en", localStorage[LANGUAGE_STORAGE_KEY])
        }

    @Test
    fun boot_inGermanStartsAtOnce_withoutAFetch(): Promise<Unit> =
        test {
            var started = 0
            bootLanguage(wanted = "de", loader = loader) { started++ }
            assertEquals(1, started)
            assertEquals(emptyList(), source.calls)
        }
}
