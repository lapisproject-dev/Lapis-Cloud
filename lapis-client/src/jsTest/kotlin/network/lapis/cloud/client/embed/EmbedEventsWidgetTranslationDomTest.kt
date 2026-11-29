package network.lapis.cloud.client.embed

import kotlinx.browser.window
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HOST = """<div data-lapis-widget="events"><a href="/veranstaltungen">Fallback</a></div>"""

private fun listItems(root: dynamic): List<dynamic> {
    val list = root.querySelectorAll("li")
    return (0 until (list.length as Int)).map { list.item(it) }
}

private fun translated(
    slug: String,
    title: String,
    lang: dynamic,
    pending: Boolean = false,
    machine: Boolean = true,
): dynamic {
    val e = ownEvent(slug = slug, title = title, startsAt = "2099-01-01T17:00:00Z")
    e.lang = lang
    e.sourceLang = "de"
    e.machineTranslated = machine
    e.translated = machine
    e.translationPending = pending
    return e
}

/**
 * V1.9.344 (T3) -- the marking of machine-translated entries in the events widget, in the real `lapis-widgets.js` in headless Chrome. The one retry
 * after 10 seconds is driven without waiting: `window.setTimeout` is wrapped (like `attachShadow` in the harness) and ONLY the 10-second timer is caught.
 */
class EmbedEventsWidgetTranslationDomTest {
    /** Catches the callbacks of `setTimeout(..., 10000)`; every other timer (the 5 s abort timer included) runs untouched. */
    private class RetryTimers {
        val caught = mutableListOf<() -> Unit>()
        private var original: dynamic = null

        fun install() {
            if (original != null) return
            val w: dynamic = window
            original = w.setTimeout
            val sink: (dynamic) -> Unit = { cb -> caught += { cb() } }
            val wrap: dynamic =
                js(
                    "(function (orig, sink) { return function (cb, ms) { if (ms === 10000) { sink(cb); return 0; } " +
                        "return orig.apply(window, arguments); }; })",
                )
            w.setTimeout = wrap(original, sink)
        }

        fun restore() {
            if (original == null) return
            val w: dynamic = window
            w.setTimeout = original
            original = null
        }
    }

    @Test
    fun aTranslatedEntryLinksToTheTranslatedPageAndIsMarkedAfterTheLinkInItsOwnLanguage(): Promise<Unit> =
        embedTest(
            hostsHtml = HOST,
            handler = { _, _ -> jsonResponse(feedOf(arrayOf(translated("a", "Sommerfest", "fr")))) },
        ) { h, hosts ->
            val root = h.awaitRoot(hosts[0])
            val li = listItems(root).single()
            val link = li.querySelector("a")
            assertEquals("Sommerfest", link.textContent as String, "the link name stays the title")
            assertEquals("fr", link.lang as String)
            assertTrue((link.getAttribute("href") as String).endsWith("/veranstaltung/a?lang=fr"), link.getAttribute("href") as String)
            val mark = li.querySelector("span.mt")
            assertNotNull(mark)
            assertEquals("Traduit automatiquement (IA)", mark.textContent as String)
            assertEquals("fr", mark.lang as String)
            assertFalse(link.contains(mark) as Boolean, "the marking is a sibling, not part of the link")
        }

    @Test
    fun hostileFeedValuesAreInertTextAndAnUnknownLanguageIsIgnored(): Promise<Unit> =
        embedTest(
            hostsHtml = HOST,
            handler = { _, _ ->
                jsonResponse(
                    feedOf(
                        arrayOf(
                            translated("a", "<img src=x onerror=alert(1)>", "fr"),
                            translated("b", "Zweiter", "fr\" onmouseover=\"x"),
                            translated("c", "Dritter", "xx"),
                        ),
                    ),
                )
            },
        ) { h, hosts ->
            val root = h.awaitRoot(hosts[0])
            assertNull(root.querySelector("img"), "a title is text, never markup")
            val lis = listItems(root)
            assertEquals("<img src=x onerror=alert(1)>", lis[0].querySelector("a").textContent as String)
            for (i in 1..2) {
                assertNull(lis[i].querySelector("span.mt"), "no marking for an unsupported language code")
                assertFalse((lis[i].querySelector("a").getAttribute("href") as String).contains("lang="))
                assertFalse(lis[i].querySelector("a").hasAttribute("lang") as Boolean)
                assertFalse(lis[i].querySelector("a").hasAttribute("onmouseover") as Boolean)
            }
        }

    @Test
    fun aPartnerEntryFromAnOlderServerHasNoLanguageFieldsAndIsNeverMarked(): Promise<Unit> =
        embedTest(
            hostsHtml = """<div data-lapis-widget="events" data-source="all"><a href="/veranstaltungen">Fallback</a></div>""",
            handler = { _, _ ->
                // no lang, no sourceLang, no machineTranslated: what a partner before V1.9.345 sends (or an origin that does not translate)
                val partner = partnerEvent(title = "Partnertermin", startsAt = "2099-01-02T17:00:00Z")
                jsonResponse(feedOf(arrayOf(translated("a", "Sommerfest", "fr")), arrayOf(partner)))
            },
        ) { h, hosts ->
            val root = h.awaitRoot(hosts[0])
            val lis = listItems(root)
            assertEquals(2, lis.size)
            assertNotNull(lis[0].querySelector("span.mt"))
            assertNull(lis[1].querySelector("span.mt"))
            // the language of the target is unknown, so it is no longer claimed to be German (V1.9.345)
            assertNull(lis[1].querySelector("a").getAttribute("hreflang"))
        }

    @Test
    fun pendingTranslationsShowAStatusLineAndTheWidgetRetriesExactlyOnce(): Promise<Unit> {
        val timers = RetryTimers()
        return embedTest(
            hostsHtml = HOST,
            handler = { _, _ ->
                timers.install()
                jsonResponse(feedOf(arrayOf(translated("a", "Sommerfest", "de", pending = true, machine = false))))
            },
        ) { h, hosts ->
            try {
                val root = h.awaitRoot(hosts[0])
                val status = root.querySelector("p[role=status]")
                assertNotNull(status)
                assertTrue((status.textContent as String).isNotBlank())
                assertEquals(1, h.calls.size)
                assertEquals(1, timers.caught.size, "exactly one retry is scheduled")
                timers.caught[0]()
                h.settle()
                assertEquals(2, h.calls.size, "the retry is one more request")
                assertEquals(1, timers.caught.size, "still pending after the retry: no third request is scheduled")
            } finally {
                timers.restore()
            }
        }
    }

    @Test
    fun theRetryReplacesTheListWithTheFinishedTranslation(): Promise<Unit> {
        val timers = RetryTimers()
        var answered = 0
        return embedTest(
            hostsHtml = HOST,
            handler = { _, _ ->
                timers.install()
                answered++
                if (answered == 1) {
                    jsonResponse(feedOf(arrayOf(translated("a", "Sommerfest", "de", pending = true, machine = false))))
                } else {
                    jsonResponse(feedOf(arrayOf(translated("a", "Fête d'été", "fr"))))
                }
            },
        ) { h, hosts ->
            try {
                val root = h.awaitRoot(hosts[0])
                assertEquals("Sommerfest", listItems(root).single().querySelector("a").textContent as String)
                timers.caught[0]()
                h.settle()
                val li = listItems(root).single()
                assertEquals("Fête d'été", li.querySelector("a").textContent as String)
                assertNotNull(li.querySelector("span.mt"))
                assertNull(root.querySelector("p[role=status]"))
                assertEquals(
                    1,
                    root.querySelectorAll("style").length as Int,
                    "no second style element, the shadow root was not mounted twice",
                )
            } finally {
                timers.restore()
            }
        }
    }

    @Test
    fun theRetryLeavesTheListAloneWhileTheFocusIsInsideTheWidget(): Promise<Unit> {
        val timers = RetryTimers()
        var answered = 0
        return embedTest(
            hostsHtml = HOST,
            handler = { _, _ ->
                timers.install()
                answered++
                if (answered == 1) {
                    jsonResponse(feedOf(arrayOf(translated("a", "Sommerfest", "de", pending = true, machine = false))))
                } else {
                    jsonResponse(feedOf(arrayOf(translated("a", "Fête d'été", "fr"))))
                }
            },
        ) { h, hosts ->
            try {
                val root = h.awaitRoot(hosts[0])
                hosts[0].setAttribute("tabindex", "0")
                hosts[0].focus()
                timers.caught[0]()
                h.settle()
                assertEquals("Sommerfest", listItems(root).single().querySelector("a").textContent as String, "unchanged while focused")
            } finally {
                timers.restore()
            }
        }
    }

    private fun translatedPartner(
        title: String,
        lang: dynamic,
        sourceLang: dynamic = "de",
        pending: Boolean = false,
        machine: Boolean = true,
    ): dynamic {
        val e = partnerEvent(title = title, startsAt = "2099-01-01T10:00:00Z")
        e.lang = lang
        e.sourceLang = sourceLang
        e.machineTranslated = machine
        e.translated = machine
        e.translationPending = pending
        return e
    }

    @Test
    fun aTranslatedPartnerEntryIsMarkedButKeepsTheLinkOfItsOrigin(): Promise<Unit> =
        embedTest(
            hostsHtml = """<div data-lapis-widget="events" data-source="all"><a href="/veranstaltungen">Fallback</a></div>""",
            handler = { _, _ -> jsonResponse(feedOf(arrayOf(), arrayOf(translatedPartner("Sommerfest", "fr")))) },
        ) { h, hosts ->
            val root = h.awaitRoot(hosts[0])
            val li = listItems(root).single()
            val link = li.querySelector("a")
            assertEquals("fr", link.lang as String, "the title is in the translated language")
            assertEquals("de", link.getAttribute("hreflang") as String, "the target page is in the origin language")
            assertEquals("https://partner.example/veranstaltung/x", link.getAttribute("href") as String, "never a ?lang= on a foreign link")
            val mark = li.querySelector("span.mt")
            assertNotNull(mark)
            assertEquals("Traduit automatiquement (IA)", mark.textContent as String)
            assertEquals("fr", mark.lang as String)
        }

    @Test
    fun anUntranslatedPartnerEntryCarriesItsAnnouncedLanguageAndNeverAGuess(): Promise<Unit> =
        embedTest(
            hostsHtml = """<div data-lapis-widget="events" data-source="all"><a href="/veranstaltungen">Fallback</a></div>""",
            handler = { _, _ ->
                jsonResponse(
                    feedOf(
                        arrayOf(),
                        arrayOf(
                            translatedPartner("Known", "en", sourceLang = "en", machine = false),
                            translatedPartner("Unknown", null, sourceLang = null, machine = false),
                            translatedPartner("Hostile", "xx", sourceLang = "<b>", machine = true),
                        ),
                    ),
                )
            },
        ) { h, hosts ->
            val root = h.awaitRoot(hosts[0])
            val links = listItems(root).map { it.querySelector("a") }
            val byText = links.associateBy { (it.firstChild.textContent as String) }
            assertEquals("en", byText.getValue("Known").lang as String)
            assertEquals("en", byText.getValue("Known").getAttribute("hreflang") as String)
            assertNull(byText.getValue("Unknown").getAttribute("lang"), "an unknown language is left out, not guessed")
            assertNull(byText.getValue("Unknown").getAttribute("hreflang"))
            assertNull(byText.getValue("Hostile").getAttribute("lang"), "a value outside the supported codes is ignored")
            assertEquals(0, root.querySelectorAll("span.mt").length as Int, "no marking without a supported language")
        }

    @Test
    fun aPendingPartnerEntryShowsTheStatusLineAndSchedulesTheOneRetry(): Promise<Unit> {
        val timers = RetryTimers()
        return embedTest(
            hostsHtml = """<div data-lapis-widget="events" data-source="all"><a href="/veranstaltungen">Fallback</a></div>""",
            handler = { _, _ ->
                timers.install()
                jsonResponse(feedOf(arrayOf(), arrayOf(translatedPartner("Sommerfest", "de", pending = true, machine = false))))
            },
        ) { h, hosts ->
            try {
                val root = h.awaitRoot(hosts[0])
                assertNotNull(root.querySelector("p[role=status]"))
                assertEquals(1, timers.caught.size, "exactly one retry is scheduled")
            } finally {
                timers.restore()
            }
        }
    }
}
