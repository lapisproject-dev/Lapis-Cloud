package network.lapis.cloud.server.clientversion

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import java.io.File

/**
 * V1.9.404 -- a booking refused because its fiscal year is closed (`FiscalPeriodLockedException`) must reach the person with its own text,
 * which `guarded {}` / `handleGuardedFailure` / `errorText` provide. This scan fails when a client file that calls a booking RPC catches
 * `Throwable`/`Exception` and answers with a fixed `notifyError(tr(...))` of its own.
 *
 * HEURISTIC, not a proof: it reads the text after the `catch`, and a new client file with such a call has to be added to [BOOKING_FILES].
 */
private val CLIENT_DIR =
    File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client") }

private val BOOKING_FILES =
    listOf(
        "LedgerScreen.kt",
        "JournalReversalUi.kt",
        "OpenItemsScreen.kt",
        "OpenItemDialogs.kt",
        "OpenItemGuard.kt",
        "ContributionsScreen.kt",
        "SepaBatchesScreen.kt",
        "SepaGuard.kt",
        "BankStatementImportScreen.kt",
        "TravelExpenseApprovalsScreen.kt",
        "TravelExpenseLtrPanel.kt",
        "TravelExpenseSepaPanel.kt",
        "VolunteerAllowanceApprovalsScreen.kt",
        "EventCheckInScreen.kt",
    )

private val GENERIC_CATCH = Regex("""catch \(\w+: (?:Throwable|Exception)\)""")
private const val BLOCK_LINES = 8

/** Lines of the `catch` blocks of [source] that show their own text instead of the typed one. */
internal fun ownMessageCatches(source: String): List<Int> {
    val lines = source.lines()
    return lines.indices.filter { index ->
        if (!GENERIC_CATCH.containsMatchIn(lines[index])) return@filter false
        val block =
            lines
                .drop(index + 1)
                .take(BLOCK_LINES)
                .takeWhile { !it.trimStart().startsWith("}") }
                .joinToString("\n")
        Regex("""notifyError\(\s*tr\(""").containsMatchIn(block)
    }
}

class FiscalLockedClientPathSourceScanTest :
    FunSpec({
        test("the scan finds a catch with its own message and accepts a rethrow") {
            ownMessageCatches("} catch (e: Throwable) {\n    notifyError(tr(\"x\"))\n}").size.let { (it == 1).shouldBeTrue() }
            ownMessageCatches("} catch (e: Throwable) {\n    guarded<T> { throw e }\n}").shouldBeEmpty()
        }

        test("no booking screen hides the closed-year text behind its own message") {
            val findings =
                BOOKING_FILES.flatMap { name ->
                    val file = File(CLIENT_DIR, name)
                    file.exists().shouldBeTrue()
                    ownMessageCatches(file.readText()).map { "$name:${it + 1}" }
                }
            findings.shouldBeEmpty()
        }
    })
