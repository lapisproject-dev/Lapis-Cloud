package network.lapis.cloud.client

import kotlinx.browser.document
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V1.9.398 (UI-04) -- one focus ring: colour and offset per place, at least 3:1 against its ground, no Bootstrap halo, no clipping. */
class FocusRingContrastDomTest {
    private companion object {
        val stylesLoaded = loadA11yStyles()

        const val HTML = """
            <div class="lapis-sidebar"><button class="lapis-sidebar-group-header btn" id="group">g</button></div>
            <div class="lapis-conference-controls-row"><button class="btn btn-secondary" id="row">r</button></div>
            <button class="btn lapis-chat-composer-send" id="send">s</button>
            <div class="lapis-conference-dock-bar" style="position: static"><button class="btn btn-secondary" id="dock">d</button></div>
            <nav class="navbar lapis-navbar"><ul class="navbar-nav"><li><a class="nav-link" href="#" id="nav">n</a></li></ul>
              <ul class="dropdown-menu show" style="position: static"><li><a class="dropdown-item" href="#" id="item">i</a></li></ul></nav>
            <button class="btn btn-primary" id="primary">p</button>
            <input class="form-control" id="field">
            <a href="#x" id="link">a link</a>
            <details><summary id="summary">s</summary></details>
            <div class="lapis-float-strip-cell" style="position: static"><button id="media" class="btn">m</button></div>
        """
    }

    private class Case(
        val id: String,
        val token: String,
        val offset: String,
        val ground: String,
    )

    private val cases =
        listOf(
            Case("group", "--lapis-fleck-ink", "-2px", "--lapis-surface"),
            Case("row", "--lapis-accent", "2px", "--lapis-surface"),
            Case("send", "--lapis-accent", "2px", "--lapis-surface"),
            Case("dock", "--lapis-accent", "2px", "--lapis-surface"),
            Case("nav", "--lapis-nav-text", "2px", "--lapis-nav"),
            Case("item", "--lapis-accent", "2px", "--lapis-surface"),
            Case("primary", "--lapis-fleck-ink", "2px", "--lapis-bg"),
            Case("field", "--lapis-fleck-ink", "0px", "--lapis-bg"),
            Case("link", "--lapis-fleck-ink", "2px", "--lapis-bg"),
            Case("summary", "--lapis-fleck-ink", "2px", "--lapis-bg"),
            Case("media", "--lapis-fleck", "2px", "--lapis-tile-bg"),
        )

    @Test
    fun everyPlace_hasItsRing_withContrast_andNoHalo() {
        assertTrue(stylesLoaded)
        withHtml(HTML) { host ->
            forEachTheme { theme ->
                cases.forEach { case ->
                    val element = host.one("#${case.id}")
                    focusVisibly(element)
                    assertEquals(element, document.activeElement, "$theme ${case.id}: focus")
                    assertTrue(element.matches(":focus-visible"), "$theme ${case.id}: focus-visible")
                    val style = styleOf(element)
                    assertEquals("solid", style.outlineStyle as String, "$theme ${case.id}")
                    assertEquals(case.offset, style.outlineOffset as String, "$theme ${case.id}: offset")
                    assertEquals("2px", style.outlineWidth as String, "$theme ${case.id}: width")
                    val around = element.parentElement!!
                    assertEquals(tokenColor(around, case.token), style.outlineColor as String, "$theme ${case.id}: colour")
                    val ratio = contrast(style.outlineColor as String, tokenColor(around, case.ground))
                    assertTrue(ratio >= 3.0, "$theme ${case.id}: ring contrast $ratio")
                    assertEquals("none", style.boxShadow as String, "$theme ${case.id}: halo")
                }
            }
        }
    }

    /** R16 -- the ring of a field must not be cut off by the scroll container of a table. */
    @Test
    fun fieldRing_isNotClipped_inATableAndAnInputGroup() {
        val html =
            """<div class="table-responsive" id="scroll"><table class="table"><tbody><tr><td><input class="form-control" id="cell"></td>
               </tr></tbody></table></div>
               <div class="input-group" id="group"><input class="form-control" id="grouped"><button class="btn">x</button></div>"""
        withHtml(html) { host ->
            val cell = host.one("#cell")
            focusVisibly(cell)
            val style = styleOf(cell)
            val extent =
                (style.outlineWidth as String).removeSuffix("px").toDouble() +
                    (style.outlineOffset as String).removeSuffix("px").toDouble()
            val field = cell.getBoundingClientRect()
            val clip = host.one("#scroll").getBoundingClientRect()
            assertTrue(field.left - extent >= clip.left, "left ${field.left - extent} < ${clip.left}")
            assertTrue(field.top - extent >= clip.top, "top ${field.top - extent} < ${clip.top}")
            assertTrue(field.right + extent <= clip.right, "right ${field.right + extent} > ${clip.right}")
            assertTrue(field.bottom + extent <= clip.bottom, "bottom ${field.bottom + extent} > ${clip.bottom}")
            assertEquals("visible", styleOf(host.one("#group")).overflow as String)
        }
    }
}
