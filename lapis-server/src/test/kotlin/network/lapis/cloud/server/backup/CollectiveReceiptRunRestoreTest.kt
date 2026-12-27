package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** V1.9.400 -- a restored run is aborted and never continued; finished runs stay as they are. */
class CollectiveReceiptRunRestoreTest :
    FunSpec({
        val now = LocalDateTime(2026, 1, 2, 3, 4)

        fun row(state: String) =
            JsonObject(mapOf("state" to JsonPrimitive(state), "active_key" to JsonPrimitive("2025"), "finished_at" to JsonNull))

        test("a RUNNING run becomes ABORTED and frees its year") {
            val restored = neutralizeQueueRow(table = "collective_receipt_run", row = row("RUNNING"), now = now)
            restored["state"] shouldBe JsonPrimitive("ABORTED")
            restored["active_key"] shouldBe JsonNull
            restored["finished_at"] shouldBe JsonPrimitive(now.toString())
        }

        test("a finished run is left untouched") {
            neutralizeQueueRow(table = "collective_receipt_run", row = row("COMPLETED"), now = now) shouldBe row("COMPLETED")
        }
    })
