package network.lapis.cloud.server.dsgvo

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.backup.OrganizationSchemaCatalog
import network.lapis.cloud.server.backup.RestoreIncompleteException
import network.lapis.cloud.server.backup.withPushSwitchOff
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.push.PushDeviceStore
import network.lapis.cloud.server.push.PushFixture
import network.lapis.cloud.server.push.testEndpoint
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

class PushDevicePersonalDataTest :
    FunSpec({
        val fx = PushFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanUp() }

        test("export names no token, hash or session; erasure deletes devices and open notifications in every mode") {
            ErasureMode.entries.forEach { mode ->
                val member = fx.member()
                val endpoint = testEndpoint()
                fx.device(memberId = member, endpoint = endpoint)
                transaction {
                    PushDeviceStore.enqueueForMemberInTx(
                        memberId = member,
                        now =
                            network.lapis.cloud.server.db.DbClock
                                .nowLocalDateTime(),
                    )
                }
                val export = transaction { PushDevicePersonalData.exportMember(member) }.toString()
                export.contains("CHROMIUM") shouldBe true
                listOf(endpoint, PushDeviceStore.tokenHash(endpoint), "token", "session").forEach { export shouldNotContain it }
                val outcome = transaction { PushDevicePersonalData.eraseMember(memberId = member, mode = mode) }
                outcome.map { it.table to it.rowsDeleted } shouldBe listOf("push_outbox" to 1, "push_device" to 1)
                fx.deviceCount(member) shouldBe 0
            }
        }

        test("the push tables are not part of a backup and a restore always writes the switch off") {
            OrganizationSchemaCatalog.EXCLUDED_TABLES.keys.containsAll(listOf("push_device", "push_outbox")) shouldBe true
            val off = JsonPrimitive(false)
            withPushSwitchOff(JsonObject(mapOf("push_enabled" to JsonPrimitive(true))))["push_enabled"] shouldBe off
            withPushSwitchOff(JsonObject(emptyMap()))["push_enabled"] shouldBe off
            shouldThrow<RestoreIncompleteException> { withPushSwitchOff(JsonObject(mapOf("push_enabled" to JsonPrimitive("true")))) }
        }
    })
