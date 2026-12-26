package network.lapis.cloud.client

import kotlinx.browser.document
import org.w3c.dom.Window
import org.w3c.dom.events.Event

private const val INSTALLED_FLAG = "__lapisPrintThemeInstalled"
private const val PROTOCOL_PRINT_CLASS = "lapis-printing-protocol"
private val THEME_ATTRIBUTES = listOf("data-theme", "data-bs-theme")

/**
 * V1.9.398 (UI-06) -- paper is light: while printing, the dark theme is switched off and put back afterwards (a missing attribute stays
 * missing). Only the two `<html>` attributes are touched; the stored theme choice is never read or written.
 */
internal object PrintTheme {
    private var saved: List<String?>? = null

    fun install(win: Window = kotlinx.browser.window) {
        if (win.asDynamic()[INSTALLED_FLAG] == true) return
        win.asDynamic()[INSTALLED_FLAG] = true
        win.addEventListener("beforeprint", { _: Event -> beforePrint() })
        win.addEventListener("afterprint", { _: Event -> afterPrint() })
    }

    private fun beforePrint() {
        val root = document.documentElement ?: return
        val current = THEME_ATTRIBUTES.map { root.getAttribute(it) }
        if (current.all { it == "light" }) return
        if (saved == null) saved = current
        THEME_ATTRIBUTES.forEach { root.setAttribute(it, "light") }
    }

    private fun afterPrint() {
        val root = document.documentElement ?: return
        val previous = saved ?: return
        saved = null
        THEME_ATTRIBUTES.forEachIndexed { index, name ->
            val value = previous[index]
            if (value == null) root.removeAttribute(name) else root.setAttribute(name, value)
        }
    }
}

/**
 * Prints the protocol document alone (`.protocol-print-area`, see theme.css). The body class is removed again after printing (also after a
 * cancelled dialog) and, as a safety net, on the next route change.
 */
internal fun printProtocol(
    win: Window = kotlinx.browser.window,
    print: () -> Unit = { win.print() },
) {
    val body = document.body ?: return
    lateinit var done: (Event) -> Unit
    done = {
        body.classList.remove(PROTOCOL_PRINT_CLASS)
        win.removeEventListener("afterprint", done)
        win.removeEventListener("hashchange", done)
    }
    win.addEventListener("afterprint", done)
    win.addEventListener("hashchange", done)
    body.classList.add(PROTOCOL_PRINT_CLASS)
    print()
}
