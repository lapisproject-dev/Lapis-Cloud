package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.application.ApplicationCall
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.encounter.NO_PULPIT_RECORDING
import network.lapis.cloud.server.encounter.encounterApp
import network.lapis.cloud.server.encounter.failure
import network.lapis.cloud.server.encounter.runAs
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private val ADMIN = Uuid.parse("00000000-0000-0000-0000-000000000001")
private val BOARD = Uuid.parse("00000000-0000-0000-0000-000000000002")

/** V1.9.344 (T3) -- the instance switch of the translation: ADMIN only, audited once per real change, mirrored with the operator fact. */
class OrganizationSettingsTranslationTest :
    FunSpec({
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterTest { transaction { OrganizationTranslationSwitch.set(false) } }

        fun service(
            call: ApplicationCall,
            operatorReady: Boolean = false,
        ) = OrganizationSettingsService(call = call, pulpitRecording = NO_PULPIT_RECORDING, translationOperatorReady = operatorReady)

        fun auditEntries() =
            transaction {
                AuditLogEntryTable
                    .selectAll()
                    .where {
                        (AuditLogEntryTable.entityType eq AuditEntityType.ORGANIZATION_SETTINGS) and
                            (AuditLogEntryTable.entityId eq ORGANIZATION_SETTINGS_ID)
                    }.toList()
                    .filter { it[AuditLogEntryTable.afterSnapshot]?.contains("translationEnabled") == true }
            }

        test("only an ADMIN may switch; the answer mirrors the switch and the operator fact") {
            encounterApp {
                client.runAs(member = BOARD) { service(call = it).updateTranslationEnabled(true) }.failure<ForbiddenException>()
                val on =
                    client
                        .runAs(
                            member = ADMIN,
                        ) { service(call = it, operatorReady = true).updateTranslationEnabled(true) }
                        .getOrThrow()
                on.translationEnabled shouldBe true
                on.translationOperatorReady shouldBe true
                val read = client.runAs(member = ADMIN) { service(call = it).getOrganizationSettings() }.getOrThrow()
                read.translationEnabled shouldBe true
                read.translationOperatorReady shouldBe false
            }
        }

        test("one audit entry per real change, none for the value it already has") {
            encounterApp {
                val before = auditEntries().size
                client.runAs(member = ADMIN) { service(call = it).updateTranslationEnabled(true) }.getOrThrow()
                client.runAs(member = ADMIN) { service(call = it).updateTranslationEnabled(true) }.getOrThrow()
                auditEntries().size shouldBe before + 1
                client.runAs(member = ADMIN) { service(call = it).updateTranslationEnabled(false) }.getOrThrow()
                auditEntries().size shouldBe before + 2
                auditEntries().last()[AuditLogEntryTable.afterSnapshot]!! shouldContain "\"translationEnabled\":false"
            }
        }

        test("the generic settings update never touches the switch") {
            encounterApp {
                client.runAs(member = ADMIN) { service(call = it).updateTranslationEnabled(true) }.getOrThrow()
                val current = client.runAs(member = ADMIN) { service(call = it).getOrganizationSettings() }.getOrThrow()
                client
                    .runAs(member = ADMIN) {
                        service(call = it).updateOrganizationSettings(
                            network.lapis.cloud.shared.domain
                                .OrganizationSettingsInput(name = current.name),
                        )
                    }.getOrThrow()
                transaction { OrganizationTranslationSwitch.load() } shouldBe true
            }
        }
    })
