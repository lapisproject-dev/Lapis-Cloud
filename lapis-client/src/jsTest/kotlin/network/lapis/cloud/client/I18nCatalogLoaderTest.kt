package network.lapis.cloud.client

import io.kvision.i18n.I18n
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A catalogue object with one entry, shaped like the po2json output. */
internal fun fakeCatalog(
    key: String,
    value: String,
): dynamic {
    val catalog = js("({})")
    catalog[key] = value
    return catalog
}

/** Records the calls; each call is answered by [answer]. */
internal class FakeCatalogSource(
    var answer: (String) -> Promise<dynamic>,
) : I18nCatalogSource {
    val calls = mutableListOf<String>()

    override fun load(code: String): Promise<dynamic> {
        calls += code
        return answer(code)
    }
}

/** V1.9.394: fetching one catalogue at a time (a fake source; a real chunk does not exist under Karma). */
class I18nCatalogLoaderTest {
    private fun test(block: suspend () -> Unit): Promise<Unit> = CoroutineScope(SupervisorJob()).promise { block() }

    private fun translate(manager: I18nCatalogManager): String {
        val previous = I18n.manager
        val language = I18n.language
        try {
            I18n.manager = manager
            I18n.language = "en"
            return manager.gettext("Hallo")
        } finally {
            I18n.language = language
            I18n.manager = previous
        }
    }

    @Test
    fun germanAndUnknownCodes_neverCallTheSource(): Promise<Unit> =
        test {
            val source = FakeCatalogSource { Promise.reject(IllegalStateException("must not be called")) }
            val loader = I18nCatalogLoader(manager = I18nCatalogManager(emptyMap()), source = source)
            assertTrue(loader.ensure("de").await())
            assertTrue(loader.ensure("xx").await())
            assertTrue(loader.isLoaded("de"))
            assertFalse(loader.isLoaded("en"))
            assertEquals(emptyList(), source.calls)
        }

    @Test
    fun aCatalogueIsFetchedOnce_installed_andUnwrappedFromDefault(): Promise<Unit> =
        test {
            val wrapper = js("({})")
            wrapper["default"] = fakeCatalog("Hallo", "Hello")
            val source = FakeCatalogSource { Promise.resolve<dynamic>(wrapper) }
            val manager = I18nCatalogManager(emptyMap())
            val loader = I18nCatalogLoader(manager = manager, source = source)
            val first = loader.ensure("en")
            val second = loader.ensure("en")
            assertTrue(first.await())
            assertTrue(second.await())
            assertTrue(loader.ensure("en").await())
            assertEquals(listOf("en"), source.calls)
            assertTrue(loader.isLoaded("en"))
            assertEquals("Hello", translate(manager))
        }

    @Test
    fun aFailureResolvesFalse_andCanBeRetried(): Promise<Unit> =
        test {
            val source = FakeCatalogSource { Promise.reject(IllegalStateException("offline")) }
            val manager = I18nCatalogManager(emptyMap())
            val loader = I18nCatalogLoader(manager = manager, source = source)
            assertFalse(loader.ensure("en").await())
            assertFalse(loader.isLoaded("en"))
            source.answer = { Promise.resolve<dynamic>(fakeCatalog("Hallo", "Hello")) }
            assertTrue(loader.ensure("en").await())
            assertEquals(listOf("en", "en"), source.calls)
        }

    @Test
    fun aSynchronousThrowAndANonObject_areFailures(): Promise<Unit> =
        test {
            val source = FakeCatalogSource { throw IllegalStateException("boom") }
            val loader = I18nCatalogLoader(manager = I18nCatalogManager(emptyMap()), source = source)
            assertFalse(loader.ensure("fr").await())
            source.answer = { Promise.resolve<dynamic>("<html>not a catalogue</html>") }
            assertFalse(loader.ensure("fr").await())
            source.answer = { Promise.resolve<dynamic>(null) }
            assertFalse(loader.ensure("fr").await())
            assertFalse(loader.isLoaded("fr"))
            assertEquals(3, source.calls.size)
        }

    @Test
    fun aSourceThatNeverAnswers_timesOut_andALateAnswerChangesNothing(): Promise<Unit> =
        test {
            var deliver: ((dynamic) -> Unit)? = null
            val source = FakeCatalogSource { Promise { resolve, _ -> deliver = { resolve(it) } } }
            val loader = I18nCatalogLoader(manager = I18nCatalogManager(emptyMap()), source = source, timeoutMs = 20)
            assertFalse(loader.ensure("nl").await())
            deliver!!(fakeCatalog("Hallo", "Hallo!"))
            kotlinx.coroutines.delay(20)
            assertFalse(loader.isLoaded("nl"))
        }
}
