package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

/**
 * V1.9.388 (SEC-03) tripwire. Every RPC method of the governance services is either GATED (the body starts with the governance read gate)
 * or listed here with a reason. A new method changes the counts and so fails this test until it is classified on purpose.
 */
class GovernanceReadGateTripwireTest :
    FunSpec({
        val rpc = "src/main/kotlin/network/lapis/cloud/server/rpc"

        /** method name -> classification with reason; everything else MUST be gated. */
        val notGatedInBody: Map<String, String> =
            mapOf(
                "countGeneralAssemblyEligible" to "SELF_DELEGATE: delegates to the gated countCommitteeEligible",
                "getConferenceMeetingState" to "ROOM_AUTHORIZED: MeetingSessionAccess decides per room (invited guests)",
                "openConferenceMeeting" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
                "setConferenceAttendance" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
                "adoptConnectedAttendance" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
                "establishConferenceQuorum" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
                "moveConferenceAgenda" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
                "attachConferenceMotion" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
                "openConferenceMotionVote" to "ROOM_AUTHORIZED: MeetingSessionAccess (LEAD)",
            )
        val gateTokens = listOf("requireGovernanceReader()", "governanceReader(call)")

        fun methods(file: String): List<Pair<String, String>> {
            val text = File("$rpc/$file").readText()
            val starts = Regex("""^ {4}override suspend fun (\w+)\(""", RegexOption.MULTILINE).findAll(text).toList()
            return starts.mapIndexed { i, m ->
                val end = if (i + 1 < starts.size) starts[i + 1].range.first else text.length
                m.groupValues[1] to text.substring(m.range.first, end)
            }
        }

        test("GovernanceService: 59 methods, every one gated except the classified ones") {
            val all = methods("GovernanceService.kt")
            all.size shouldBe 59
            notGatedInBody.keys.forEach { name -> all.any { it.first == name } shouldBe true }
            for ((name, body) in all) {
                if (name in notGatedInBody) continue
                (gateTokens.any { body.contains(it) }) shouldBe true
            }
            // The gate comes before any id parsing / transaction in the gated bodies that have a block body.
            for ((name, body) in all) {
                if (name in notGatedInBody || !body.contains("val current = resolveCurrentMember(call)")) continue
                val gateAt = body.indexOf("requireGovernanceReader()")
                val firstUse =
                    listOf("transaction", ".toMeetingUuid()", ".toCommitteeUuid()", ".toVoteUuid()").map { body.indexOf(it) }.filter {
                        it >=
                            0
                    }
                if (gateAt < 0) error("$name has no gate after resolveCurrentMember")
                (firstUse.all { gateAt < it }) shouldBe true
            }
        }

        test("the other governance services gate through the member source or the actor helper") {
            val counts =
                mapOf(
                    "MeetingProtocolService.kt" to 8,
                    "MeetingSeriesService.kt" to 21,
                    "ProtocolDraftService.kt" to 6,
                    "MeetingInvitationMailService.kt" to 8,
                    "MeetingRewardService.kt" to 11,
                    "ElectionService.kt" to 20,
                    "SystemicConsensusService.kt" to 19,
                )
            for ((file, expected) in counts) {
                methods(file).size shouldBe expected
                File("$rpc/$file").readText() shouldContain
                    "governanceReader(call)".let { if (file == "MeetingRewardService.kt") "requireGovernanceReader()" else it }
                if (file == "ElectionService.kt" || file == "SystemicConsensusService.kt") {
                    for ((name, body) in methods(file)) {
                        (gateTokens.any { body.contains(it) }) shouldBe true
                    }
                }
            }
        }
    })
