package network.lapis.cloud.client

import io.kvision.navbar.Nav
import kotlinx.browser.document
import kotlinx.browser.localStorage
import org.w3c.dom.HTMLElement
import org.w3c.dom.get
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** V1.9.398 (UI-11) -- the theme toggle is a real button named after what it does. Space and Enter are the native button's own click. */
class ThemeToggleDomTest {
    @Test
    fun isAButton_namedByItsAction_andStoresTheChoice(): Promise<Unit> =
        formTest {
            val root = document.documentElement as HTMLElement
            val previous = listOf("data-theme", "data-bs-theme").associateWith { root.getAttribute(it) }
            val stored = localStorage["lapis-cloud-theme"]
            localStorage.setItem("lapis-cloud-theme", "light")
            try {
                withMountedRoot("theme-toggle") { panel, element ->
                    val nav = Nav()
                    panel.add(nav)
                    addThemeToggle(nav)
                    awaitUntil("the button") { element().querySelector("button") != null }
                    val button = assertNotNull(element().querySelector("button") as? HTMLElement)
                    assertEquals("button", button.getAttribute("type"))
                    assertNull(element().querySelector("a[href^='javascript']"))
                    assertEquals("Dunklen Modus einschalten", button.getAttribute("aria-label"))
                    assertEquals("Dunklen Modus einschalten", button.getAttribute("title"))
                    assertNotNull(button.querySelector("i.fa-moon"))
                    button.click()
                    awaitUntil("renamed") { button.getAttribute("aria-label") == "Hellen Modus einschalten" }
                    assertEquals("Hellen Modus einschalten", button.getAttribute("title"))
                    assertNotNull(element().querySelector("button i.fa-sun"))
                    assertEquals("dark", localStorage["lapis-cloud-theme"])
                    assertEquals("dark", root.getAttribute("data-theme"))
                }
            } finally {
                if (stored == null) localStorage.removeItem("lapis-cloud-theme") else localStorage.setItem("lapis-cloud-theme", stored)
                previous.forEach { (name, value) -> if (value == null) root.removeAttribute(name) else root.setAttribute(name, value) }
            }
        }
}
