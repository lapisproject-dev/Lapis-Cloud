package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

private const val ADMIN_ID = "00000000-0000-0000-0000-000000000001"
private const val BOARD_ID = "00000000-0000-0000-0000-000000000002"
private const val TREASURER_ID = "00000000-0000-0000-0000-000000000003"
private const val MEMBER_ID = "00000000-0000-0000-0000-000000000004"

/** V1.9.357 -- the organisation's country: ADMIN only, exact selectable codes, audited once per change, not part of the generic update. */
class OrganizationSettingsCountryTest :
    FunSpec({
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }

        fun setRaw(value: String?) =
            transaction {
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) { it[countryCode] = value }
            }

        fun auditCount(): Long =
            transaction {
                AuditLogEntryTable
                    .selectAll()
                    .where {
                        (AuditLogEntryTable.entityType eq AuditEntityType.ORGANIZATION_SETTINGS) and
                            (AuditLogEntryTable.entityId eq ORGANIZATION_SETTINGS_ID)
                    }.count()
            }

        beforeTest { setRaw(null) }
        afterSpec { setRaw(null) }

        fun withApp(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    install(StatusPages) {
                        exception<UnauthenticatedException> {
                            call,
                            cause,
                            ->
                            call.respondText(cause.message, status = HttpStatusCode.Unauthorized)
                        }
                        exception<ForbiddenException> { call, cause -> call.respondText(cause.message, status = HttpStatusCode.Forbidden) }
                        exception<ConflictException> { call, cause -> call.respondText(cause.message, status = HttpStatusCode.Conflict) }
                    }
                    routing { registerCountryTestRoutes() }
                }
                block()
            }

        suspend fun HttpClient.setCountry(
            who: String?,
            code: String?,
        ) = post("/t/country" + (code?.let { "?code=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: "")) {
            if (who != null) header("X-Member-Id", who)
        }

        suspend fun HttpClient.country(): String = get("/t/get") { header("X-Member-Id", ADMIN_ID) }.bodyAsText()

        test("ADMIN sets and removes the country; the default is none") {
            withApp {
                client.country() shouldBe "-"
                client.setCountry(ADMIN_ID, "DE").bodyAsText() shouldBe "DE"
                client.country() shouldBe "DE"
                client.setCountry(ADMIN_ID, null).bodyAsText() shouldBe "-"
            }
        }

        test("anything but an exact selectable code is refused and nothing changes") {
            withApp {
                for (bad in listOf("de", "XS", "ZZ", "DEU", "", " DE")) {
                    client.setCountry(ADMIN_ID, bad).status shouldBe HttpStatusCode.Conflict
                }
                client.country() shouldBe "-"
            }
        }

        test("BOARD, TREASURER, MEMBER and anonymous callers are refused") {
            withApp {
                for (who in listOf(BOARD_ID, TREASURER_ID, MEMBER_ID)) {
                    client.setCountry(who, "DE").status shouldBe HttpStatusCode.Forbidden
                }
                client.setCountry(null, "DE").status shouldBe HttpStatusCode.Unauthorized
                client.country() shouldBe "-"
            }
        }

        test("audit only on a real change; the generic update leaves the column untouched") {
            withApp {
                val before = auditCount()
                client.setCountry(ADMIN_ID, "AT")
                client.setCountry(ADMIN_ID, "AT")
                auditCount() shouldBe before + 1
                val name = client.get("/t/name") { header("X-Member-Id", ADMIN_ID) }.bodyAsText()
                client
                    .post(
                        "/t/generic?name=${java.net.URLEncoder.encode(name, "UTF-8")}",
                    ) { header("X-Member-Id", ADMIN_ID) }
                    .bodyAsText() shouldBe
                    "AT"
            }
        }
    })

private fun service(call: io.ktor.server.application.ApplicationCall) =
    OrganizationSettingsService(call = call, pulpitRecording = network.lapis.cloud.server.encounter.NO_PULPIT_RECORDING)

private fun Route.registerCountryTestRoutes() {
    post("/t/country") {
        call.respondText(service(call).updateOrganizationCountryCode(call.request.queryParameters["code"]).countryCode ?: "-")
    }
    get("/t/get") { call.respondText(service(call).getOrganizationSettings().countryCode ?: "-") }
    get("/t/name") { call.respondText(service(call).getOrganizationSettings().name) }
    post("/t/generic") {
        val dto =
            service(call).updateOrganizationSettings(
                network.lapis.cloud.shared.domain
                    .OrganizationSettingsInput(name = call.request.queryParameters["name"]!!),
            )
        call.respondText(dto.countryCode ?: "-")
    }
}
