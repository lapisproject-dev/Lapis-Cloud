package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.mail.PrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessNotice
import network.lapis.cloud.server.rpc.ThrowawayMembers
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.security.StepUpGrants
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DeliveryStatus
import network.lapis.cloud.shared.domain.StepUpPurpose
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val ORIGIN = "http://localhost"
private const val PASSWORD = "Correct-Horse-Battery-9"

private class MutableClock(
    var now: Instant = Instant.parse("2026-12-24T10:00:00Z"),
) : kotlin.time.Clock {
    override fun now(): Instant = now
}

/** V1.9.388: the password confirmation before a backup export/restore. */
class StepUpRouteTest :
    FunSpec({
        val members = ThrowawayMembers()
        val mails = CopyOnWriteArrayList<PrivateDataAccessNotice>()
        val notifier =
            object : PrivateDataAccessMailer {
                override fun send(
                    email: String,
                    notice: PrivateDataAccessNotice,
                    actorName: String,
                    occurredAt: LocalDateTime,
                ): DeliveryStatus {
                    mails += notice
                    return DeliveryStatus.SENT
                }
            }

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec {
            transaction {
                AuditLogEntryTable.deleteWhere { actorMemberId inList members.ids }
                SessionTable.deleteWhere { memberId inList members.ids }
            }
            members.cleanup()
        }

        fun admin(
            label: String,
            withPassword: Boolean = true,
            role: AccountRole = AccountRole.ADMIN,
        ): Pair<Uuid, String> {
            val id = members.create(email = "stepup-$label@example.test", role = role)
            if (withPassword) {
                transaction {
                    AccountTable.update({ AccountTable.memberId eq id }) {
                        it[passwordHash] =
                            PasswordHasher.hash(PASSWORD)
                    }
                }
            }
            return id to SessionStore.createSession(memberId = id).rawToken
        }

        suspend fun HttpClient.stepUp(
            token: String?,
            password: String = PASSWORD,
            purpose: StepUpPurpose = StepUpPurpose.BACKUP_EXPORT,
            origin: String? = ORIGIN,
            contentType: ContentType? = ContentType.Application.Json,
            extra: Map<String, String> = emptyMap(),
        ) = post("/api/auth/step-up") {
            if (token != null) header("Cookie", "lapis_session=$token")
            if (origin != null) header("Origin", origin)
            extra.forEach { (k, v) -> header(k, v) }
            if (contentType != null) header("Content-Type", contentType.toString())
            setBody("{\"password\":\"$password\",\"purpose\":\"${purpose.name}\"}")
        }

        test("a correct password grants exactly one single-use, purpose-bound confirmation") {
            val (id, token) = admin("ok")
            val grants = StepUpGrants()
            testApplication {
                application { routing { registerStepUpRoutes(canonicalOrigin = ORIGIN, grants = grants, notifier = notifier) } }
                client.stepUp(token).status shouldBe HttpStatusCode.NoContent
            }
            val hash = SessionTokens.hash(token)
            grants.consume(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe true
            grants.consume(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe false // single use
            StepUpGrants().also { it.grant(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_EXPORT) }.let {
                // wrong purpose ...
                it.consume(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_RESTORE) shouldBe false
                // ... and the attempt used the confirmation up
                it.consume(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe false
            }
        }

        test("the grant is used once and expires after 120 seconds") {
            val clock = MutableClock()
            val grants = StepUpGrants(clock = clock)
            val member = Uuid.random()
            grants.grant(sessionTokenHash = "h1", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT)
            grants.consume(sessionTokenHash = "h1", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe true
            grants.consume(sessionTokenHash = "h1", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe false
            grants.grant(sessionTokenHash = "h2", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT)
            clock.now += 121.seconds
            grants.consume(sessionTokenHash = "h2", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe false
            grants.grant(sessionTokenHash = "h3", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT)
            // another member
            grants.consume(sessionTokenHash = "h3", memberId = Uuid.random(), purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe false
        }

        test("logout (SessionStore.revoke) and revokeAllForMember remove the confirmation") {
            val (id, token) = admin("revoke")
            val hash = SessionTokens.hash(token)
            StepUpGrants.shared.grant(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_EXPORT)
            SessionStore.revoke(token)
            StepUpGrants.shared.consume(sessionTokenHash = hash, memberId = id, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe false
            val (id2, token2) = admin("revoke2")
            val hash2 = SessionTokens.hash(token2)
            StepUpGrants.shared.grant(sessionTokenHash = hash2, memberId = id2, purpose = StepUpPurpose.BACKUP_RESTORE)
            SessionStore.revokeAllForMember(memberId = id2, exceptRawToken = token2)
            StepUpGrants.shared.consume(sessionTokenHash = hash2, memberId = id2, purpose = StepUpPurpose.BACKUP_RESTORE) shouldBe false
        }

        test("wrong password: 401; the fifth wrong attempt locks, audits and mails the administrators; the sixth is 429 before bcrypt") {
            val (id, token) = admin("lock")
            val grants = StepUpGrants()
            mails.clear()
            testApplication {
                application {
                    routing {
                        registerStepUpRoutes(
                            canonicalOrigin = ORIGIN,
                            grants = grants,
                            failureLimiter = LoginRateLimiter(maxFailures = 5),
                            notifier = notifier,
                        )
                    }
                }
                repeat(5) { client.stepUp(token, password = "wrong-$it").status shouldBe HttpStatusCode.Unauthorized }
                client.stepUp(token).status shouldBe HttpStatusCode.TooManyRequests // even the right password: locked
            }
            mails.count { it == PrivateDataAccessNotice.STEP_UP_LOCKED } shouldBe transaction { adminEmails().size }
            val audited =
                transaction { AuditLogEntryTable.selectAll().where { AuditLogEntryTable.actorMemberId eq id }.count() }
            audited shouldBe 1L
            val after =
                transaction {
                    AuditLogEntryTable
                        .selectAll()
                        .where {
                            AuditLogEntryTable.actorMemberId eq id
                        }.single()[AuditLogEntryTable.afterSnapshot]
                }
            after shouldBe "{\"stepUpLockedOut\":true,\"purpose\":\"BACKUP_EXPORT\"}"
        }

        test("409 for an account without a local password and for Keycloak without emergency login") {
            val (_, tokenNoPw) = admin("nopw", withPassword = false)
            val (_, tokenKc) = admin("kc")
            val kc =
                KeycloakConfig.load {
                    mapOf(
                        KeycloakConfig.ENV_ENABLED to "true",
                        KeycloakConfig.ENV_ISSUER_URL to "https://sso.example.test/realms/lapis",
                        KeycloakConfig.ENV_CLIENT_ID to "lapis",
                        KeycloakConfig.ENV_CLIENT_SECRET to "x",
                        KeycloakConfig.ENV_EMERGENCY_ADMIN_LOGIN_ENABLED to "false",
                    )[it]
                }
            testApplication {
                application { routing { registerStepUpRoutes(canonicalOrigin = ORIGIN, grants = StepUpGrants(), notifier = notifier) } }
                client.stepUp(tokenNoPw).status shouldBe HttpStatusCode.Conflict
            }
            testApplication {
                application {
                    routing {
                        registerStepUpRoutes(
                            canonicalOrigin = ORIGIN,
                            grants = StepUpGrants(),
                            keycloakConfig = kc,
                            notifier = notifier,
                        )
                    }
                }
                val response = client.stepUp(tokenKc)
                response.status shouldBe HttpStatusCode.Conflict
                response.bodyAsText() shouldBe STEP_UP_UNAVAILABLE
            }
        }

        test("origin, content type, session kind and role are enforced") {
            val (_, token) = admin("guard")
            val (_, boardToken) = admin("board", role = AccountRole.BOARD)
            testApplication {
                application { routing { registerStepUpRoutes(canonicalOrigin = ORIGIN, grants = StepUpGrants(), notifier = notifier) } }
                client.stepUp(token, origin = null).status shouldBe HttpStatusCode.Forbidden
                client.stepUp(token, origin = "https://evil.example").status shouldBe HttpStatusCode.Forbidden
                client.stepUp(token, extra = mapOf("Sec-Fetch-Site" to "cross-site")).status shouldBe HttpStatusCode.Forbidden
                client.stepUp(token, contentType = ContentType.Text.Plain).status shouldBe HttpStatusCode.UnsupportedMediaType
                client.stepUp(null).status shouldBe HttpStatusCode.Unauthorized
                client
                    .post("/api/auth/step-up") {
                        // the test-mode header is no session
                        header("X-Member-Id", "00000000-0000-0000-0000-000000000001")
                        header("Origin", ORIGIN)
                        header("Content-Type", "application/json")
                        setBody("{\"password\":\"$PASSWORD\",\"purpose\":\"BACKUP_EXPORT\"}")
                    }.status shouldBe HttpStatusCode.Unauthorized
                client
                    .post("/api/auth/step-up") {
                        // an API-key bearer is no session
                        header("Authorization", "Bearer lapis_sk_whatever")
                        header("Origin", ORIGIN)
                        header("Content-Type", "application/json")
                        setBody("{\"password\":\"$PASSWORD\",\"purpose\":\"BACKUP_EXPORT\"}")
                    }.status shouldBe HttpStatusCode.Unauthorized
                client.stepUp(boardToken).status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("V1.9.403: a subject is required exactly for the purposes that concern one object, and is canonicalised") {
            val (id, token) = admin("subject")
            val grants = StepUpGrants()
            testApplication {
                application { routing { registerStepUpRoutes(canonicalOrigin = ORIGIN, grants = grants, notifier = notifier) } }

                suspend fun send(
                    purpose: StepUpPurpose,
                    subject: String?,
                ) = client
                    .post("/api/auth/step-up") {
                        header("Cookie", "lapis_session=$token")
                        header("Origin", ORIGIN)
                        header("Content-Type", ContentType.Application.Json.toString())
                        val field = subject?.let { ",\"subject\":\"$it\"" }.orEmpty()
                        setBody("{\"password\":\"$PASSWORD\",\"purpose\":\"${purpose.name}\"$field}")
                    }.status

                send(StepUpPurpose.FEDERATION_KEY_REVOKE, null) shouldBe HttpStatusCode.BadRequest
                send(StepUpPurpose.FEDERATION_KEY_ROTATE, "kid") shouldBe HttpStatusCode.BadRequest
                send(StepUpPurpose.BACKUP_EXPORT, "x") shouldBe HttpStatusCode.BadRequest
                send(StepUpPurpose.FEDERATION_POOL_REMOVE, "https://" + "a".repeat(2100)) shouldBe HttpStatusCode.BadRequest
                send(StepUpPurpose.FEDERATION_RELATIONSHIP_END, "not-a-uuid") shouldBe HttpStatusCode.BadRequest
                send(StepUpPurpose.FISCAL_YEAR_REOPEN, null) shouldBe HttpStatusCode.BadRequest
                listOf("25", "1899", "10000", "abcd").forEach {
                    send(StepUpPurpose.FISCAL_YEAR_REOPEN, it) shouldBe HttpStatusCode.BadRequest
                }
                send(StepUpPurpose.FISCAL_YEAR_REOPEN, "2025") shouldBe HttpStatusCode.NoContent
                send(StepUpPurpose.FEDERATION_POOL_REMOVE, "https://Partner.Example/") shouldBe HttpStatusCode.NoContent
            }
            grants.consume(
                sessionTokenHash = SessionTokens.hash(token),
                memberId = id,
                purpose = StepUpPurpose.FEDERATION_POOL_REMOVE,
                subject = "https://partner.example",
            ) shouldBe true
        }

        test("50 parallel consumes of one grant: exactly one wins") {
            val grants = StepUpGrants()
            val member = Uuid.random()
            grants.grant(sessionTokenHash = "race", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT)
            val wins = AtomicInteger()
            val pool = Executors.newFixedThreadPool(16)
            try {
                (1..50)
                    .map {
                        pool.submit {
                            if (grants.consume(
                                    sessionTokenHash = "race",
                                    memberId = member,
                                    purpose = StepUpPurpose.BACKUP_EXPORT,
                                )
                            ) {
                                wins.incrementAndGet()
                            }
                        }
                    }.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            wins.get() shouldBe 1
        }
    })
