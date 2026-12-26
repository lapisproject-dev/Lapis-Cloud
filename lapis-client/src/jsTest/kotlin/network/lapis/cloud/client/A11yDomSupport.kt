package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import kotlin.math.pow

/*
 * V1.9.398 -- shared measuring tools of the accessibility tests: real cascade (Bootstrap, kv-style.css, theme.css), computed colours,
 * WCAG contrast, and the three theme states (light, dark, system-dark).
 */

internal fun loadA11yStyles(): Boolean {
    js("require('bootstrap/dist/css/bootstrap.min.css')")
    js("require('zzz-kvision-assets/css/kv-style.css')")
    js("require('./theme.css')")
    return true
}

private fun rgba(css: String): List<Double> {
    val c = css.trim()
    if (c.startsWith("#")) {
        val hex = if (c.length == 4) c.drop(1).map { "$it$it" }.joinToString("") else c.drop(1)
        return (0..2).map { hex.substring(it * 2, it * 2 + 2).toInt(16).toDouble() } + 1.0
    }
    val numbers =
        Regex("[0-9.]+")
            .findAll(c.substringAfter("("))
            .map { it.value.toDouble() }
            .toList()
    val channels = if (c.startsWith("color(")) numbers.take(3).map { it * 255 } else numbers.take(3)
    return channels + (numbers.getOrNull(3) ?: 1.0)
}

internal fun alphaOf(css: String): Double = rgba(css)[3]

private fun luminance(css: String): Double {
    val (r, g, b) =
        rgba(css).take(3).map {
            val s = it / 255.0
            if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

internal fun contrast(
    a: String,
    b: String,
): Double {
    val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
    return (hi + 0.05) / (lo + 0.05)
}

internal fun styleOf(element: Element): dynamic = window.getComputedStyle(element).asDynamic()

internal fun addStyle(css: String): HTMLElement {
    val style = document.createElement("style") as HTMLElement
    style.textContent = css
    document.head!!.appendChild(style)
    return style
}

/** The computed rgb() form of a token such as `--lapis-accent`, resolved where [host] is. */
internal fun tokenColor(
    host: Element,
    token: String,
): String {
    val probe = document.createElement("span") as HTMLElement
    probe.style.setProperty("color", "var($token)")
    probe.style.setProperty("transition", "none")
    host.appendChild(probe)
    val color = styleOf(probe).color as String
    probe.remove()
    return color
}

/** All rules of every stylesheet, `@media` blocks included. */
private fun allRules(): List<dynamic> {
    val out = mutableListOf<dynamic>()

    fun walk(rules: dynamic) {
        val length = rules.length as Int
        for (i in 0 until length) {
            val rule = rules.item(i)
            out.add(rule)
            if (rule.cssRules != null && rule.media == null) walk(rule.cssRules)
        }
    }
    val sheets = document.asDynamic().styleSheets
    for (i in 0 until sheets.length as Int) {
        val rules = runCatching { sheets[i].cssRules }.getOrNull()
        if (rules != null) walk(rules)
    }
    return out
}

/** The inner rules of every `@media` block whose condition contains [condition], as unconditional CSS text. */
internal fun mediaRulesAsCss(condition: String): String =
    allRules()
        .filter { it.media != null && (it.media.mediaText as String).contains(condition) }
        .joinToString("\n") { media ->
            val inner = media.cssRules
            (0 until inner.length as Int).joinToString("\n") { inner.item(it).cssText as String }
        }

/** Copies of every rule whose selector mentions [needle] and `:hover`, with `:hover` replaced by the class `.t-hover`. */
internal fun forcedHoverCss(needle: String): String =
    allRules()
        .filter {
            val selector = it.selectorText as? String
            selector != null && selector.contains(needle) && selector.contains(":hover")
        }.joinToString("\n") { (it.cssText as String).replace(":hover", ".t-hover") }

/**
 * Runs [block] in light, dark and system-dark (no `data-theme` attribute, the `prefers-color-scheme: dark` rules applied unconditionally
 * because a test cannot change the OS setting). Transitions are off so a colour is never read mid-fade.
 */
internal fun forEachTheme(block: (String) -> Unit) {
    val root = document.documentElement as HTMLElement
    val previous = listOf("data-theme", "data-bs-theme").associateWith { root.getAttribute(it) }
    val noTransitions = addStyle("*, *::before, *::after { transition: none !important; }")
    try {
        for (theme in listOf("light", "dark", "system-dark")) {
            var emulation: HTMLElement? = null
            if (theme == "system-dark") {
                root.removeAttribute("data-theme")
                root.setAttribute("data-bs-theme", "dark")
                emulation = addStyle(mediaRulesAsCss("prefers-color-scheme: dark"))
            } else {
                root.setAttribute("data-theme", theme)
                root.setAttribute("data-bs-theme", theme)
            }
            try {
                block(theme)
            } finally {
                emulation?.remove()
            }
        }
    } finally {
        noTransitions.remove()
        previous.forEach { (name, value) -> if (value == null) root.removeAttribute(name) else root.setAttribute(name, value) }
    }
}

/** Puts [html] into a fresh element of the body, runs [block], removes it. */
internal fun <T> withHtml(
    html: String,
    block: (HTMLElement) -> T,
): T {
    val host = document.createElement("div") as HTMLElement
    host.innerHTML = html
    document.body!!.appendChild(host)
    try {
        return block(host)
    } finally {
        host.remove()
    }
}

internal fun HTMLElement.one(selector: String): HTMLElement = querySelector(selector) as? HTMLElement ?: error("no $selector")

internal fun focusVisibly(element: HTMLElement) {
    element.asDynamic().focus(js("({ focusVisible: true })"))
}
