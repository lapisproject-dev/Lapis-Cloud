package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/** V1.9.405 -- `meeting.proxy_admission_decided_by` is part of the export and of the retained-row counter of [GovernancePersonalData]. */
class MeetingProxyAdmissionPersonalDataTest :
    FunSpec({
        val fx = SessionFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanup() }

        test("the person who decided about proxies sees the meeting, erasure retains and counts it") {
            val decider = fx.newMember(name = "DP Decider").memberId
            val committee = fx.newCommittee()
            val (meeting, _) = fx.newMeeting(committee = committee)
            transaction { seedAdmissionDecision(meetingId = meeting, decidedBy = decider) }

            val export = transaction { GovernancePersonalData.exportMember(decider).jsonObject }
            val entry =
                export
                    .getValue("meetingProxyAdmissionsDecided")
                    .jsonArray
                    .single()
                    .jsonObject
            entry.getValue("id").jsonPrimitive.content shouldBe meeting.toString()
            entry.keys shouldBe setOf("id", "title", "scheduledAt", "status", "proxyAdmissionDecision", "proxyAdmissionDecidedAt")

            val outcomes = transaction { GovernancePersonalData.eraseMember(memberId = decider, mode = ErasureMode.ANONYMIZE) }
            outcomes.single { it.table == "meeting" }.rowsRetained shouldBe 1
            transaction {
                MeetingTable.selectAll().where { MeetingTable.id eq meeting }.single()[MeetingTable.proxyAdmissionDecidedBy] shouldBe
                    decider
            }
        }
    })
