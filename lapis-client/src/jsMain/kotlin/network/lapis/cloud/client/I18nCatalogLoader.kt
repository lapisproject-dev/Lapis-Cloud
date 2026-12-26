package network.lapis.cloud.client

import kotlinx.browser.window
import kotlin.js.Promise
import kotlin.js.jsTypeOf

/**
 * V1.9.394 -- where a translation catalogue comes from. A `fun interface` so that a test can hand in a fake (a real dynamic
 * chunk does not exist under Karma).
 */
internal fun interface I18nCatalogSource {
    fun load(code: String): Promise<dynamic>
}

/**
 * Production: one literal `import()` per language, each cut by Webpack into its own chunk (`verifyI18nLazyCatalogs`). Never a
 * composed module name, which would pull the whole directory into one webpack context.
 */
internal val productionCatalogSource =
    I18nCatalogSource { code ->
        when (code) {
            "en" -> js("import('./modules/i18n/messages-en.json')").unsafeCast<Promise<dynamic>>()
            "fr" -> js("import('./modules/i18n/messages-fr.json')").unsafeCast<Promise<dynamic>>()
            "es" -> js("import('./modules/i18n/messages-es.json')").unsafeCast<Promise<dynamic>>()
            "it" -> js("import('./modules/i18n/messages-it.json')").unsafeCast<Promise<dynamic>>()
            "nl" -> js("import('./modules/i18n/messages-nl.json')").unsafeCast<Promise<dynamic>>()
            "pl" -> js("import('./modules/i18n/messages-pl.json')").unsafeCast<Promise<dynamic>>()
            "ru" -> js("import('./modules/i18n/messages-ru.json')").unsafeCast<Promise<dynamic>>()
            else -> Promise.reject(IllegalArgumentException("no catalogue"))
        }
    }

internal const val CATALOG_LOAD_TIMEOUT_MS = 10_000

/** Fetches catalogues into [manager], each at most once; a failed or too slow fetch can be tried again. */
internal class I18nCatalogLoader(
    private val manager: I18nCatalogManager,
    private val source: I18nCatalogSource = productionCatalogSource,
    private val timeoutMs: Int = CATALOG_LOAD_TIMEOUT_MS,
) {
    private val loaded = mutableSetOf<String>()
    private val pending = mutableMapOf<String, Promise<Boolean>>()

    /** `true` when nothing has to be fetched: German (the source text), an unsupported code, or an installed catalogue. */
    fun isLoaded(code: String): Boolean = code == "de" || SUPPORTED_LANGUAGES.none { it.first == code } || code in loaded

    /** Resolves `true` once the catalogue of [code] is installed, `false` if it cannot be had. Never rejects. */
    fun ensure(code: String): Promise<Boolean> {
        if (isLoaded(code)) return Promise.resolve(true)
        pending[code]?.let { return it }
        val fetch = fetch(code)
        pending[code] = fetch
        fetch.then { success -> if (!success) pending.remove(code) }
        return fetch
    }

    private fun fetch(code: String): Promise<Boolean> =
        Promise { resolve, _ ->
            var settled = false

            fun finish(success: Boolean) {
                if (settled) return
                settled = true
                resolve(success)
            }
            val timer = window.setTimeout({ finish(false) }, timeoutMs)

            fun fail() {
                window.clearTimeout(timer)
                finish(false)
            }
            try {
                source.load(code).then<Unit>(
                    { module ->
                        // Webpack wraps a dynamically imported JSON file in a module namespace.
                        val unwrapped: dynamic = if (module == null) null else module["default"]
                        val catalog: dynamic = if (unwrapped == null) module else unwrapped
                        if (!settled && catalog != null && jsTypeOf(catalog) == "object") {
                            window.clearTimeout(timer)
                            manager.install(code, catalog)
                            loaded.add(code)
                            finish(true)
                        } else {
                            fail()
                        }
                    },
                    { fail() },
                )
            } catch (e: Throwable) {
                fail()
            }
        }
}
