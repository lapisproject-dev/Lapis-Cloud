package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.get
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.398 (UI-06) -- printing is light, and everything is as before afterwards; the stored theme choice is never touched. */
class PrintThemeDomTest {
    private companion object {
        val stylesLoaded = loadA11yStyles()

        const val HTML = """
            <span class="text-danger" id="danger">d</span><span class="text-warning" id="warning">w</span>
            <table class="table"><tbody><tr><td id="cell">c</td></tr></tbody></table><a href="#x" id="link">l</a>
            <div id="total" style="background: var(--lapis-total-surface)">t</div>
        """
    }

    private val root get() = document.documentElement as HTMLElement

    private fun colours(host: HTMLElement): List<String> =
        listOf("danger", "warning", "cell", "link").map { styleOf(host.one("#$it")).color as String } +
            (styleOf(host.one("#total")).backgroundColor as String)

    private fun attributes() = root.getAttribute("data-theme") to root.getAttribute("data-bs-theme")

    private fun withState(
        theme: String?,
        block: () -> Unit,
    ) {
        val previous = attributes()
        val noTransitions = addStyle("*, *::before, *::after { transition: none !important; }")

        fun set(value: Pair<String?, String?>) {
            value.first?.let { root.setAttribute("data-theme", it) } ?: root.removeAttribute("data-theme")
            value.second?.let { root.setAttribute("data-bs-theme", it) } ?: root.removeAttribute("data-bs-theme")
        }
        set(theme to theme)
        try {
            block()
        } finally {
            noTransitions.remove()
            set(previous)
        }
    }

    private fun fire(name: String) = window.dispatchEvent(Event(name))

    @Test
    fun beforePrint_switchesToLight_andAfterPrintRestoresExactly() {
        assertTrue(stylesLoaded)
        PrintTheme.install()
        PrintTheme.install()
        val stored = localStorage["lapis-cloud-theme"]
        val org = addStyle("html:root[data-theme=\"dark\"] { --lapis-total-surface: #111111; }")
        try {
            withHtml(HTML) { host ->
                var light = emptyList<String>()
                withState("light") { light = colours(host) }
                for (start in listOf("dark", null)) {
                    withState(start) {
                        val emulation = if (start == null) addStyle(mediaRulesAsCss("prefers-color-scheme: dark")) else null
                        try {
                            val before = colours(host)
                            fire("beforeprint")
                            fire("beforeprint")
                            assertEquals("light" to "light", attributes(), "start=$start")
                            assertEquals(light, colours(host), "start=$start")
                            assertFalse(before == light, "start=$start: the test must start dark")
                            fire("afterprint")
                            assertEquals(start to start, attributes(), "restored exactly, start=$start")
                            assertEquals(before, colours(host))
                        } finally {
                            emulation?.remove()
                        }
                    }
                }
                assertEquals(stored, localStorage["lapis-cloud-theme"])
            }
        } finally {
            org.remove()
        }
    }

    @Test
    fun printProtocol_setsTheBodyClass_andRemovesItAfterwardsOrOnNavigation() {
        for (end in listOf("afterprint", "hashchange")) {
            var during = false
            printProtocol(print = { during = document.body!!.classList.contains("lapis-printing-protocol") })
            assertTrue(during)
            fire(end)
            assertFalse(document.body!!.classList.contains("lapis-printing-protocol"), end)
        }
        assertNull(document.querySelector("body.lapis-printing-protocol"))
    }
}
