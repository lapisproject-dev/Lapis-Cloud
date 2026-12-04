package network.lapis.cloud.client

import io.kvision.html.div
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

/** V1.9.355: the restore loop of a "Mehr laden" list. */
class MasterDetailRestoreDepthDomTest {
    private fun run(
        rememberedDepth: Int,
        foundOnPage: Int?,
        pagesAvailable: Int = 8,
        check: (loaded: Int, fallbackFocused: Boolean, linkFocused: Boolean) -> Unit,
    ): Promise<Unit> =
        formTest {
            MasterDetailFocus.clearAll()
            MasterDetailFocus.remember("/r", "wanted")
            MasterDetailFocus.rememberDepth("/r", rememberedDepth)
            mountedForm("restore-depth") { root, element ->
                root.div("Liste") { addCssClass("fallback-target") }
                awaitUntil("the target") { element().querySelector(".fallback-target") != null }
                var loaded = 1
                restoreListDepth(
                    base = "/r",
                    screenCap = MASTER_DETAIL_MAX_RESTORE_PAGES,
                    loadNextPage = {
                        if (loaded >= pagesAvailable) {
                            false
                        } else {
                            loaded++
                            if (loaded == foundOnPage) root.div { recordLink("W", "/r", "wanted") }
                            true
                        }
                    },
                    fallback = { element().querySelector(".fallback-target") as? HTMLElement },
                )
                if (foundOnPage != null) {
                    awaitUntil("the link") { element().querySelector("a[data-record-id]") != null }
                    kotlinx.coroutines.delay(50)
                }
                val active = kotlinx.browser.document.activeElement as? HTMLElement
                check(
                    loaded,
                    active?.classList?.contains("fallback-target") == true,
                    active?.getAttribute(RECORD_ID_ATTRIBUTE) == "wanted",
                )
            }
        }

    @Test
    fun aRememberedDepthOfSeven_loadsExactlyFivePages(): Promise<Unit> =
        run(rememberedDepth = 7, foundOnPage = null) { loaded, fallbackFocused, _ ->
            assertEquals(5, loaded)
            assertEquals(true, fallbackFocused, "not found: the focus goes to the heading")
        }

    @Test
    fun theLoadStops_whenTheRecordShowsUp(): Promise<Unit> =
        run(rememberedDepth = 5, foundOnPage = 2) { loaded, _, linkFocused ->
            assertEquals(2, loaded)
            assertEquals(true, linkFocused)
        }

    @Test
    fun theLoadStops_whenThereIsNoMorePage(): Promise<Unit> =
        run(rememberedDepth = 5, foundOnPage = null, pagesAvailable = 3) { loaded, _, _ ->
            assertEquals(3, loaded)
        }
}
