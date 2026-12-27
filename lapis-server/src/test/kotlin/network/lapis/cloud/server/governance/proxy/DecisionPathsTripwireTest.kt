package network.lapis.cloud.server.governance.proxy

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import java.io.File

/**
 * V1.9.402 -- source tripwires: one writer of voting_proxy, one present-rights count, and `castByMemberId`/`onBehalfOf` only on the
 * election path (never for a Vote, a consensus round, a poll or a written resolution).
 */
class DecisionPathsTripwireTest :
    FunSpec({
        val root = File("src/main/kotlin/network/lapis/cloud/server")
        val files = root.walkTopDown().filter { it.extension == "kt" }.toList()

        fun filesMatching(regex: Regex): List<String> =
            files.filter { regex.containsMatchIn(it.readText()) }.map { it.relativeTo(root).invariantSeparatorsPath }

        test("the scan is not empty") { files.size shouldBeGreaterThan 300 }

        test("VotingProxyTable is written by VotingProxyStore only") {
            filesMatching(
                Regex("""VotingProxyTable\s*\.\s*(insert|update|upsert|deleteWhere|batchInsert)"""),
            ) shouldContainExactlyInAnyOrder
                listOf("governance/proxy/VotingProxyStore.kt")
        }

        test("present-or-represented is spelled in one place") {
            filesMatching(
                Regex("""listOf\(\s*AttendanceStatus\.PRESENT\s*,\s*AttendanceStatus\.REPRESENTED\s*\)"""),
            ) shouldContainExactlyInAnyOrder listOf("governance/proxy/PresentVotingRights.kt")
        }

        test("a carried ballot exists on the election path only") {
            filesMatching(Regex("""onBehalfOf\b|onBehalfOfMemberId""")) shouldContainExactlyInAnyOrder listOf("rpc/ElectionService.kt")
        }

        test("a written resolution publishes no webhook (the public API does not show it)") {
            val publishing = filesMatching(Regex("""WebhookEventPublisher\s*\."""))
            publishing.filter { it.startsWith("governance/written/") } shouldContainExactlyInAnyOrder emptyList()
        }
    })
