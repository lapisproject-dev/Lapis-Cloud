package network.lapis.cloud.client

import kotlinx.browser.document
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** V1.9.398 (UI-11) -- "Passwort vergessen?" is a disclosure button. Enter and Space are a native button's own click. */
class LoginDisclosureDomTest {
    @Test
    fun forgotPassword_isAButton_thatOpensAndCloses_andMovesTheFocus(): Promise<Unit> =
        formTest {
            withMountedRoot("login-disclosure") { root, element ->
                renderLoginScreen(root)
                awaitUntil("the toggle") { element().allOf("button").any { it.textContent?.trim() == "Passwort vergessen?" } }
                val toggle = element().allOf("button").first { it.textContent?.trim() == "Passwort vergessen?" }
                assertEquals("button", toggle.getAttribute("type"))
                assertEquals("false", toggle.getAttribute("aria-expanded"))
                val panelId = assertNotNull(toggle.getAttribute("aria-controls"))

                toggle.click()
                awaitUntil("expanded") { toggle.getAttribute("aria-expanded") == "true" }
                awaitUntil("the panel") { element().querySelector("#$panelId input") != null }
                val first = element().querySelector("#$panelId input") as HTMLElement
                awaitUntil("focus on the first field") { document.activeElement === first }
                val described = assertNotNull(first.getAttribute("aria-describedby")).split(" ")
                assertTrue(
                    described.any {
                        element()
                            .querySelector("#$it")
                            ?.textContent
                            .orEmpty()
                            .contains("um einen Link")
                    },
                    "the explanation describes the first field",
                )

                toggle.focus()
                toggle.click()
                awaitUntil("collapsed") { toggle.getAttribute("aria-expanded") == "false" }
                assertEquals(toggle, document.activeElement, "closing keeps the focus on the toggle")
                assertEquals(null, element().querySelector("#$panelId input") as HTMLElement?)
            }
        }
}
