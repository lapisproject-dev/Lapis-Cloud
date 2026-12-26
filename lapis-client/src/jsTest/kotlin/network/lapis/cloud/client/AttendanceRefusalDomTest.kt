package network.lapis.cloud.client

import io.kvision.html.ButtonStyle
import io.kvision.html.div
import kotlinx.browser.document
import network.lapis.cloud.shared.rpc.FormRefusalException
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.398 -- a refused attendance batch marks and focuses the refused row, not the first one, without a toast. */
class AttendanceRefusalDomTest {
    @Test
    fun theRefusedRow_isMarkedAndFocused_withItsSentence(): Promise<Unit> =
        formTest {
            mountedForm("attendance-refusal") { root, element ->
                val form = root.lapisForm()
                repeat(3) { form.panel.div("row $it", className = "attendance-row") }
                val button = newActionButton(ActionIcon.SAVE, "Speichern", ButtonStyle.PRIMARY)
                form.buttons(primary = button)
                awaitUntil("the rows") { element().querySelectorAll(".attendance-row").length == 3 }
                val rows = element().allOf(".attendance-row")
                val toasts = document.querySelectorAll(".toastify").length
                form.submitRefusable(
                    button = button,
                    fieldFor = { null },
                    rowFor = { rows.getOrNull(it) },
                ) {
                    throw FormRefusalException(code = "ATTENDANCE_GUEST_NOT_ACTIVE", row = 2)
                }
                awaitUntil("marked") { rows[2].getAttribute("aria-invalid") == "true" }
                awaitUntil("focus") { document.activeElement === rows[2] }
                assertNull(rows[0].getAttribute("aria-invalid"))
                assertTrue(
                    element()
                        .querySelector("[role=alert]")
                        ?.textContent
                        .orEmpty()
                        .contains("nur aktive Mitglieder"),
                )
                assertEquals(toasts, document.querySelectorAll(".toastify").length, "no toast")
            }
        }
}
