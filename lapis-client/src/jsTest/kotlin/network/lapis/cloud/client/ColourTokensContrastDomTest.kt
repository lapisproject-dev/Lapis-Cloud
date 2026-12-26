package network.lapis.cloud.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V1.9.398 (UI-05, F15) -- outline buttons, links and `.text-warning` reach 4.5:1 in light, dark and system-dark. */
class ColourTokensContrastDomTest {
    private companion object {
        val stylesLoaded = loadA11yStyles()
        val kinds = listOf("primary", "secondary", "danger", "success", "warning")
        val grounds = listOf("--lapis-bg", "--lapis-surface", "--lapis-surface-sunken")
    }

    @Test
    fun outlineButtons_textReachesAa_andDisabledTokensEqualResting() {
        assertTrue(stylesLoaded)
        val html =
            kinds.joinToString("") {
                "<button class='btn btn-outline-$it' id='$it'>x</button><button class='btn btn-outline-$it' id='$it-off' disabled>x</button>"
            }
        withHtml(html) { host ->
            forEachTheme { theme ->
                kinds.forEach { kind ->
                    val colour = styleOf(host.one("#$kind")).color as String
                    grounds.forEach { ground ->
                        val ratio = contrast(colour, tokenColor(host, ground))
                        assertTrue(ratio >= 4.5, "$theme outline-$kind on $ground: $ratio")
                    }
                    assertEquals(colour, styleOf(host.one("#$kind-off")).color as String, "$theme disabled $kind")
                }
            }
        }
    }

    @Test
    fun links_followTheAccent_andReachAa() {
        withHtml("<a href='#x' id='link'>a link</a>") { host ->
            forEachTheme { theme ->
                val colour = styleOf(host.one("#link")).color as String
                assertEquals(tokenColor(host, "--lapis-accent"), colour, "$theme link colour")
                (grounds + "--lapis-accent-soft").forEach { ground ->
                    val ratio = contrast(colour, tokenColor(host, ground))
                    assertTrue(ratio >= 4.5, "$theme link on $ground: $ratio")
                }
            }
        }
    }

    @Test
    fun textWarning_reachesAa_keepsOpacity_andLeavesTheBadgeAlone() {
        val html =
            """<span class="text-warning" id="plain">w</span><span class="text-warning text-opacity-50" id="faded">w</span>
               <span class="badge text-bg-warning" id="badge">b</span>
               <div class="lapis-float-strip-cell" style="position: static"><span class="text-warning" id="tile">w</span></div>"""
        withHtml(html) { host ->
            forEachTheme { theme ->
                val colour = styleOf(host.one("#plain")).color as String
                grounds.forEach { ground ->
                    val ratio = contrast(colour, tokenColor(host, ground))
                    assertTrue(ratio >= 4.5, "$theme text-warning on $ground: $ratio")
                }
                val onTile = styleOf(host.one("#tile")).color as String
                val tileRatio = contrast(onTile, tokenColor(host, "--lapis-tile-bg"))
                assertTrue(tileRatio >= 4.5, "$theme text-warning on the tile: $tileRatio")
                assertEquals(0.5, alphaOf(styleOf(host.one("#faded")).color as String), "$theme text-opacity-50")
                assertEquals("rgb(255, 193, 7)", styleOf(host.one("#badge")).backgroundColor as String, "$theme badge fill")
                assertEquals("rgb(0, 0, 0)", styleOf(host.one("#badge")).color as String, "$theme badge text")
            }
        }
    }
}
