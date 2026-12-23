package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * V1.9.385 -- `.btn-outline-warning` text must reach 4.5:1 against the page background in BOTH themes. Measured on the rendered cascade
 * (Bootstrap + bundled theme.css loaded in the test browser), not computed from token values.
 */
class OutlineWarningContrastDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('./theme.css')")
                true
            }
    }

    private fun channels(css: String): List<Double> {
        val c = css.trim()
        return if (c.startsWith("#")) {
            val hex = if (c.length == 4) c.drop(1).map { "$it$it" }.joinToString("") else c.drop(1)
            (0..2).map { hex.substring(it * 2, it * 2 + 2).toInt(16).toDouble() }
        } else {
            val numbers = Regex("[0-9.]+").findAll(c.substringAfter("("))
            numbers.map { it.value.toDouble() }.take(3).toList()
        }
    }

    private fun luminance(css: String): Double {
        val (r, g, b) =
            channels(css).map {
                val s = it / 255.0
                if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun contrast(
        a: String,
        b: String,
    ): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun outlineWarning_textReachesAaInBothThemes() {
        assertTrue(stylesLoaded)
        val root = document.documentElement as HTMLElement
        val previous = root.getAttribute("data-bs-theme")
        withMountedRoot("outline-warning-contrast") { _, element ->
            val host = element()
            val button = document.createElement("button") as HTMLElement
            button.className = "btn btn-outline-warning"
            button.textContent = "Erlassen"
            // Bootstrap fades the colour over 150 ms; without this the computed value right after a theme switch is mid-transition.
            button.style.setProperty("transition", "none")
            host.appendChild(button)
            try {
                for (theme in listOf("light", "dark")) {
                    root.setAttribute("data-bs-theme", theme)
                    val color = window.getComputedStyle(button).color
                    val background = window.getComputedStyle(root).getPropertyValue("--bs-body-bg")
                    assertFalse(background.isBlank(), "no --bs-body-bg in $theme")
                    val ratio = contrast(color, background)
                    assertTrue(ratio >= 4.5, "$theme: outline-warning text $color on $background is $ratio:1")
                }
            } finally {
                if (previous == null) root.removeAttribute("data-bs-theme") else root.setAttribute("data-bs-theme", previous)
            }
        }
    }
}
