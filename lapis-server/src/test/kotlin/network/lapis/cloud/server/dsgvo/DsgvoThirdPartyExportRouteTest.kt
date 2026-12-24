package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.DsgvoAuditLogTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.PrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessNotice
import network.lapis.cloud.server.routes.DsgvoExportRateLimits
import network.lapis.cloud.server.routes.registerDsgvoRoutes
import network.lapis.cloud.server.rpc.DsgvoService
import network.lapis.cloud.server.rpc.ThrowawayMembers
import network.lapis.cloud.server.rpc.withServiceCaller
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DeliveryStatus
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.PeerProtectionDeniedException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

private const val CANARY = "CANARY-7f3a-private-text"

private class RecordingNotifier : PrivateDataAccessMailer {
    val sent = CopyOnWriteArrayList<Pair<String, PrivateDataAccessNotice>>()

    override fun send(
        email: String,
        notice: PrivateDataAccessNotice,
        actorName: String,
        occurredAt: LocalDateTime,
    ): DeliveryStatus {
        sent += email to notice
        return DeliveryStatus.SENT
    }
}

/**
 * V1.9.388 (SEC-01): the export an administrator makes about someone else carries no message text (canary string), is refused against another
 * administrator, throttled, marked no-store, and announced to the person; the self export stays complete.
 */
class DsgvoThirdPartyExportRouteTest :
    FunSpec({
        val members = ThrowawayMembers()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec {
            transaction {
                AuditLogEntryTable.deleteWhere { actorMemberId inList members.ids }
                DsgvoAuditLogTable.deleteWhere { (actorMemberId inList members.ids) or (subjectMemberId inList members.ids) }
            }
            members.cleanup()
        }

        test("third-party export: no canary, counts instead, headers, notice; self export: full text; admin on admin refused") {
            val subject = members.create(email = "dsgvo-tp-subject@example.test", displayName = "Auskunft Subjekt")
            val other = members.create(email = "dsgvo-tp-other@example.test", displayName = "Auskunft Gegenueber")
            val admin = members.create(email = "dsgvo-tp-admin@example.test", role = AccountRole.ADMIN)
            val admin2 = members.create(email = "dsgvo-tp-admin2@example.test", role = AccountRole.ADMIN)
            val board = members.create(email = "dsgvo-tp-board@example.test", role = AccountRole.BOARD)
            members.message(from = subject, to = other, sentAt = LocalDateTime(2026, 3, 1, 10, 0), body = "$CANARY sent")
            members.message(from = other, to = subject, sentAt = LocalDateTime(2026, 3, 1, 11, 0), body = "$CANARY received")
            val notifier = RecordingNotifier()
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
                        exception<PeerProtectionDeniedException> {
                            call,
                            cause,
                            ->
                            call.respondText(cause.message, status = HttpStatusCode.Forbidden)
                        }
                    }
                    routing { registerDsgvoRoutes(exportLimiter = DsgvoExportRateLimits(), notifier = notifier) }
                }
                val byAdmin = client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", admin.toString()) }
                byAdmin.status shouldBe HttpStatusCode.OK
                byAdmin.headers["Cache-Control"] shouldBe "no-store"
                byAdmin.headers["X-Content-Type-Options"] shouldBe "nosniff"
                val thirdParty = byAdmin.bodyAsText()
                thirdParty shouldNotContain CANARY
                thirdParty shouldContain "\"audience\":\"THIRD_PARTY\""
                thirdParty shouldContain "contentWithheld"
                thirdParty shouldContain "\"sentCount\":1"
                thirdParty shouldContain "\"receivedCount\":1"
                notifier.sent.map { it.second } shouldBe listOf(PrivateDataAccessNotice.DSGVO_EXPORT_ABOUT_YOU)
                notifier.sent.single().first shouldBe "dsgvo-tp-subject@example.test"

                val bySelf = client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", subject.toString()) }
                bySelf.status shouldBe HttpStatusCode.OK
                val own = bySelf.bodyAsText()
                own shouldContain "$CANARY sent"
                own shouldContain "$CANARY received"
                own shouldContain "counterpartDisplayName"
                own shouldContain "\"audience\":\"DATA_SUBJECT\""
                notifier.sent.size shouldBe 1 // no notice for a self export

                client.get("/api/dsgvo/members/$admin2/export") { header("X-Member-Id", admin.toString()) }.status shouldBe
                    HttpStatusCode.Forbidden
                client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", board.toString()) }.status shouldBe
                    HttpStatusCode.Forbidden
            }
        }

        test("rate limits: the 3rd third-party export in the window and the 2nd self export are answered with 429") {
            val subject = members.create(email = "dsgvo-rl-subject@example.test")
            val admin = members.create(email = "dsgvo-rl-admin@example.test", role = AccountRole.ADMIN)
            val limits =
                DsgvoExportRateLimits(
                    thirdParty = FederationInboxRateLimiter(maxRequests = 2, window = 1.hours),
                    self = FederationInboxRateLimiter(maxRequests = 1, window = 1.hours),
                )
            testApplication {
                application {
                    install(StatusPages) {
                        exception<ForbiddenException> { call, cause -> call.respondText(cause.message, status = HttpStatusCode.Forbidden) }
                    }
                    routing { registerDsgvoRoutes(exportLimiter = limits) }
                }
                repeat(2) {
                    client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", admin.toString()) }.status shouldBe
                        HttpStatusCode.OK
                }
                client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", admin.toString()) }.status shouldBe
                    HttpStatusCode.TooManyRequests
                client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", subject.toString()) }.status shouldBe
                    HttpStatusCode.OK
                client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", subject.toString()) }.status shouldBe
                    HttpStatusCode.TooManyRequests
            }
        }

        test("listExportsAboutMe shows the administrator export, not the self export") {
            val subject = members.create(email = "dsgvo-list-subject@example.test")
            val admin = members.create(email = "dsgvo-list-admin@example.test", role = AccountRole.ADMIN)
            testApplication {
                application {
                    install(StatusPages) {
                        exception<ForbiddenException> { call, cause -> call.respondText(cause.message, status = HttpStatusCode.Forbidden) }
                    }
                    routing { registerDsgvoRoutes() }
                }
                client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", admin.toString()) }.status shouldBe
                    HttpStatusCode.OK
                client.get("/api/dsgvo/members/$subject/export") { header("X-Member-Id", subject.toString()) }.status shouldBe
                    HttpStatusCode.OK
            }
            withServiceCaller {
                val seen = call(caller = subject) { c -> DsgvoService(call = c).listExportsAboutMe() }.getOrThrow()
                seen.size shouldBe 1
                call(caller = admin) { c -> DsgvoService(call = c).listExportsAboutMe() }.getOrThrow().size shouldBe 0
            }
        }
    })
