package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.series.MeetingMinorityRequestTable
import network.lapis.cloud.server.governance.series.MeetingMinoritySupportTable
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingSeriesKind
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MinorityRequestStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.375 -- [MeetingMinorityPersonalData]: the creator's and the supporters' links are exported and cut on erasure, the rows stay. */
class MeetingMinorityPersonalDataTest :
    FunSpec({
        val members = mutableListOf<Uuid>()
        val committeeId = Uuid.random()
        val seriesId = Uuid.random()
        val requestId = Uuid.random()
        val at = LocalDateTime(2026, 1, 1, 0, 0)

        beforeSpec {
            DatabaseConfig.connect()
        }

        afterSpec {
            transaction {
                MeetingMinoritySupportTable.deleteWhere { MeetingMinoritySupportTable.requestId eq requestId }
                MeetingMinorityRequestTable.deleteWhere { MeetingMinorityRequestTable.id eq requestId }
                MeetingSeriesTable.deleteWhere { MeetingSeriesTable.id eq seriesId }
                CommitteeTable.deleteWhere { CommitteeTable.id eq committeeId }
                AccountTable.deleteWhere { AccountTable.memberId inList members }
                MemberTable.deleteWhere { MemberTable.id inList members }
            }
        }

        fun newMember(): Uuid {
            val id = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[MemberTable.id] = id
                    it[displayName] = "Minority Test"
                    it[email] = "minority-dsgvo-$id@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2020, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[AccountTable.id] = Uuid.random()
                    it[memberId] = id
                    it.legacyAccountRole(role = AccountRole.MEMBER)
                }
            }
            members += id
            return id
        }

        test("export lists created requests and supports, erasure cuts both links and clears the reason, rows and counters stay") {
            val creator = newMember()
            val supporter = newMember()
            val bystander = newMember()
            transaction {
                CommitteeTable.insert {
                    it[id] = committeeId
                    it[name] = "Minority DSGVO $committeeId"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "x"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = at
                }
                MeetingSeriesTable.insert {
                    it[id] = seriesId
                    it[MeetingSeriesTable.committeeId] = committeeId
                    it[kind] = MeetingSeriesKind.ORDINARY
                    it[titleTemplate] = "T"
                    it[rrule] = "FREQ=MONTHLY"
                    it[dtstart] = at
                    it[leadDays] = 30
                    it[defaultFormat] = MeetingFormat.ONLINE
                    it[status] = MeetingSeriesStatus.ACTIVE
                    it[createdAt] = at
                    it[updatedAt] = at
                }
                MeetingMinorityRequestTable.insert {
                    it[id] = requestId
                    it[MeetingMinorityRequestTable.committeeId] = committeeId
                    it[MeetingMinorityRequestTable.seriesId] = seriesId
                    it[title] = "Sondersitzung"
                    it[reason] = "Freitext des Mitglieds"
                    it[status] = MinorityRequestStatus.OPEN
                    it[openSlot] = "$committeeId:$creator"
                    it[requiredCount] = 3
                    it[electorateCount] = 10
                    it[createdBy] = creator
                    it[createdAt] = at
                    it[expiresOn] = LocalDate(2027, 1, 1)
                }
                listOf(supporter, bystander).forEach { m ->
                    MeetingMinoritySupportTable.insert {
                        it[id] = Uuid.random()
                        it[MeetingMinoritySupportTable.requestId] = requestId
                        it[memberId] = m
                        it[createdAt] = at
                    }
                }
            }

            transaction {
                val creatorExport = MeetingMinorityPersonalData.exportMember(creator).jsonObject
                creatorExport["createdRequests"]!!.jsonArray.size shouldBe 1
                (creatorExport["supports"] as JsonArray).size shouldBe 0
                MeetingMinorityPersonalData
                    .exportMember(supporter)
                    .jsonObject["supports"]!!
                    .jsonArray.size shouldBe 1
            }

            transaction {
                val outcomes = MeetingMinorityPersonalData.eraseMember(memberId = creator, mode = ErasureMode.ANONYMIZE)
                outcomes.associate { it.table to it.rowsAnonymized } shouldBe
                    mapOf("meeting_minority_request" to 1, "meeting_minority_support" to 0)
                MeetingMinorityPersonalData.eraseMember(memberId = supporter, mode = ErasureMode.ANONYMIZE)
            }

            transaction {
                val request = MeetingMinorityRequestTable.selectAll().where { MeetingMinorityRequestTable.id eq requestId }.single()
                request[MeetingMinorityRequestTable.createdBy] shouldBe null
                request[MeetingMinorityRequestTable.reason] shouldBe null
                // the plain-text creator id in open_slot is gone, the request stays OPEN with a non-personal slot of the same shape
                request[MeetingMinorityRequestTable.status] shouldBe MinorityRequestStatus.OPEN
                val slot = request[MeetingMinorityRequestTable.openSlot]!!
                slot shouldNotContain creator.toString()
                slot shouldStartWith "$committeeId:"
                slot shouldNotBe "$committeeId:$creator"
                request[MeetingMinorityRequestTable.requiredCount] shouldBe 3
                request[MeetingMinorityRequestTable.title] shouldBe "Sondersitzung"
                val supports = MeetingMinoritySupportTable.selectAll().where { MeetingMinoritySupportTable.requestId eq requestId }.toList()
                supports.size shouldBe 2
                supports.map { it[MeetingMinoritySupportTable.memberId] }.toSet() shouldBe setOf(null, bystander)
            }
        }
    })
