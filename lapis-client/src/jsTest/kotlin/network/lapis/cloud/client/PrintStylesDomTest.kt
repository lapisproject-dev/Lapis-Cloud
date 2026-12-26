package network.lapis.cloud.client

import kotlinx.browser.document
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** V1.9.398 (UI-06) -- what a print shows. The `@media print` rules are applied unconditionally to emulate printing. */
class PrintStylesDomTest {
    private companion object {
        val stylesLoaded = loadA11yStyles()

        const val HTML = """
            <nav class="navbar lapis-navbar" id="navbar">n</nav>
            <div class="lapis-sidebar" id="sidebar">s</div>
            <button class="btn btn-primary" id="primary">p</button>
            <div id="folder"></div>
            <a href="#annex" id="annex">annex</a>
            <button class="btn btn-link lapis-print-hide" id="reset">r</button>
            <div class="protocol-print-area" id="protocol">protocol</div>
            <p id="other">other</p>
        """
    }

    private fun shown(element: dynamic): Boolean = styleOf(element).display != "none" && styleOf(element).visibility == "visible"

    @Test
    fun plainPrint_dropsTheChrome_butKeepsNamesAndLinks_andTheProtocolClassPrintsOnlyTheProtocol() {
        assertTrue(stylesLoaded)
        withMountedRoot("print-folder-button") { root, rootElement ->
            root.untrustedButton("Satzungen")
            withHtml(HTML) { host ->
                host.one("#folder").appendChild(rootElement().querySelector("button")!!)
                val print = addStyle(mediaRulesAsCss("print"))
                try {
                    assertTrue(shown(host.one("#folder button")), "the folder name stays")
                    assertTrue(shown(host.one("#annex")))
                    assertEquals("none", styleOf(host.one("#reset")).display as String)
                    assertEquals("none", styleOf(host.one("#primary")).display as String)
                    assertEquals("none", styleOf(host.one("#navbar")).display as String)
                    assertEquals("none", styleOf(host.one("#sidebar")).display as String)
                    assertTrue(shown(host.one("#other")), "without the body class the protocol rule must not hide the page")

                    document.body!!.classList.add("lapis-printing-protocol")
                    assertTrue(shown(host.one("#protocol")))
                    assertNotEquals("visible", styleOf(host.one("#other")).visibility as String)
                    assertNotEquals("visible", styleOf(host.one("#annex")).visibility as String)
                } finally {
                    document.body!!.classList.remove("lapis-printing-protocol")
                    print.remove()
                }
            }
        }
    }
}
