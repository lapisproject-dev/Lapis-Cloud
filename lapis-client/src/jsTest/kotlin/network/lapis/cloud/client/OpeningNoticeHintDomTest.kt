package network.lapis.cloud.client

import io.kvision.panel.SimplePanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import network.lapis.cloud.shared.domain.OpeningNoticeStatusDto
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V1.9.397/398 -- the line about held back "decision opened" notices: with a count, else nothing; a failed read stays silent. */
class OpeningNoticeHintDomTest {
    private fun check(
        id: String,
        expected: (String) -> Boolean,
        load: suspend () -> OpeningNoticeStatusDto,
    ): Promise<Unit> =
        formTest {
            withMountedRoot(id) { root, element ->
                renderOpeningNoticeHint(root as SimplePanel, load)
                delay(100)
                val text = element().querySelector(".lapis-opening-notice-hint")?.textContent.orEmpty()
                assertTrue(expected(text), text)
                assertEquals(
                    0,
                    kotlinx.browser.document
                        .querySelectorAll(".toastify")
                        .length,
                    "no toast",
                )
            }
        }

    @Test
    fun suppressedRecipients_areCounted() = check("notice-count", { "4" in it }) { OpeningNoticeStatusDto(suppressedRecipients = 4) }

    @Test
    fun noneSuppressed_isEmpty() = check("notice-zero", { it.isBlank() }) { OpeningNoticeStatusDto(suppressedRecipients = 0) }

    @Test
    fun aFailedRead_isEmpty() = check("notice-failed", { it.isBlank() }) { error("refused") }

    @Test
    fun aCancellation_isNotSwallowedIntoText() = check("notice-cancelled", { it.isBlank() }) { throw CancellationException("gone") }
}
