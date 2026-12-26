package network.lapis.cloud.client

import kotlinx.browser.window
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** V1.9.398 (F15) -- the noise suppression switch: 44 x 24 px, 2 px inset, thumb at least 3:1 in every state, immune to `.btn-primary`. */
class NoiseSwitchGeometryDomTest {
    private companion object {
        val stylesLoaded = loadA11yStyles()
    }

    @Test
    fun boxAndThumb_haveTheGivenGeometry_andStayReadableInEveryState() {
        assertTrue(stylesLoaded)
        val html =
            """<button class="lapis-noise-switch" role="switch" aria-checked="false" id="off"></button>
               <button class="lapis-noise-switch" role="switch" aria-checked="true" id="on"></button>
               <button class="lapis-noise-switch btn-primary" role="switch" aria-checked="false" id="foreign"></button>"""
        withHtml(html) { host ->
            val hover = addStyle(forcedHoverCss("lapis-noise-switch") + "\n" + forcedHoverCss(".btn-primary"))
            try {
                forEachTheme { theme ->
                    listOf("off", "on", "foreign").forEach { id ->
                        val element = host.one("#$id")
                        val box = element.getBoundingClientRect()
                        assertEquals(44.0, box.width, "$theme $id width")
                        assertEquals(24.0, box.height, "$theme $id height")
                        val thumb = window.asDynamic().getComputedStyle(element, "::after")
                        assertEquals("18px", thumb.width as String)
                        assertEquals("2px", thumb.top as String)
                        assertEquals("2px", thumb.left as String)
                        for (state in listOf("rest", "hover", "focus", "hover+focus")) {
                            element.classList.toggle("t-hover", "hover" in state)
                            if ("focus" in state) focusVisibly(element) else element.blur()
                            val track = styleOf(element).backgroundColor as String
                            val ratio = contrast(window.asDynamic().getComputedStyle(element, "::after").backgroundColor as String, track)
                            assertTrue(ratio >= 3.0, "$theme $id $state thumb $ratio")
                        }
                        element.classList.remove("t-hover")
                        element.blur()
                    }
                    val on = window.asDynamic().getComputedStyle(host.one("#on"), "::after").transform as String
                    assertEquals("matrix(1, 0, 0, 1, 20, 0)", on, "$theme thumb travel")
                    assertNotEquals(
                        styleOf(host.one("#off")).backgroundColor as String,
                        styleOf(host.one("#on")).backgroundColor as String,
                        theme,
                    )
                    host.one("#foreign").classList.add("t-hover")
                    assertEquals(
                        styleOf(host.one("#off")).backgroundColor as String,
                        styleOf(host.one("#foreign")).backgroundColor as String,
                        "$theme: a button class must not repaint the switch",
                    )
                    host.one("#foreign").classList.remove("t-hover")
                }
            } finally {
                hover.remove()
            }
        }
    }
}
